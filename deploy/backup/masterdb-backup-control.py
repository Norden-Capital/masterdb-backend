#!/usr/bin/env python3
"""masterdb-backup-control: carries out what the Owner asks for on the Backups page.

Installed as /usr/local/sbin/masterdb-backup-control and run by
masterdb-backup-control.service (always on, as root).

The app never runs anything on the server. It writes a row into the table
backup_requests (Flyway V23). This helper polls that table through
`docker exec masterdb-postgres psql`, takes the oldest QUEUED row, checks it
AGAIN against its own allowlist and rules, runs it, and writes RUNNING / DONE /
FAILED plus a message back, and an activity-log entry. Allowed actions, nothing else:

    RUN           masterdb-backup --kind manual
    PAUSE         systemctl disable --now masterdb-backup.timer
    RESUME        systemctl enable --now masterdb-backup.timer
    SETTINGS      timer drop-in (daily/weekly at HH:MM) + /etc/masterdb-backup/backup.env
    DELETE        removes one dump (never the last one)
    RESTORE_TEST  masterdb-restore-test <file>  (throwaway container, live DB untouched)
    RESTORE       safety backup -> stop app -> restore -> start app; on any failure the
                  original database is put back (see restore()).

Every value from the table is validated before use: ids are digits, a backup is a
bare file name matching BACKUP_RE (never a path), settings fields match fixed
patterns. Commands are argument lists (no shell). Values sent back to psql go in
as psql variables (:'name'), which psql quotes. Nothing printed here is secret.
"""
import fcntl
import json
import os
import re
import signal
import subprocess
import sys
import tempfile
import time
import urllib.request
from datetime import datetime, timezone

DB_CONTAINER = "masterdb-postgres"
APP_CONTAINER = "masterdb-backend"
DB = "masterdb"
DB_USER = "masterdb"
BACKUP_DIR = "/var/backups/masterdb"
# Root-only. NOT /var/lib/masterdb-backup, which the app container can read.
STATE_DIR = "/var/lib/masterdb-backup-control"
MARKER = os.path.join(STATE_DIR, "restore-in-progress.json")
SETTINGS_DIR = "/etc/masterdb-backup"
SETTINGS = os.path.join(SETTINGS_DIR, "backup.env")
TIMER = "masterdb-backup.timer"
DROPIN_DIR = "/etc/systemd/system/masterdb-backup.timer.d"
DROPIN = os.path.join(DROPIN_DIR, "schedule.conf")
BACKUP_LOCK = "/run/lock/masterdb-backup.lock"
BACKUP_CMD = "/usr/local/sbin/masterdb-backup"
RESTORE_TEST_CMD = "/usr/local/sbin/masterdb-restore-test"
STATUS_CMD = "/usr/local/sbin/masterdb-backup-status"
HEALTH_URL = "http://127.0.0.1:8080/actuator/health"

POLL_SECONDS = 5
REFRESH_SECONDS = 60
HEALTH_WAIT_SECONDS = 240
MESSAGE_MAX = 1000

ACTIONS = {"RUN", "PAUSE", "RESUME", "SETTINGS", "DELETE", "RESTORE_TEST", "RESTORE"}
ID_RE = re.compile(r"\A[0-9]{1,18}\Z")
BACKUP_RE = re.compile(r"\Amasterdb-[0-9]{8}-[0-9]{6}(-manual|-safety)?\Z")
TIME_RE = re.compile(r"\A([01][0-9]|2[0-3]):[0-5][0-9]\Z")
WEEKDAYS = {"MON": "Mon", "TUE": "Tue", "WED": "Wed", "THU": "Thu", "FRI": "Fri", "SAT": "Sat", "SUN": "Sun"}
UUID_RE = re.compile(r"\A[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\Z")
PRE_DB_RE = re.compile(r"\Amasterdb_pre_restore_[0-9]{8}_[0-9]{6}\Z")

stopping = False


class Refused(Exception):
    """The request breaks a rule: FAILED with this message, nothing done."""


