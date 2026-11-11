#!/usr/bin/env bash
# Backup of the MasterDB Postgres database.
#
# Installed on the VPS as /usr/local/sbin/masterdb-backup. Run by
# masterdb-backup.timer (nightly), and by masterdb-backup-control for the
# Backups page ("run now", and the safety backup before a restore).
# Run it by hand with:
#     systemctl start masterdb-backup && journalctl -u masterdb-backup -n 20 --no-pager
#
# Usage: masterdb-backup [--kind nightly|manual|safety] [--lock-held]
#   --kind       names the file masterdb-YYYYmmdd-HHMMSS.dump (nightly, the
#                default), ...-manual.dump or ...-safety.dump.
#   --lock-held  internal, for masterdb-backup-control: the caller already holds
#                the backup lock (during a restore), so do not take it again.
#
# What it does:
#   1. pg_dump inside the running masterdb-postgres container (custom format,
#      compressed) into a temporary file in /var/backups/masterdb.
#   2. Checks pg_dump's exit status and that the file is readable by pg_restore.
#   3. Only then renames it to its final name.
#   4. Only then deletes dumps older than RETENTION_DAYS (from
#      /etc/masterdb-backup/backup.env, default 14), always keeping the newest
#      $MIN_KEEP. A failing run never deletes anything, so the good dumps
#      survive a broken backup.
# Any failure exits non-zero, which systemd shows as "failed".
# After every run (ok or not) it updates status.json via masterdb-backup-status.

set -euo pipefail
umask 077   # dumps are 600, the directory 700: root only.

BACKUP_DIR=/var/backups/masterdb
CONTAINER=masterdb-postgres
DB_NAME=masterdb
DB_USER=masterdb
SETTINGS=/etc/masterdb-backup/backup.env
DEFAULT_RETENTION_DAYS=14
MIN_KEEP=3
LOCK=/run/lock/masterdb-backup.lock
STATUS_HELPER=/usr/local/sbin/masterdb-backup-status

log() { echo "masterdb-backup: $*"; }
die() { error="$*"; echo "masterdb-backup: ERROR: $*" >&2; exit 1; }
utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }

kind=nightly
lock_held=no
while [ $# -gt 0 ]; do
  case "$1" in
    --kind)
      [ $# -ge 2 ] || { echo "masterdb-backup: --kind needs a value" >&2; exit 2; }
      case "$2" in nightly|manual|safety) kind="$2" ;; *) echo "masterdb-backup: bad kind" >&2; exit 2 ;; esac
      shift 2 ;;
    --lock-held) lock_held=yes; shift ;;
    *) echo "masterdb-backup: unknown argument" >&2; exit 2 ;;
  esac
done
suffix=""
[ "$kind" = nightly ] || suffix="-$kind"

# Retention in days. The file is read, never sourced: only RETENTION_DAYS=<1..365>.
retention_days=$DEFAULT_RETENTION_DAYS
if [ -f "$SETTINGS" ]; then
  v="$(grep -E '^RETENTION_DAYS=[0-9]{1,3}$' "$SETTINGS" | tail -n 1 | cut -d= -f2 || true)"
  if [ -n "$v" ] && [ "$v" -ge 1 ] && [ "$v" -le 365 ]; then
    retention_days=$v
  fi
fi

record=no; error=""; tmp=""; final=""
finish() {
  rc=$?
  [ -n "$tmp" ] && rm -f "$tmp"
  if [ "$record" = yes ]; then
    ok=false; file=""; size=""
    if [ "$rc" -eq 0 ]; then
      ok=true; file="$(basename "$final")"; size="$(stat -c %s "$final")"
    else
      [ -n "$error" ] || error="unexpected error (exit $rc), see journalctl -u masterdb-backup"
    fi
    "$STATUS_HELPER" backup "$started_at" "$(utc)" "$ok" "$file" "$size" \
        "$(( $(date +%s%3N) - start_ms ))" "$error" "$retention_days" "$kind" \
      || echo "masterdb-backup: WARNING: could not update status.json" >&2
  fi
  exit "$rc"
}
trap finish EXIT

