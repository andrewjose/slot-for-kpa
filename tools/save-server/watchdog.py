#!/usr/bin/env python3
"""One health check of the slot save server, and a restart when it hangs or is gone (Windows).

The scheduled task "slot Save Server - Watchdog" (make-watchdog-task.ps1) runs this every 5 minutes as SYSTEM.
It only ever ends a python process running save_server.py, or starts the existing boot task. It never touches
data\\ or the ROM folder, and never writes a process command line to the log (one can hold a password).

  py -3 watchdog.py --dry-run     print what it would do, change nothing
State: logs\\watchdog.json. Log: logs\\watchdog.log (1 MB, one old copy). Stopped on purpose: config\\stopped.
Offline: standard library only.
"""
import argparse
import collections
import http.client
import json
import os
import re
import signal
import subprocess
import sys
import time

BOOT_TASK = "slot Save Server"
DEFAULT_PORT = 8080
PROBE_TIMEOUT = 10
PROBE_TRIES = 3
PROBE_PAUSE = 10
SETTLE_SECONDS = 40          # the restart loop waits 10 s before it starts the server again
MAX_REPAIRS = 3
REPAIR_WINDOW = 3600
LOG_MAX_BYTES = 1024 * 1024

Proc = collections.namedtuple("Proc", "pid ppid name command_line")

SERVER_RE = re.compile(r'(^|[\\/\s"])save_server\.py("|\s|$)', re.IGNORECASE)
LOOP_RE = re.compile(r'(^|[\\/\s"])run-at-boot\.bat("|\s|$)', re.IGNORECASE)


def is_server(proc):
    return bool(proc and proc.name.lower().startswith("python") and SERVER_RE.search(proc.command_line or ""))


def is_loop(proc):
    return bool(proc and proc.name.lower() == "cmd.exe" and LOOP_RE.search(proc.command_line or ""))


def parse_netstat(text, port):
    """PIDs listening on `port` for loopback or all addresses, from `netstat -ano`.

    The state column is translated by Windows, so a listener is a TCP line whose far end is 0.0.0.0:0 or [::]:0."""
    pids = []
    for line in text.splitlines():
        cols = line.split()
        if len(cols) < 4 or cols[0].upper() != "TCP" or cols[2] not in ("0.0.0.0:0", "[::]:0") or not cols[-1].isdigit():
            continue
        address, _, local_port = cols[1].rpartition(":")
        if local_port != str(port) or address not in ("127.0.0.1", "0.0.0.0", "[::]"):
            continue
        pid = int(cols[-1])
        if pid not in pids:
            pids.append(pid)
    return pids


def parse_processes(text):
    """{pid: Proc} from the ConvertTo-Json output of Win32_Process."""
    rows = json.loads(text)
    if isinstance(rows, dict):
        rows = [rows]
    out = {}
    for r in rows:
        pid = int(r["ProcessId"])
        out[pid] = Proc(pid, int(r.get("ParentProcessId") or 0), r.get("Name") or "", r.get("CommandLine") or "")
    return out


def port_from_boot_bat(home):
    """The --port the restart loop really uses (the live bat may differ from the repo's)."""
    try:
        with open(os.path.join(home, "run-at-boot.bat"), encoding="utf-8", errors="replace") as f:
            for line in f:
                if line.lstrip().lower().startswith(("rem ", "::")):
                    continue
                m = re.search(r"save_server\.py.*?--port[ =]+(\d+)", line)
                if m:
                    return int(m.group(1))
    except OSError:
        pass
    return DEFAULT_PORT


