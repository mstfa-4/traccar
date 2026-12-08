#!/usr/bin/env bash
set -Eeuo pipefail

# Shared automatic/manual backup implementation.
# The API invokes this same script; keep archive contents identical for both paths.
BACKUP_DIR="${1:-${BACKUP_DIR:-/var/backups/traccar}}"
DEPLOY="${DEPLOY:-/opt/traccar}"
KEEP="${KEEP:-7}"
PROGRESS_FILE="${2:-${BACKUP_PROGRESS_FILE:-$BACKUP_DIR/backup-progress.txt}}"

umask 022
mkdir -p "$BACKUP_DIR"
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
  local timestamp temp_file
  timestamp="$(date '+%F %T')"
  message="${message//|/-}"
  message="${message//$'\n'/ }"
  temp_file="${PROGRESS_FILE}.tmp.$$"
  printf '%s|%s|%s|%s|%s\n' "$timestamp" "$state" "$percent" "$message" "$$" > "$temp_file"
  chmod 0644 "$temp_file"
  mv -f "$temp_file" "$PROGRESS_FILE"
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
TMP="$(mktemp -d)"

# Detect database type using the same Traccar configuration as the cron job.
DB_TYPE="h2"
if grep -qi "postgresql" "$DEPLOY/traccar.xml"; then
  DB_TYPE="postgresql"
fi
write_progress "running" 5 "Detected $DB_TYPE database"

if [[ "$DB_TYPE" == "h2" ]]; then
  write_progress "running" 12 "Stopping Traccar for consistent H2 backup"
  systemctl stop traccar
  STOPPED=1
fi

mkdir -p "$TMP/etc/nginx"

# 1) Full Traccar deployment folder, excluding runtime log files.
write_progress "running" 25 "Archiving Traccar deployment"
tar czf "$TMP/opt-traccar.tar.gz" --exclude='traccar/logs' -C /opt traccar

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

# 7) Retain only the newest KEEP archives.
write_progress "running" 98 "Applying backup retention policy"
find "$BACKUP_DIR" -maxdepth 1 -type f -name 'traccar-full-*.tar.gz' -printf '%T@ %f\n' \
  | sort -rn \
  | awk -v keep="$KEEP" 'NR > keep { print $2 }' \
  | while IFS= read -r old_backup; do
      [[ -n "$old_backup" ]] && rm -f -- "$BACKUP_DIR/$old_backup"
    done

CURRENT_PERCENT=99
SUCCESS=1
write_progress "running" "$CURRENT_PERCENT" "Backup archive verified; finalizing"
