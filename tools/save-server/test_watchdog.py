#!/usr/bin/env python3
"""watchdog.py with a faked machine and clock (one test uses a real local HTTP server for the probe)."""
import json
import os
import shutil
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import watchdog  # noqa: E402
from watchdog import Proc  # noqa: E402

SERVER = Proc(200, 100, "python.exe", r'"C:\Python\python.exe" save_server.py data --port 8080 --password hunter2')
LOOP = Proc(100, 4, "cmd.exe", r'C:\Windows\system32\cmd.exe /c ""D:\slot-save-server\run-at-boot.bat""')
OTHER = Proc(300, 4, "node.exe", "node app.js")


class FakeSystem:
    def __init__(self, procs=(), listeners=(), healthy=False):
        self.procs = {p.pid: p for p in procs}
        self.listening = list(listeners)
        self.healthy = healthy
        self.probes = 0
        self.killed = []
        self.tasks = []
        self.after_kill = None        # called after a kill, to model the restart loop
        self.task_ok = True

    def probe(self, port):
        self.probes += 1
        return self.healthy

    def listeners(self, port):
        return self.listening

    def processes(self):
        return None if self.procs is None else dict(self.procs)

    def kill(self, pid):
        self.killed.append(pid)
        self.procs.pop(pid, None)
        if pid in self.listening:
            self.listening.remove(pid)
        if self.after_kill:
            self.after_kill(self)
        return True

    def run_task(self, name):
        self.tasks.append(name)
        return self.task_ok


def recovers(system):
    system.healthy = True


