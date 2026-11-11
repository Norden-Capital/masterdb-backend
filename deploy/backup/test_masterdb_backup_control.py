#!/usr/bin/env python3
"""Checks the helper's request validation (no server needed).

    python3 deploy/backup/test_masterdb_backup_control.py
"""
import importlib.util
import os
import sys
import types
import tempfile
import unittest

# fcntl is Linux-only; validation does not need it, so a stand-in lets this run on any PC.
sys.modules.setdefault("fcntl", types.ModuleType("fcntl"))

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("control", os.path.join(HERE, "masterdb-backup-control.py"))
control = importlib.util.module_from_spec(spec)
spec.loader.exec_module(control)


class ValidateTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        control.BACKUP_DIR = os.path.realpath(self.dir)
        for name in ("masterdb-20261110-031702.dump", "masterdb-20261111-091500-manual.dump"):
            open(os.path.join(self.dir, name), "w").close()

    def req(self, **kw):
        base = {"id": 7, "action": "RUN", "backupId": None}
        base.update(kw)
        return base

    def refused(self, **kw):
        with self.assertRaises(control.Refused):
            control.validate(self.req(**kw))

    def test_allowed_actions(self):
        self.assertEqual(control.validate(self.req()), (7, "RUN"))
        self.assertEqual(control.validate(self.req(action="PAUSE")), (7, "PAUSE"))
        self.assertEqual(control.validate(self.req(action="DELETE", backupId="masterdb-20261110-031702")),
                         (7, "DELETE"))
        self.assertEqual(control.validate(self.req(action="SETTINGS", schedule="WEEKLY", time="02:30",
                                                   weekday="SUN", retentionDays=30)), (7, "SETTINGS"))

    def test_anything_else_is_refused(self):
        self.refused(action="SHELL")
        self.refused(action="run")
        self.refused(id="7; drop table users")
        self.refused(id=-1)
        self.refused(backupId="masterdb-20261110-031702")            # RUN takes no backup
        for bad in ("../etc/passwd", "masterdb-20261110-031702.dump", "/var/backups/masterdb/x",
                    "masterdb-20261110-031702\n", "masterdb-20990101-000000", "masterdb-20261110-031702-x",
                    None, 5):
            self.refused(action="RESTORE", backupId=bad)

    def test_a_symlink_out_of_the_folder_is_refused(self):
        outside = tempfile.mkdtemp()
        target = os.path.join(outside, "secret")
        open(target, "w").close()
        link = os.path.join(self.dir, "masterdb-20261112-000000.dump")
        try:
            os.symlink(target, link)
        except (OSError, NotImplementedError):
            self.skipTest("no symlinks here")
        self.refused(action="DELETE", backupId="masterdb-20261112-000000")

    def test_settings_are_checked(self):
        ok = {"action": "SETTINGS", "schedule": "DAILY", "time": "03:15", "weekday": None, "retentionDays": 14}
        control.validate(self.req(**ok))
        for change in ({"schedule": "HOURLY"}, {"time": "24:00"}, {"time": "3:15"}, {"time": "03:15:00"},
                       {"time": "03:15\nOnCalendar=*:*"}, {"weekday": "MON"}, {"retentionDays": 0},
                       {"retentionDays": 366}, {"retentionDays": "14"}, {"retentionDays": True},
                       {"schedule": "WEEKLY"}, {"schedule": "WEEKLY", "weekday": "Monday"}):
            bad = dict(ok)
            bad.update(change)
            with self.subTest(change=change):
                self.refused(**bad)

    def test_messages_are_one_clean_line(self):
        self.assertEqual(control.clean("a\nb\x07\x1bc"), "a b c")
        self.assertEqual(len(control.clean("x" * 5000)), control.MESSAGE_MAX)


if __name__ == "__main__":
    unittest.main()
