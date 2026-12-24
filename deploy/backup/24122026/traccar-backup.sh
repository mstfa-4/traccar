#!/usr/bin/env bash
#
# traccar-backup.sh — v2 (ENOSPC-safe)
#
# Shared automatic/manual backup implementation for the Traccar fork.
# The API (BackupResource) invokes this same script through sudo; the nightly
# cron invokes it as root. Keep archive contents and all external contracts
# identical for both paths:
#   - backup.log markers: "===== ... — backup start/done/failed =====",
#     "archive integrity: OK", "backup file: ..."
#   - progress file format: timestamp|state|percent|message|pid
#     (states: running / completed / failed)
#   - arguments: $1 = backup dir, $2 = progress file
#   - exit codes: 0 success, non-zero failure
#
# Fixes in v2 (the 2026-12-22 "No space left on device" failure):
#   1. Retention runs BEFORE the archive is created, not only after success,
#      so old archives free their space even when earlier backups failed.
#   2. A preflight free-space check estimates the archive size from the source
#      tree and fails fast — BEFORE stopping the Traccar service — when the
#      staging or the backup filesystem cannot hold the new archive.
#   3. Staging happens in $BACKUP_DIR/.staging (same filesystem as the final
#      archive) instead of /tmp, so transient peak usage lives on one
#      filesystem and never fills a RAM-backed /tmp.
#   4. Source-size breakdown (database/media/logs) is logged, making the
#      fast archive growth (414M -> 2.0G in 12 days) visible in backup.log.
#
set -Eeuo pipefail

BACKUP_DIR="${1:-${BACKUP_DIR:-/var/backups/traccar}}"
DEPLOY="${DEPLOY:-/opt/traccar}"
KEEP="${KEEP:-7}"
PROGRESS_FILE="${2:-${BACKUP_PROGRESS_FILE:-$BACKUP_DIR/backup-progress.txt}}"

# v2 knobs (all optional):
BACKUP_TMPDIR="${BACKUP_TMPDIR:-}"            # staging base dir; default $BACKUP_DIR
DB_TYPE_OVERRIDE="${DB_TYPE:-}"               # h2 | postgresql; default: auto-detect
MIN_FREE_MARGIN_MB="${BACKUP_MIN_FREE_MARGIN_MB:-512}"
LOG_MAX_BYTES="${BACKUP_LOG_MAX_BYTES:-10485760}"

umask 022
mkdir -p "$BACKUP_DIR"

# Rotate backup.log before attaching to it, so one oversized log can never
# grow unbounded (rotation races are harmless: worst case it rotates twice).
if [[ -f "$BACKUP_DIR/backup.log" ]] && [[ "$(stat -c%s "$BACKUP_DIR/backup.log")" -gt "$LOG_MAX_BYTES" ]]; then
  mv -f "$BACKUP_DIR/backup.log" "$BACKUP_DIR/backup.log.1"
fi

exec >> "$BACKUP_DIR/backup.log" 2>&1
exec 9>"$BACKUP_DIR/backup.lock"
if ! flock -n 9; then
  echo "$(date '+%F %T') — another backup is already running"
  exit 1
fi

echo "===== $(date '+%F %T') — backup start ====="

TMP=""
STOPPED=0
SUCCESS=0
CURRENT_PERCENT=1

write_progress() {
  local state="$1"
  local percent="$2"
  local message="$3"
  CURRENT_PERCENT="$percent"
  local timestamp temp_file
  timestamp="$(date '+%F %T')"
  message="${message//|/-}"
  message="${message//$'\n'/ }"
  temp_file="${PROGRESS_FILE}.tmp.$$"
  printf '%s|%s|%s|%s|%s\n' "$timestamp" "$state" "$percent" "$message" "$$" > "$temp_file"
  chmod 0644 "$temp_file"
  mv -f "$temp_file" "$PROGRESS_FILE"
}

# Free bytes available on the filesystem that contains $1 (GNU df, Ubuntu).
fs_avail_bytes() {
  df -B1 --output=avail "$1" 2>/dev/null | awk 'NR==2 { print $1 }'
}