class Failed(Exception):
    """The action was tried and did not work: FAILED with this message."""


def log(msg):
    print(f"masterdb-backup-control: {msg}", flush=True)


def clean(text):
    """One line, no control characters, capped: safe for the table and the log."""
    text = re.sub(r"[\x00-\x1f\x7f]+", " ", str(text or "")).strip()
    return text[:MESSAGE_MAX]


def last_line(out):
    lines = [l for l in (out or "").splitlines() if l.strip()]
    return clean(lines[-1]) if lines else ""


def sh(args, timeout=None, stdin=None):
    """Runs a command (argument list, never a shell). Returns (rc, stdout + stderr)."""
    try:
        r = subprocess.run(args, stdin=stdin, capture_output=True, text=True, timeout=timeout)
        return r.returncode, (r.stdout or "") + (r.stderr or "")
    except subprocess.TimeoutExpired:
        return 124, "timed out"
    except OSError as e:
        return 127, e.__class__.__name__


def psql(sql, db=DB, **variables):
    """SQL through psql in the database container. Variables are psql variables
    (used as :'name' in the SQL, quoted by psql). Raises Failed on any error."""
    args = ["docker", "exec", "-i", DB_CONTAINER, "psql", "-U", DB_USER, "-d", db, "-XAtq",
            "-v", "ON_ERROR_STOP=1"]
    for k, v in variables.items():
        args += ["-v", f"{k}={'' if v is None else v}"]
    try:
        r = subprocess.run(args, input=sql, capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise Failed(f"database not reachable ({e.__class__.__name__})")
    if r.returncode != 0:
        raise Failed(f"database error: {last_line(r.stderr)}")
    return r.stdout


def now_iso():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def refresh_status():
    rc, out = sh([STATUS_CMD, "refresh"], timeout=60)
    if rc != 0:
        log(f"status refresh failed: {last_line(out)}")


# ---- the request table ----------------------------------------------------------------------

CLAIM = """
update backup_requests set status = 'RUNNING', started_at = now()
 where id = (select id from backup_requests where status = 'QUEUED' order by id limit 1 for update skip locked)
returning json_build_object('id', id, 'action', action, 'backupId', backup_id, 'schedule', schedule,
  'time', run_time, 'weekday', weekday, 'retentionDays', retention_days,
  'byId', requested_by_public_id, 'byLabel', requested_by_label, 'createdAt', created_at);
"""

FINISH = """
update backup_requests set status = :'status', message = :'msg', finished_at = now() where id = :id;
insert into activity_log (action, actor_public_id, actor_label, details)
select 'BACKUP_REQUEST_FINISHED', requested_by_public_id, requested_by_label,
       jsonb_build_object('action', action, 'request', id, 'status', :'status', 'message', :'msg')
  from backup_requests where id = :id;
"""

# After a restore the table holds the restored copy: the restore's own row did not
# exist when the dump was taken, and rows that were active then are stale. Put the
# row back (same id), close the stale ones, move the id sequence past it.
REWRITE_AFTER_RESTORE = """
update backup_requests set status = 'FAILED', finished_at = now(),
       message = 'state from the restored backup; outcome unknown'
 where status in ('QUEUED', 'RUNNING') and id <> :id;
insert into backup_requests (id, action, backup_id, status, message, requested_by_public_id,
                             requested_by_label, created_at, started_at, finished_at)
values (:id, 'RESTORE', :'backup', :'status', :'msg', nullif(:'by_id', '')::uuid, nullif(:'by_label', ''),
        coalesce(nullif(:'created', '')::timestamptz, now()), now(), case when :'status' = 'RUNNING' then null else now() end)
on conflict (id) do update set status = excluded.status, message = excluded.message,
       finished_at = excluded.finished_at;
select setval(pg_get_serial_sequence('backup_requests', 'id'),
              greatest((select max(id) from backup_requests), 1));
"""


def claim():
    out = psql(CLAIM).strip()
    if not out:
        return None
    return json.loads(out.splitlines()[0])


def finish(req_id, status, message):
    psql(FINISH, id=req_id, status=status, msg=clean(message))
    log(f"request {req_id}: {status}: {clean(message)}")


def fail_stale_running():
    """Rows left RUNNING by a helper that was stopped or crashed."""
    psql("""
    update backup_requests set status = 'FAILED', finished_at = now(),
           message = 'interrupted: the helper on the server was restarted'
     where status = 'RUNNING';
    """)


# ---- validation ---------------------------------------------------------------------------

def validate(req):
    rid = str(req.get("id", ""))
    if not ID_RE.match(rid):
        raise Refused("refused: bad request id")
    action = req.get("action")
    if action not in ACTIONS:
        raise Refused("refused: action not allowed")
    backup = req.get("backupId")
    if action in ("DELETE", "RESTORE_TEST", "RESTORE"):
        if not isinstance(backup, str) or not BACKUP_RE.match(backup):
            raise Refused("refused: not a backup name")
        path = os.path.join(BACKUP_DIR, backup + ".dump")
        if os.path.dirname(os.path.realpath(path)) != BACKUP_DIR or not os.path.isfile(path):
            raise Refused(f"refused: no such backup {backup}")
    elif backup is not None:
        raise Refused("refused: unexpected backup")
    if action == "SETTINGS":
        schedule, t, day, keep = req.get("schedule"), req.get("time"), req.get("weekday"), req.get("retentionDays")
        if schedule not in ("DAILY", "WEEKLY") or not isinstance(t, str) or not TIME_RE.match(t):
            raise Refused("refused: bad schedule or time")
        if (schedule == "WEEKLY") != (day is not None) or (day is not None and day not in WEEKDAYS):
            raise Refused("refused: bad weekday")
        if not isinstance(keep, int) or isinstance(keep, bool) or not 1 <= keep <= 365:
            raise Refused("refused: bad retention")
    by_id = req.get("byId")
    if by_id is not None and not (isinstance(by_id, str) and UUID_RE.match(by_id)):
        req["byId"] = None
    return int(rid), action


# ---- actions ------------------------------------------------------------------------------

def dump_files():
    return sorted(n for n in os.listdir(BACKUP_DIR)
                  if n.endswith(".dump") and BACKUP_RE.match(n[:-len(".dump")]))


def do_run(_req):
    rc, out = sh([BACKUP_CMD, "--kind", "manual"], timeout=4 * 3600)
    if rc != 0:
        raise Failed(f"backup failed: {last_line(out)}")
    return last_ok_line(out) or "backup done"


def last_ok_line(out):
    for line in reversed((out or "").splitlines()):
        if "OK:" in line:
            return clean(line.replace("masterdb-backup: ", ""))
    return ""


def do_pause(_req):
    rc, out = sh(["systemctl", "disable", "--now", TIMER], timeout=60)
    if rc != 0:
        raise Failed(f"could not pause: {last_line(out)}")
    return "scheduled backups paused"


def do_resume(_req):
    rc, out = sh(["systemctl", "enable", "--now", TIMER], timeout=60)
    if rc != 0:
        raise Failed(f"could not resume: {last_line(out)}")
    return "scheduled backups resumed"


def write_file(path, text, mode):
    folder = os.path.dirname(path)
    os.makedirs(folder, mode=0o755, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=folder, prefix=".tmp-")
    try:
        with os.fdopen(fd, "w") as f:
            f.write(text)
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise


def do_settings(req):
    schedule, t, day, keep = req["schedule"], req["time"], req.get("weekday"), req["retentionDays"]
    calendar = f"{WEEKDAYS[day]} *-*-* {t}:00" if schedule == "WEEKLY" else f"*-*-* {t}:00"
    write_file(DROPIN, "# Written by masterdb-backup-control (Backups page). Do not edit by hand.\n"
                       f"[Timer]\nOnCalendar=\nOnCalendar={calendar}\n", 0o644)
    write_file(SETTINGS, "# Written by masterdb-backup-control (Backups page).\n"
                         f"RETENTION_DAYS={keep}\nSCHEDULE={schedule}\n", 0o644)
    rc, out = sh(["systemctl", "daemon-reload"], timeout=60)
    if rc != 0:
        raise Failed(f"systemctl daemon-reload failed: {last_line(out)}")
    rc, _ = sh(["systemctl", "is-enabled", TIMER], timeout=30)
    if rc == 0:   # running timer: restart so the next run follows the new schedule; paused stays paused
        rc, out = sh(["systemctl", "restart", TIMER], timeout=60)
        if rc != 0:
            raise Failed(f"could not restart the timer: {last_line(out)}")
    when = f"weekly on {WEEKDAYS[day]} at {t}" if schedule == "WEEKLY" else f"daily at {t}"
    return f"schedule set: {when}, keep {keep} days"


def hold_backup_lock(wait_seconds):
    """The backup lock, so no scheduled or manual backup runs meanwhile. Waits a while."""
    f = open(BACKUP_LOCK, "w")
    deadline = time.time() + wait_seconds
    while True:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return f
        except BlockingIOError:
            if time.time() > deadline:
                f.close()
                raise Failed("a backup is running right now; try again when it has finished")
            time.sleep(5)


def do_delete(req):
    name = req["backupId"] + ".dump"
    with hold_backup_lock(600):
        files = dump_files()
        if name not in files:
            raise Failed(f"no such backup {name}")
        if len(files) <= 1:
            raise Failed("this is the only backup; keep at least one")
        os.unlink(os.path.join(BACKUP_DIR, name))
    return f"deleted {name}"


def do_restore_test(req):
    name = req["backupId"] + ".dump"
    rc, out = sh([RESTORE_TEST_CMD, name], timeout=4 * 3600)
    line = last_line(out)
    if rc != 0:
        raise Failed(line or "restore test failed")
    return line or "restore test passed"


# ---- restore over the live database ---------------------------------------------------------

def app_healthy():
    try:
        with urllib.request.urlopen(HEALTH_URL, timeout=5) as r:
            return r.status == 200 and b'"UP"' in r.read(4096)
    except Exception:
        return False


def wait_healthy(seconds):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if app_healthy():
            return True
        time.sleep(3)
    return False


def db_exists(name):
    return psql("select 1 from pg_database where datname = :'n';", db="postgres", n=name).strip() == "1"


def kick_and_rename(old, new):
    psql("""
    select pg_terminate_backend(pid) from pg_stat_activity where datname = :'old' and pid <> pg_backend_pid();
    alter database :"old" rename to :"new";
    """, db="postgres", old=old, new=new)


def drop_db(name):
    psql("""
    select pg_terminate_backend(pid) from pg_stat_activity where datname = :'n' and pid <> pg_backend_pid();
    drop database if exists :"n";
    """, db="postgres", n=name)


def pg_restore_into_live(path):
    with open(path, "rb") as dump:
        rc, out = sh(["docker", "exec", "-i", DB_CONTAINER, "pg_restore", "-U", DB_USER, "-d", DB,
                      "--no-owner", "--exit-on-error", "--single-transaction"], timeout=6 * 3600, stdin=dump)
    if rc != 0:
        raise Failed(f"pg_restore failed: {last_line(out)}")


def write_marker(data):
    os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
    write_file(MARKER, json.dumps(data), 0o600)


def roll_back(pre_db, safety_path):
    """Puts the database that was live before the restore back, then starts the app.
    First choice: rename the untouched original back. If that fails: restore the
    safety backup into a fresh database. Returns a short description."""
    sh(["docker", "stop", "-t", "60", APP_CONTAINER], timeout=120)
    how = None
    try:
        if db_exists(pre_db):
            # Moved aside: whatever is under the live name now is the failed restore.
            drop_db(DB)
            kick_and_rename(pre_db, DB)
            how = "original database put back"
        elif db_exists(DB):
            # The move never happened: the live database was not touched.
            how = "the live database was not changed"
    except Failed as e:
        log(f"putting the original back failed ({e})")
    if how is None:
        # Last resort, only when no live database is left: the safety backup.
        # The original (if it still exists under pre_db) is kept for a manual look.
        log("restoring the safety backup instead")
        try:
            if not db_exists(DB):
                psql('create database :"n" owner :"o";', db="postgres", n=DB, o=DB_USER)
                pg_restore_into_live(safety_path)
                how = f"safety backup {os.path.basename(safety_path)} restored"
            else:
                how = f"WARNING: check the database by hand ({pre_db} may hold the original)"
        except Failed as e:
            how = f"WARNING: could not restore the safety backup ({e}); check the database by hand"
    sh(["docker", "start", APP_CONTAINER], timeout=120)
    if not wait_healthy(HEALTH_WAIT_SECONDS):
        how += "; WARNING: the app did not report healthy, check it"
    return how


def do_restore(req):
    rid = int(req["id"])
    name = req["backupId"] + ".dump"
    path = os.path.join(BACKUP_DIR, name)
    with hold_backup_lock(1800):
        # 1. Safety backup of the live database as it is now.
        before = set(dump_files())
        rc, out = sh([BACKUP_CMD, "--kind", "safety", "--lock-held"], timeout=4 * 3600)
        made = [f for f in set(dump_files()) - before if f.endswith("-safety.dump")]
        if rc != 0 or len(made) != 1:
            raise Failed(f"safety backup failed, nothing was changed: {last_line(out)}")
        safety = made[0]
        safety_path = os.path.join(BACKUP_DIR, safety)
        refresh_status()

        stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
        pre_db = f"masterdb_pre_restore_{stamp}"
        write_marker({"request": rid, "preDb": pre_db, "safety": safety, "backup": req["backupId"],
                      "byId": req.get("byId") or "", "byLabel": clean(req.get("byLabel")),
                      "createdAt": clean(req.get("createdAt"))})

        # 2. Stop the app, 3. move the live database aside, 4. restore into a new one.
        log(f"restore {name}: stopping the app")
        rc, out = sh(["docker", "stop", "-t", "60", APP_CONTAINER], timeout=120)
        if rc != 0:
            os.unlink(MARKER)
            raise Failed(f"could not stop the app, nothing was changed: {last_line(out)}")
        try:
            kick_and_rename(DB, pre_db)
            psql('create database :"n" owner :"o";', db="postgres", n=DB, o=DB_USER)
            log(f"restore {name}: restoring")
            pg_restore_into_live(path)
            psql(REWRITE_AFTER_RESTORE, id=rid, backup=req["backupId"], status="RUNNING",
                 msg="restored, starting the app", by_id=req.get("byId") or "",
                 by_label=clean(req.get("byLabel")), created=clean(req.get("createdAt")))
            # 5. Start the app and wait until it answers (Flyway may migrate an older dump forward).
            sh(["docker", "start", APP_CONTAINER], timeout=120)
            if not wait_healthy(HEALTH_WAIT_SECONDS):
                raise Failed("the app did not become healthy on the restored database")
        except Exception as e:  # noqa: BLE001 - whatever went wrong, put the original back
            log(f"restore {name} failed: {e}; rolling back")
            how = roll_back(pre_db, safety_path)
            os.unlink(MARKER)
            raise Failed(f"restore failed ({e}); {how}")

        # Done: the old live database is no longer needed (the safety backup holds it).
        try:
            drop_db(pre_db)
        except Failed as e:
            log(f"could not drop {pre_db}: {e} (left in place)")
        os.unlink(MARKER)
    return f"restored {name}; safety backup {safety}"


def recover_interrupted_restore():
    """At start: a restore that never finished (power loss, kill). Put the
    original database back if it is still there, start the app."""
    if not os.path.exists(MARKER):
        return
    try:
        with open(MARKER) as f:
            m = json.load(f)
        pre_db, rid = m.get("preDb", ""), str(m.get("request", ""))
        if not PRE_DB_RE.match(pre_db) or not ID_RE.match(rid):
            raise ValueError("bad marker")
    except (OSError, ValueError) as e:
        log(f"restore marker unreadable ({e}); check the database by hand")
        return
    log(f"an interrupted restore was found (request {rid}); putting the original database back")
    sh(["docker", "stop", "-t", "60", APP_CONTAINER], timeout=120)
    try:
        if db_exists(pre_db):
            drop_db(DB)
            kick_and_rename(pre_db, DB)
            message = "interrupted on the server; the original database was put back"
        else:
            message = "interrupted on the server; the database was left as it was"
        sh(["docker", "start", APP_CONTAINER], timeout=120)
        wait_healthy(HEALTH_WAIT_SECONDS)
        psql(REWRITE_AFTER_RESTORE, id=rid, backup=m.get("backup", ""), status="FAILED", msg=message,
             by_id=m.get("byId", "") if UUID_RE.match(m.get("byId", "") or "") else "",
             by_label=clean(m.get("byLabel")), created=clean(m.get("createdAt")))
        os.unlink(MARKER)
        log(message)
    except Failed as e:
        log(f"recovery failed: {e}; check the database by hand (marker kept: {MARKER})")
        sh(["docker", "start", APP_CONTAINER], timeout=120)


HANDLERS = {"RUN": do_run, "PAUSE": do_pause, "RESUME": do_resume, "SETTINGS": do_settings,
            "DELETE": do_delete, "RESTORE_TEST": do_restore_test, "RESTORE": do_restore}


def handle(req):
    try:
        rid, action = validate(req)
    except Refused as e:
        rid = req.get("id")
        if isinstance(rid, int):
            finish(rid, "FAILED", str(e))
        return
    log(f"request {rid}: {action} {req.get('backupId') or ''}".rstrip())
    try:
        message = HANDLERS[action](req)
    except (Refused, Failed) as e:
        finish(rid, "FAILED", str(e))
        return
    except Exception as e:  # noqa: BLE001 - keep the loop alive whatever happens
        finish(rid, "FAILED", f"unexpected error ({e.__class__.__name__}); see journalctl -u masterdb-backup-control")
        return
    if action == "RESTORE":
        # The table is the restored copy: write the row back with its final state.
        psql(REWRITE_AFTER_RESTORE, id=rid, backup=req["backupId"], status="DONE", msg=clean(message),
             by_id=req.get("byId") or "", by_label=clean(req.get("byLabel")), created=clean(req.get("createdAt")))
        psql("""
        insert into activity_log (action, actor_public_id, actor_label, details)
        select 'BACKUP_REQUEST_FINISHED', requested_by_public_id, requested_by_label,
               jsonb_build_object('action', action, 'request', id, 'status', status, 'message', message)
          from backup_requests where id = :id;
        """, id=rid)
        log(f"request {rid}: DONE: {clean(message)}")
    else:
        finish(rid, "DONE", message)


def on_term(_signum, _frame):
    global stopping
    stopping = True
    log("stopping after the current request")


def main():
    if os.geteuid() != 0:
        sys.exit("masterdb-backup-control: run as root")
    signal.signal(signal.SIGTERM, on_term)
    signal.signal(signal.SIGINT, on_term)
    log("started")
    ready = False
    last_refresh = 0.0
    while not stopping:
        try:
            if not ready:
                recover_interrupted_restore()
                fail_stale_running()
                ready = True
                log("database reachable, waiting for requests")
            req = claim()
            if req is not None:
                handle(req)
                refresh_status()
                last_refresh = time.time()
                continue
        except Failed as e:
            if ready:
                log(f"{e}; retrying")
            ready = False
        except Exception as e:  # noqa: BLE001
            log(f"unexpected error ({e.__class__.__name__}); retrying")
            ready = False
        if time.time() - last_refresh > REFRESH_SECONDS:
            refresh_status()
            last_refresh = time.time()
        time.sleep(POLL_SECONDS)
    log("stopped")


if __name__ == "__main__":
    main()