class WindowsSystem:
    """Everything that touches the machine; the tests use a fake with the same methods."""

    def __init__(self):
        root = os.environ.get("SystemRoot", r"C:\Windows")
        self.system32 = os.path.join(root, "System32")

    def _run(self, exe, args):
        # Full paths: this runs as SYSTEM, so nothing is looked up in the server folder or on PATH.
        return subprocess.run([os.path.join(self.system32, exe)] + args, capture_output=True, timeout=60)

    def probe(self, port):
        """True for any HTTP answer at all, 401 included."""
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=PROBE_TIMEOUT)
        try:
            conn.request("OPTIONS", "/")
            conn.getresponse()
            return True
        except (OSError, http.client.HTTPException):
            return False
        finally:
            conn.close()

    def listeners(self, port):
        try:
            p = self._run("netstat.exe", ["-ano"])
        except (OSError, subprocess.SubprocessError):
            return None
        if p.returncode != 0:
            return None
        return parse_netstat(p.stdout.decode("ascii", "replace"), port)

    def processes(self):
        script = ("$ErrorActionPreference='Stop';[Console]::OutputEncoding=[Text.Encoding]::UTF8;"
                  "Get-CimInstance Win32_Process|Select-Object ProcessId,ParentProcessId,Name,CommandLine|"
                  "ConvertTo-Json -Compress")
        try:
            p = self._run(os.path.join("WindowsPowerShell", "v1.0", "powershell.exe"),
                          ["-NoProfile", "-NonInteractive", "-Command", script])
            if p.returncode != 0:
                return None
            return parse_processes(p.stdout.decode("utf-8-sig", "replace"))
        except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError):
            return None

    def kill(self, pid):
        try:
            os.kill(pid, signal.SIGTERM)          # TerminateProcess on Windows: that process only
            return True
        except OSError:
            return False

    def run_task(self, name):
        try:
            return self._run("schtasks.exe", ["/Run", "/TN", name]).returncode == 0
        except (OSError, subprocess.SubprocessError):
            return False