# Keep only the newest KEEP archives; log every removal with freed space.
apply_retention() {
  local keep="$1"
  local removed=0 freed=0
  while IFS= read -r old_backup; do
    [[ -n "$old_backup" ]] || continue
    freed="$(du -B1 "$BACKUP_DIR/$old_backup" 2>/dev/null | awk 'NR==1 { print $1 }')"
    freed="${freed:-0}"
    rm -f -- "$BACKUP_DIR/$old_backup"
    removed=$((removed + 1))
    echo "retention: removed $old_backup (freed $((freed / 1048576)) MB)"
  done < <(find "$BACKUP_DIR" -maxdepth 1 -type f -name 'traccar-full-*.tar.gz' -printf '%T@ %f\n' \
      | sort -rn \
      | awk -v keep="$keep" 'NR > keep { print $2 }')
  if [[ "$removed" -gt 0 ]]; then
    echo "retention: kept the $keep newest archive(s)"
  fi
}

cleanup() {
  local exit_code=$?
  trap - EXIT

  # H2 requires a stopped service for a consistent file-level copy. Always
  # restore service availability, including when a later backup step fails.
  if [[ "$STOPPED" == "1" ]]; then
    echo "$(date '+%F %T') — restarting traccar during cleanup"
    systemctl start traccar || exit_code=1
    STOPPED=0
  fi

  if [[ -n "$TMP" && -d "$TMP" ]]; then
    rm -rf "$TMP" || true
  fi

  if [[ "$SUCCESS" == "1" && "$exit_code" == "0" ]]; then
    write_progress "completed" 100 "Backup completed successfully"
    echo "===== $(date '+%F %T') — backup done ====="
  else
    write_progress "failed" "$CURRENT_PERCENT" "Backup failed; check backup.log"
    echo "===== $(date '+%F %T') — backup failed (exit $exit_code) ====="
  fi
  exit "$exit_code"
}
trap cleanup EXIT

write_progress "running" "$CURRENT_PERCENT" "Backup started"

STAMP="$(date +%F-%H%M)"
OUT="$BACKUP_DIR/traccar-full-$STAMP.tar.gz"

# ─── v2 step 1: free space first (retention before any heavy work) ─────────
write_progress "running" 2 "Applying backup retention policy"
apply_retention "$KEEP"

# ─── v2 step 2: preflight — never stop the service for a doomed backup ─────
if [[ ! -f "$DEPLOY/traccar.xml" ]]; then
  echo "preflight: $DEPLOY/traccar.xml not found; aborting before any changes"
  CURRENT_PERCENT=2
  exit 2
fi

SRC_TOTAL_BYTES="$(du -sb "$DEPLOY" 2>/dev/null | awk 'NR==1 { print $1 }')"
SRC_LOGS_BYTES="$(du -sb "$DEPLOY/logs" 2>/dev/null | awk 'NR==1 { print $1 }')"
SRC_LOGS_BYTES="${SRC_LOGS_BYTES:-0}"
SRC_BYTES=$((SRC_TOTAL_BYTES - SRC_LOGS_BYTES))
(( SRC_BYTES < 1048576 )) && SRC_BYTES=1048576   # sanity floor for tiny/empty trees

SRC_DB_BYTES="$(du -sb "$DEPLOY/database" 2>/dev/null | awk 'NR==1 { print $1 }')"
SRC_MEDIA_BYTES="$(du -sb "$DEPLOY/media" 2>/dev/null | awk 'NR==1 { print $1 }')"
SRC_DB_BYTES="${SRC_DB_BYTES:-0}"
SRC_MEDIA_BYTES="${SRC_MEDIA_BYTES:-0}"
SRC_OTHER_BYTES=$((SRC_BYTES - SRC_DB_BYTES - SRC_MEDIA_BYTES))
echo "source breakdown: total=$((SRC_TOTAL_BYTES / 1048576)) MB, excluded logs=$((SRC_LOGS_BYTES / 1048576)) MB, database=$((SRC_DB_BYTES / 1048576)) MB, media=$((SRC_MEDIA_BYTES / 1048576)) MB, other=$((SRC_OTHER_BYTES / 1048576)) MB"

STAGE_BASE="${BACKUP_TMPDIR:-$BACKUP_DIR}"
mkdir -p "$STAGE_BASE"
STAGE_FS_AVAIL="$(fs_avail_bytes "$STAGE_BASE")"
BACKUP_FS_AVAIL="$(fs_avail_bytes "$BACKUP_DIR")"
STAGE_FS_AVAIL="${STAGE_FS_AVAIL:-0}"
BACKUP_FS_AVAIL="${BACKUP_FS_AVAIL:-0}"
echo "preflight: staging fs avail $((STAGE_FS_AVAIL / 1048576)) MB, backup fs avail $((BACKUP_FS_AVAIL / 1048576)) MB"