[ "$(id -u)" -eq 0 ] || die "run as root"

# One run at a time (a manual run while the timer fires, a restore, ...).
# A run that finds another one busy leaves status.json to that one.
if [ "$lock_held" = no ]; then
  exec 9>"$LOCK"
  flock -n 9 || die "another backup or restore is still running"
fi
record=yes
started_at="$(utc)"
start_ms="$(date +%s%3N)"

docker inspect -f '{{.State.Running}}' "$CONTAINER" 2>/dev/null | grep -qx true \
  || die "container $CONTAINER is not running"

install -d -m 700 -o root -g root "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

# Leftovers of a run that was killed hard (power loss, kill -9).
find "$BACKUP_DIR" -maxdepth 1 -name '.masterdb-*.partial' -mmin +60 -delete

# Disk guard: the dumps share the disk with the database itself. If a dump
# filled the disk, Postgres would stop. Ask for twice the last dump + 1 GB.
last="$(find "$BACKUP_DIR" -maxdepth 1 -name 'masterdb-*.dump' | sort | tail -n 1)"
last_bytes=0
[ -n "$last" ] && last_bytes="$(stat -c %s "$last")"
need_kb=$(( last_bytes * 2 / 1024 + 1024 * 1024 ))
free_kb="$(df -Pk "$BACKUP_DIR" | awk 'NR==2 {print $4}')"
[ "$free_kb" -gt "$need_kb" ] \
  || die "not enough free disk: $((free_kb / 1024)) MB free, want $((need_kb / 1024)) MB"

stamp="$(date +%Y%m%d-%H%M%S)"
final="$BACKUP_DIR/masterdb-$stamp$suffix.dump"
tmp="$BACKUP_DIR/.masterdb-$stamp$suffix.dump.partial"

log "dumping $DB_NAME from $CONTAINER to $final ($kind)"

# No pipe: the output goes straight to the file, so the exit status we test is
# pg_dump's own (docker exec passes it through). nice runs inside the
# container, where pg_dump does the compressing; the unit's Nice=/IOScheduling
# apply to the docker client, which writes the file on the host.
if ! docker exec "$CONTAINER" nice -n 10 pg_dump -U "$DB_USER" -d "$DB_NAME" -Fc > "$tmp"; then
  die "pg_dump failed; previous dumps left untouched"
fi
[ -s "$tmp" ] || die "pg_dump wrote an empty file; previous dumps left untouched"

# Prove the file is a complete, readable archive before keeping it.
if ! entries="$(docker exec -i "$CONTAINER" pg_restore --list < "$tmp" | grep -vc '^;')"; then
  die "pg_restore --list could not read the dump; previous dumps left untouched"
fi

chmod 600 "$tmp"
mv "$tmp" "$final"
tmp=""
sync -f "$final" 2>/dev/null || sync

duration=$(( ($(date +%s%3N) - start_ms) / 1000 ))
size="$(du -h "$final" | cut -f1)"
log "OK: $(basename "$final"), $size, $entries archive entries, ${duration}s"

# Retention: only reached when this dump is safely on disk. Older than
# retention_days goes, except the newest $MIN_KEEP, whatever their age.
mapfile -t dumps < <(find "$BACKUP_DIR" -maxdepth 1 -name 'masterdb-*.dump' | sort -r)
cutoff=$(( $(date +%s) - retention_days * 86400 ))
if [ "${#dumps[@]}" -gt "$MIN_KEEP" ]; then
  for old in "${dumps[@]:$MIN_KEEP}"; do
    if [ "$(stat -c %Y "$old")" -lt "$cutoff" ]; then
      rm -f -- "$old"
      log "deleted old dump $(basename "$old")"
    fi
  done
fi
kept="$(find "$BACKUP_DIR" -maxdepth 1 -name 'masterdb-*.dump' | wc -l)"
log "kept $kept dump(s) (retention $retention_days days, at least $MIN_KEEP), $(du -sh "$BACKUP_DIR" | cut -f1) in $BACKUP_DIR"
