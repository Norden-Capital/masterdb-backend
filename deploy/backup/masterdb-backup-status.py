#!/usr/bin/env python3
"""Writes status.json, the backup state the MasterDB app reads (Backups page, dashboard).

Installed as /usr/local/sbin/masterdb-backup-status. Called by masterdb-backup and
masterdb-restore-test after every run, and by masterdb-backup-control after each
Backups-page action and once a minute; each call updates its own part and keeps the
other part from the previous file. Never contains secrets.

    masterdb-backup-status backup STARTED_AT FINISHED_AT OK FILE SIZE_BYTES DURATION_MS ERROR RETENTION_DAYS [KIND]
    masterdb-backup-status restore-test AT OK DETAIL [FILE]
    masterdb-backup-status refresh        # only re-reads the dumps, the schedule and pause state

Times are ISO-8601 UTC ("2026-11-06T17:32:45Z"); OK is "true" or "false"; empty
FILE / SIZE_BYTES / ERROR become null. Written atomically (temp file in the same
folder, then rename), mode 644, to two places:
  /var/backups/masterdb/status.json   next to the dumps (root-only folder)
  /var/lib/masterdb-backup/status.json the copy the app reads: that folder (755) is
                                       mounted read-only into the backend container.
"""
import fcntl
import json
import os
import re
import subprocess
import sys
import tempfile
from datetime import datetime, timezone

BACKUP_DIR = "/var/backups/masterdb"
PUBLIC_DIR = "/var/lib/masterdb-backup"
STATUS = os.path.join(BACKUP_DIR, "status.json")
LOCK = "/run/lock/masterdb-backup-status.lock"
SETTINGS = "/etc/masterdb-backup/backup.env"
BACKUP_TIMER = "masterdb-backup.timer"
TIMERS = {"backup": BACKUP_TIMER, "restoreTest": "masterdb-restore-test.timer"}
DEFAULT_RETENTION_DAYS = 14
DUMP = re.compile(r"\Amasterdb-[0-9]{8}-[0-9]{6}(-manual|-safety)?\.dump\Z")
DAYS = {"Mon": "MON", "Tue": "TUE", "Wed": "WED", "Thu": "THU", "Fri": "FRI", "Sat": "SAT", "Sun": "SUN"}
CALENDAR = re.compile(r"\A(?:(Mon|Tue|Wed|Thu|Fri|Sat|Sun) +)?\*-\*-\* +([01][0-9]|2[0-3]):([0-5][0-9])(?::00)?\Z")


def iso(ts):
    return datetime.fromtimestamp(ts, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(args):
    try:
        return subprocess.run(args, capture_output=True, text=True, timeout=30).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def on_calendar(timer):
    """Effective OnCalendar values, drop-ins included (an empty OnCalendar= resets)."""
    values = []
    for line in run(["systemctl", "cat", timer]).splitlines():
        line = line.strip()
        if line.startswith("OnCalendar="):
            value = line.split("=", 1)[1].strip()
            values = values + [value] if value else []
    return values


def backup_schedule(values):
    """DAILY/WEEKLY + HH:MM + weekday from the backup timer, or None for anything else."""
    if len(values) != 1:
        return None
    m = CALENDAR.match(values[0])
    if not m:
        return None
    day, hh, mm = m.groups()
    return {"schedule": "WEEKLY" if day else "DAILY", "time": f"{hh}:{mm}", "weekday": DAYS[day] if day else None}


def paused():
    return run(["systemctl", "is-enabled", BACKUP_TIMER]).strip() != "enabled"


def next_run():
    """When the backup timer fires next (None when paused/stopped)."""
    try:
        timers = json.loads(run(["systemctl", "list-timers", BACKUP_TIMER, "--all", "--output=json"]) or "[]")
    except ValueError:
        return None
    for t in timers:
        if t.get("unit") == BACKUP_TIMER and isinstance(t.get("next"), int) and t["next"] > 0:
            return iso(t["next"] / 1_000_000)
    return None


def retention_days():
    try:
        with open(SETTINGS) as f:
            for line in f:
                m = re.fullmatch(r"RETENTION_DAYS=([0-9]{1,3})", line.strip())
                if m and 1 <= int(m.group(1)) <= 365:
                    return int(m.group(1))
    except OSError:
        pass
    return DEFAULT_RETENTION_DAYS


def kind_of(name):
    return "MANUAL" if "-manual." in name else "SAFETY" if "-safety." in name else "NIGHTLY"


def dumps():
    items = []
    for name in os.listdir(BACKUP_DIR):
        if DUMP.match(name):
            st = os.stat(os.path.join(BACKUP_DIR, name))
            items.append({"file": name, "sizeBytes": st.st_size, "createdAt": iso(st.st_mtime),
                          "kind": kind_of(name), "ok": True, "offsiteCopied": False})
    return sorted(items, key=lambda d: d["file"][9:24], reverse=True)


def opt(value, cast=str):
    return cast(value) if value != "" else None


def write(path, status):
    folder = os.path.dirname(path)
    fd, tmp = tempfile.mkstemp(prefix=".status-", suffix=".tmp", dir=folder)
    try:
        with os.fdopen(fd, "w") as f:
            json.dump(status, f, indent=2)
            f.write("\n")
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, 0o644)
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise


def main(argv):
    if not argv or argv[0] not in ("backup", "restore-test", "refresh"):
        sys.exit(__doc__)
    os.makedirs(BACKUP_DIR, mode=0o700, exist_ok=True)
    os.makedirs(PUBLIC_DIR, mode=0o755, exist_ok=True)
    os.chmod(PUBLIC_DIR, 0o755)
    with open(LOCK, "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            with open(STATUS) as f:
                status = json.load(f)
        except (OSError, ValueError):
            status = {}

        what = argv[0]
        if what == "backup":
            started, finished, ok, file, size, duration, error = argv[1:8]
            kind = argv[9] if len(argv) > 9 else "nightly"
            status["lastBackup"] = {
                "startedAt": started, "finishedAt": finished, "ok": ok == "true",
                "file": opt(file), "sizeBytes": opt(size, int), "durationMs": int(duration),
                "error": opt(error), "kind": kind.upper(),
            }
        elif what == "restore-test":
            at, ok, detail = argv[1:4]
            file = argv[4] if len(argv) > 4 else ""
            status["lastRestoreTest"] = {"at": at, "ok": ok == "true", "detail": detail, "file": opt(file)}

        status.setdefault("lastBackup", None)
        status.setdefault("lastRestoreTest", None)
        status["retentionDays"] = retention_days()
        status["schedule"] = {key: on_calendar(timer) for key, timer in TIMERS.items()}
        status["backupSchedule"] = backup_schedule(status["schedule"]["backup"])
        status["paused"] = paused()
        status["nextRunAt"] = None if status["paused"] else next_run()
        status["offsite"] = None   # M10.6: no off-site target chosen yet.
        status["backups"] = dumps()
        status["updatedAt"] = iso(datetime.now(timezone.utc).timestamp())

        write(STATUS, status)
        write(os.path.join(PUBLIC_DIR, "status.json"), status)


if __name__ == "__main__":
    main(sys.argv[1:])