REQUIRED_BYTES=$((SRC_BYTES * 115 / 100 + MIN_FREE_MARGIN_MB * 1048576))
if [[ "$STAGE_FS_AVAIL" -lt "$REQUIRED_BYTES" || "$BACKUP_FS_AVAIL" -lt "$REQUIRED_BYTES" ]]; then
  echo "preflight: NOT ENOUGH DISK SPACE — estimated archive need $((REQUIRED_BYTES / 1048576)) MB (source $((SRC_BYTES / 1048576)) MB + margin)"
  echo "preflight hint: delete or move old archives (ls -lh \"$BACKUP_DIR\"), enlarge the volume, or reduce KEEP."
  echo "preflight hint: check the largest consumers with: du -xh / --max-depth=2 2>/dev/null | sort -h | tail -20"
  CURRENT_PERCENT=2
  exit 2
fi

TMP="$(mktemp -d "$STAGE_BASE/.staging.XXXXXXXX")"

# Detect database type using the same Traccar configuration as the cron job.
DB_TYPE="$DB_TYPE_OVERRIDE"
if [[ -z "$DB_TYPE" ]]; then
  DB_TYPE="h2"
  if grep -qi "postgresql" "$DEPLOY/traccar.xml"; then
    DB_TYPE="postgresql"
  fi
fi
write_progress "running" 5 "Detected $DB_TYPE database"

if [[ "$DB_TYPE" == "h2" ]]; then
  write_progress "running" 12 "Stopping Traccar for consistent H2 backup"
  systemctl stop traccar
  STOPPED=1
fi

mkdir -p "$TMP/etc/nginx"

# 1) Full Traccar deployment folder, excluding runtime log files. The source
#    path follows DEPLOY (-C dirname $DEPLOY + basename) instead of the
#    hard-coded /opt traccar of v1, so non-standard installs work too.
write_progress "running" 25 "Archiving Traccar deployment"
tar czf "$TMP/opt-traccar.tar.gz" --exclude='traccar/logs' \
    -C "$(dirname "$DEPLOY")" "$(basename "$DEPLOY")"

# 2) PostgreSQL logical backup (same database and role as the automatic job).
if [[ "$DB_TYPE" == "postgresql" ]]; then
  write_progress "running" 48 "Dumping PostgreSQL database"
  sudo -u postgres pg_dump traccar | gzip > "$TMP/traccar-db.sql.gz"
fi

# 3) System service, Nginx site and deployment script.
write_progress "running" 65 "Collecting system configuration"
cp /etc/systemd/system/traccar.service "$TMP/" || true
cp /etc/nginx/sites-available/traccar "$TMP/etc/nginx/" || true
cp /home/mustafa/traccar-deploy.sh "$TMP/" || true

# 4) Restore script and HTTPS certificates.
write_progress "running" 74 "Collecting restore script and HTTPS certificates"
cp /usr/local/bin/traccar-restore.sh "$TMP/" || true
tar czf "$TMP/letsencrypt.tar.gz" -C /etc letsencrypt || true

# Resume H2 service before final archive validation; cleanup is still a fallback.
if [[ "$STOPPED" == "1" ]]; then
  write_progress "running" 82 "Starting Traccar after H2 snapshot"
  systemctl start traccar
  STOPPED=0
fi

# 5) Build the final archive and verify that it can be read completely.
write_progress "running" 88 "Creating final backup archive"
tar czf "$OUT" -C "$TMP" .
write_progress "running" 93 "Checking archive integrity"
tar tzf "$OUT" > /dev/null
echo "archive integrity: OK"
echo "backup file: $OUT ($(du -h "$OUT" | cut -f1))"

# 6) Verify service health after the H2 stop/start cycle.
write_progress "running" 96 "Checking Traccar service health"
if ! systemctl is-active --quiet traccar; then
  systemctl restart traccar
  echo "traccar restarted"
fi

# 7) Retain only the newest KEEP archives (idempotent safety net after success).
write_progress "running" 98 "Applying backup retention policy"
apply_retention "$KEEP"

CURRENT_PERCENT=99
SUCCESS=1
write_progress "running" "$CURRENT_PERCENT" "Backup archive verified; finalizing"