class WatchdogTest(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.home)
        self.now = 1_000_000.0
        self.said = []

    def clock(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds

    def dog(self, system, dry_run=False):
        return watchdog.Watchdog(self.home, 8080, system, self.clock, self.sleep, dry_run, self.said.append)

    def log_text(self):
        try:
            with open(os.path.join(self.home, "logs", "watchdog.log"), encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    def state(self):
        with open(os.path.join(self.home, "logs", "watchdog.json"), encoding="utf-8") as f:
            return json.load(f)

    def stop(self):
        os.makedirs(os.path.join(self.home, "config"), exist_ok=True)
        with open(os.path.join(self.home, "config", "stopped"), "w") as f:
            f.write("stopped\n")

    def test_healthy_does_nothing(self):
        system = FakeSystem([LOOP, SERVER], [200], healthy=True)
        self.assertEqual("healthy", self.dog(system).run())
        self.assertEqual((1, [], []), (system.probes, system.killed, system.tasks))
        self.assertEqual("", self.log_text())
        self.assertEqual("healthy", self.state()["last_result"])

    def test_probe_counts_401_as_healthy_and_a_closed_port_as_not(self):
        class Handler(BaseHTTPRequestHandler):
            def do_OPTIONS(self):
                self.send_response(401)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            self.assertTrue(watchdog.WindowsSystem().probe(port))
        finally:
            server.shutdown()
            server.server_close()
            thread.join()
        self.assertFalse(watchdog.WindowsSystem().probe(port))

    def test_hung_server_is_ended_and_the_loop_brings_it_back(self):
        system = FakeSystem([LOOP, SERVER, OTHER], [200])
        system.after_kill = recovers
        self.assertEqual("repaired", self.dog(system).run())
        self.assertEqual(([200], []), (system.killed, system.tasks))
        self.assertEqual(1, len(self.state()["repairs"]))
        self.assertIn("ended pid 200", self.log_text())
        self.assertNotIn("hunter2", self.log_text())

    def test_three_tries_ten_seconds_apart_then_forty_seconds(self):
        system = FakeSystem([LOOP, SERVER], [200])
        start = self.now
        self.assertEqual("waiting", self.dog(system).run())
        self.assertEqual(6, system.probes)
        self.assertEqual(2 * 10 + 40 + 2 * 10, self.now - start)
        self.assertEqual([], system.tasks)

    def test_no_loop_starts_the_boot_task(self):
        system = FakeSystem([OTHER], [])
        self.assertEqual("started", self.dog(system).run())
        self.assertEqual((["slot Save Server"], []), (system.tasks, system.killed))
        self.assertEqual(1, len(self.state()["repairs"]))

    def test_hung_server_without_a_loop_is_ended_then_the_task_started_as_one_repair(self):
        system = FakeSystem([SERVER._replace(ppid=1)], [200])
        self.assertEqual("started", self.dog(system).run())
        self.assertEqual(([200], ["slot Save Server"]), (system.killed, system.tasks))
        self.assertEqual(1, len(self.state()["repairs"]))

    def test_task_that_cannot_start_is_reported(self):
        system = FakeSystem([], [])
        system.task_ok = False
        self.assertEqual("start-failed", self.dog(system).run())

    def test_loop_without_server_is_left_alone_and_not_counted(self):
        system = FakeSystem([LOOP], [])
        self.assertEqual("waiting", self.dog(system).run())
        self.assertEqual(([], []), (system.killed, system.tasks))
        self.assertEqual([], self.state()["repairs"])

    def test_leftover_of_the_loop_is_ended_other_copies_are_not(self):
        elsewhere = Proc(400, 4, "python.exe", "python save_server.py data")
        system = FakeSystem([LOOP, SERVER, elsewhere], [])
        system.after_kill = recovers
        self.assertEqual("repaired", self.dog(system).run())
        self.assertEqual([200], system.killed)

    def test_foreign_program_on_the_port_is_never_touched(self):
        system = FakeSystem([LOOP, SERVER, OTHER], [300])
        self.assertEqual("foreign", self.dog(system).run())
        self.assertEqual(([], []), (system.killed, system.tasks))
        self.assertIn("node.exe (pid 300)", self.log_text())
        self.assertNotIn("app.js", self.log_text())

    def test_unreadable_listener_is_never_touched(self):
        system = FakeSystem([SERVER._replace(command_line="")], [200])
        self.assertEqual("foreign", self.dog(system).run())
        self.assertEqual([], system.killed)

    def test_test_file_and_editor_are_not_the_server(self):
        self.assertFalse(watchdog.is_server(Proc(1, 0, "python.exe", "python test_save_server.py")))
        self.assertFalse(watchdog.is_server(Proc(1, 0, "notepad.exe", "notepad save_server.py")))
        self.assertTrue(watchdog.is_server(Proc(1, 0, "python.exe", r'py "D:\x y\save_server.py" data')))

    def test_unreadable_process_list_touches_nothing(self):
        system = FakeSystem([], [])
        system.procs = None
        self.assertEqual("unknown", self.dog(system).run())
        self.assertEqual(([], []), (system.killed, system.tasks))

    def test_stopped_flag_means_no_probe_and_no_action(self):
        self.stop()
        system = FakeSystem([], [])
        self.assertEqual("stopped", self.dog(system).run())
        self.assertEqual((0, [], []), (system.probes, system.killed, system.tasks))

    def test_stop_during_the_wait_prevents_the_start(self):
        system = FakeSystem([SERVER._replace(ppid=1)], [200])
        system.after_kill = lambda s: self.stop()
        self.assertEqual("stopped", self.dog(system).run())
        self.assertEqual([], system.tasks)

    def test_at_most_three_repairs_an_hour(self):
        for _ in range(3):
            self.assertEqual("started", self.dog(FakeSystem()).run())
            self.now += 300
        system = FakeSystem([SERVER], [200])
        self.assertEqual("limit", self.dog(system).run())
        self.assertEqual(([], []), (system.killed, system.tasks))
        self.assertIn("only logging", self.log_text())
        self.now += 3600
        self.assertEqual("started", self.dog(FakeSystem()).run())

    def test_unwritable_state_means_no_repair(self):
        os.makedirs(os.path.join(self.home, "logs", "watchdog.json", "x"))
        system = FakeSystem([SERVER], [200])
        self.assertEqual("unknown", self.dog(system).run())
        self.assertEqual(([], []), (system.killed, system.tasks))

    def test_damaged_state_file_is_empty(self):
        os.makedirs(os.path.join(self.home, "logs"))
        with open(os.path.join(self.home, "logs", "watchdog.json"), "w") as f:
            f.write("{nonsense")
        self.assertEqual("started", self.dog(FakeSystem()).run())

    def test_dry_run_prints_and_changes_nothing(self):
        system = FakeSystem([LOOP, SERVER], [200])
        self.assertEqual("dry-run", self.dog(system, dry_run=True).run())
        self.assertEqual(([], []), (system.killed, system.tasks))
        self.assertTrue(any("would end pid 200" in s for s in self.said))
        self.assertFalse(os.path.exists(os.path.join(self.home, "logs")))

    def test_log_keeps_one_old_copy(self):
        os.makedirs(os.path.join(self.home, "logs"))
        path = os.path.join(self.home, "logs", "watchdog.log")
        with open(path, "w") as f:
            f.write("x" * watchdog.LOG_MAX_BYTES)
        self.dog(FakeSystem()).log("fresh")
        self.assertLess(os.path.getsize(path), 100)
        self.assertEqual(watchdog.LOG_MAX_BYTES, os.path.getsize(path + ".1"))

    def test_netstat_in_any_language(self):
        text = ("Aktive Verbindungen\n\n  Proto  Lokale Adresse  Remoteadresse  Status  PID\n"
                "  TCP    127.0.0.1:8080     0.0.0.0:0        ABH\u00d6REN       200\n"
                "  TCP    127.0.0.1:8080     127.0.0.1:50000  HERGESTELLT   200\n"
                "  TCP    127.0.0.1:50000    127.0.0.1:8080   HERGESTELLT   999\n"
                "  TCP    127.0.0.1:18080    0.0.0.0:0        ABH\u00d6REN       201\n"
                "  TCP    100.64.0.1:8080    0.0.0.0:0        ABH\u00d6REN       202\n"
                "  TCP    [::]:8080          [::]:0           ABH\u00d6REN       203\n"
                "  UDP    0.0.0.0:8080       *:*                            204\n")
        self.assertEqual([200, 203], watchdog.parse_netstat(text, 8080))

    def test_process_json(self):
        one = watchdog.parse_processes('{"ProcessId":5,"ParentProcessId":1,"Name":"cmd.exe","CommandLine":null}')
        self.assertEqual(Proc(5, 1, "cmd.exe", ""), one[5])

    def test_port_comes_from_the_boot_bat(self):
        self.assertEqual(8080, watchdog.port_from_boot_bat(self.home))
        with open(os.path.join(self.home, "run-at-boot.bat"), "w") as f:
            f.write('rem save_server.py --port 1\n"%PY%" save_server.py data --htpasswd x --port 9099 >> log\n')
        self.assertEqual(9099, watchdog.port_from_boot_bat(self.home))


if __name__ == "__main__":
    unittest.main()
