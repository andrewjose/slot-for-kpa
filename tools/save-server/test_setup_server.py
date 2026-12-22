#!/usr/bin/env python3
"""The parts of setup_server.py that touch an existing install (the rest needs Windows)."""
import argparse
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import setup_server  # noqa: E402


class BootTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir)
        self.bat = os.path.join(self.dir, "run-at-boot.bat")
        self.args = argparse.Namespace(dry_run=False, port=8080, yes=True)
        quiet = mock.patch.object(setup_server, "say")
        self.say = quiet.start()
        self.addCleanup(quiet.stop)

    def read(self):
        with open(self.bat, "rb") as f:
            return f.read()

    def test_new_bat_clears_the_stop_flag_before_the_loop(self):
        setup_server.write_boot_bat(self.args, r"C:\Python\python.exe", self.bat)
        text = self.read().decode()
        self.assertLess(text.index('del "config\\stopped"'), text.index(":loop"))

    def test_a_different_bat_is_kept_unless_the_owner_says_so_even_with_yes(self):
        with open(self.bat, "wb") as f:
            f.write(b"rem mine, with the ROM folder\r\n")
        with mock.patch("builtins.input", return_value="n") as asked:
            setup_server.write_boot_bat(self.args, "py.exe", self.bat)
        self.assertEqual(1, asked.call_count)
        self.assertEqual(b"rem mine, with the ROM folder\r\n", self.read())
        with mock.patch("builtins.input", return_value="y"):
            setup_server.write_boot_bat(self.args, "py.exe", self.bat)
        self.assertIn(b":loop", self.read())

    def test_boot_task_gets_no_time_limit_and_runs_on_battery(self):
        calls = []
        with mock.patch.object(setup_server, "run", lambda cmd, dry, check=False: calls.append(cmd) or (0, "")), \
                mock.patch.object(setup_server, "HERE", self.dir):
            setup_server.step_boot(self.args, "py.exe")
        self.assertEqual(["schtasks", "powershell"], [c[0] for c in calls])
        for part in ("ExecutionTimeLimit='PT0S'", "DisallowStartIfOnBatteries=$false",
                     "StopIfGoingOnBatteries=$false", "'slot Save Server'"):
            self.assertIn(part, calls[1][-1])


if __name__ == "__main__":
    unittest.main()