class Watchdog:
    def __init__(self, home, port, system, clock=time.time, sleep=time.sleep, dry_run=False, out=print):
        self.home = home
        self.port = port
        self.system = system
        self.clock = clock
        self.sleep = sleep
        self.dry_run = dry_run
        self.out = out
        self.stopped_flag = os.path.join(home, "config", "stopped")
        self.log_path = os.path.join(home, "logs", "watchdog.log")
        self.state_path = os.path.join(home, "logs", "watchdog.json")

    # ---- files ---------------------------------------------------------------------------------

    def log(self, message):
        if self.dry_run:
            self.out("[dry run] " + message)
            return
        self.out(message)
        line = "%s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(self.clock())), message)
        try:
            os.makedirs(os.path.dirname(self.log_path), exist_ok=True)
            if os.path.exists(self.log_path) and os.path.getsize(self.log_path) >= LOG_MAX_BYTES:
                os.replace(self.log_path, self.log_path + ".1")
            with open(self.log_path, "a", encoding="utf-8") as f:
                f.write(line)
        except OSError:
            pass                                   # a full disk must not stop the repair

    def recent_repairs(self):
        try:
            with open(self.state_path, encoding="utf-8") as f:
                times = json.load(f)["repairs"]
            now = self.clock()
            return [t for t in times if abs(now - t) < REPAIR_WINDOW]
        except (OSError, ValueError, KeyError, TypeError):
            return []

    def save_state(self, repairs, result):
        try:
            os.makedirs(os.path.dirname(self.state_path), exist_ok=True)
            tmp = self.state_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"last_run": int(self.clock()), "last_result": result, "repairs": repairs}, f)
            os.replace(tmp, self.state_path)
            return True
        except OSError:
            return False

    def record_repair(self):
        """Counted before acting, so a run that dies half way still counts. No record, no repair."""
        return self.save_state(self.recent_repairs() + [self.clock()], "repairing")

    # ---- the check -----------------------------------------------------------------------------

    def answers(self):
        for attempt in range(PROBE_TRIES):
            if attempt:
                self.sleep(PROBE_PAUSE)
            if self.system.probe(self.port):
                return True
        return False

    def run(self):
        result = self.check()
        if not self.dry_run:
            self.save_state(self.recent_repairs(), result)
        else:
            self.out("[dry run] result: %s" % result)
        return result

    def check(self):
        if os.path.exists(self.stopped_flag):
            if self.dry_run:
                self.log("config\\stopped is there: the server was stopped on purpose, nothing to do")
            return "stopped"
        if self.answers():
            if self.dry_run:
                self.log("the server answers on 127.0.0.1:%d, nothing to do" % self.port)
            return "healthy"
        if os.path.exists(self.stopped_flag):      # stopped while we were asking
            return "stopped"
        self.log("no answer on 127.0.0.1:%d after %d tries" % (self.port, PROBE_TRIES))
        listeners = self.system.listeners(self.port)
        procs = self.system.processes()
        if listeners is None or procs is None:
            self.log("cannot list the listeners or the processes, touching nothing")
            return "unknown"

        ours = [pid for pid in listeners if is_server(procs.get(pid))]
        if ours:
            victims, why = ours, "hung server on port %d" % self.port
        elif listeners:
            names = ", ".join("%s (pid %d)" % (procs[p].name if p in procs else "?", p) for p in listeners)
            self.log("port %d is held by something that is not a readable save_server.py: %s; touching nothing"
                     % (self.port, names))
            return "foreign"
        else:
            victims = [p.pid for p in procs.values() if is_server(p) and is_loop(procs.get(p.ppid))]
            why = "leftover server that is not listening"

        if len(self.recent_repairs()) >= MAX_REPAIRS:
            self.log("already %d repairs in the last hour, only logging" % MAX_REPAIRS)
            return "limit"

        if self.dry_run:
            for pid in victims:
                self.log("would end pid %d (%s)" % (pid, why))
            self.log("would wait %d s, then %s" % (
                SETTLE_SECONDS,
                "leave the running restart loop to start the server" if any(map(is_loop, procs.values()))
                else 'run the task "%s" if the server still does not answer' % BOOT_TASK))
            return "dry-run"

        counted = False
        if victims:
            if not self.record_repair():
                self.log("cannot write logs\\watchdog.json, so the repair limit cannot be kept; touching nothing")
                return "unknown"
            counted = True
            for pid in victims:
                ok = self.system.kill(pid)
                self.log("%s pid %d (%s)" % ("ended" if ok else "could not end", pid, why))

        self.sleep(SETTLE_SECONDS)
        if os.path.exists(self.stopped_flag):
            return "stopped"
        if self.answers():
            self.log("the server answers again")
            return "repaired" if counted else "recovered"
        procs = self.system.processes()
        if procs is None:
            self.log("cannot list the processes, not starting anything")
            return "unknown"
        if any(map(is_loop, procs.values())):
            self.log("still no answer; the restart loop is running, leaving it to start the server")
            return "waiting"
        if os.path.exists(self.stopped_flag):
            return "stopped"
        if not counted and not self.record_repair():
            self.log("cannot write logs\\watchdog.json, so the repair limit cannot be kept; touching nothing")
            return "unknown"
        if self.system.run_task(BOOT_TASK):
            self.log('no restart loop: started the task "%s"' % BOOT_TASK)
            return "started"
        self.log('no restart loop, and the task "%s" could not be started' % BOOT_TASK)
        return "start-failed"


GOOD = ("healthy", "stopped", "repaired", "recovered", "started", "dry-run")


def main(argv=None):
    ap = argparse.ArgumentParser(description="Check the slot save server once and restart it if it hangs or is gone")
    ap.add_argument("--dry-run", action="store_true", help="print the decision, change nothing")
    ap.add_argument("--home", default=os.path.dirname(os.path.abspath(__file__)), help="the server folder")
    ap.add_argument("--port", type=int, help="default: the port in run-at-boot.bat, else %d" % DEFAULT_PORT)
    a = ap.parse_args(argv)
    port = a.port or port_from_boot_bat(a.home)
    if os.name != "nt":
        print("The watchdog uses Windows tools. Run it on the PC.")
        return 2
    return 0 if Watchdog(a.home, port, WindowsSystem(), dry_run=a.dry_run).run() in GOOD else 1


if __name__ == "__main__":
    sys.exit(main())
