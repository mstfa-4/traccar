#!/usr/bin/env bash
#
# traccar-backup.sh — v4 (web download + web delete)
#
# Shared automatic/manual backup implementation for the Traccar fork.
# The API (BackupResource) invokes this same script through sudo; the nightly
# cron invokes it as root. Keep archive contents and all external contracts
# identical for both paths:
#   - backup.log markers: "===== ... — backup start/done/failed =====",
#     "archive integrity: OK", "backup file: ..."
#   - progress file format: timestamp|state|percent|message|pid
#     (states: running / completed / failed)
#   - arguments: $1 = backup dir, $2 = progress file, $3 = options file (v3,
#     optional; env BACKUP_OPTIONS_FILE is also honoured)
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
# New in v3 (offline maps toggle, settings/backups page):
#   The Traccar API (BackupResource) maintains data/backup-options.conf inside
#   the deployment data folder. INCLUDE_OFFLINE_MAPS=1 archives the offline
#   PMTiles map folder (default $DEPLOY/data/offline-maps); INCLUDE_OFFLINE_MAPS=0
#   or a missing file EXCLUDES it (default is OFF) and subtracts its size from
#   the preflight free-space estimate, so excluding large maps can rescue a
#   nightly backup that would otherwise hit ENOSPC. The same file governs the
#   nightly cron backup, so the web switch controls both backup paths.
#
# New in v4 (web download fix + web delete):
#   1. Deterministic permissions: the backup directory (0755) and every
#      archive (0644) are chmod'ed explicitly. Archives created by root via
#      sudo were readable anyway (umask 022), but a directory that predates
#      this script with a restrictive mode made the web download endpoint
#      abort mid-stream — the browser only shows a useless ERR_INVALID_RESPONSE.
#   2. "traccar-backup.sh --delete BACKUP_DIR NAME" removes ONE archive after
#      validating the name, checking canonical containment inside BACKUP_DIR
#      and refusing while a backup is running. The API DELETE endpoint invokes
#      it through the existing sudoers rule, so no root/sudo password ever
#      travels through the web server, and every deletion is audited in
#      backup.log.
#
set -Eeuo pipefail

# v4: the --delete flag is parsed before any other argument so the existing
# positional contract for backup runs (dir, progress file, options file)
# stays untouched.
DELETE_MODE=0
if [[ "${1:-}" == "--delete" ]]; then
  DELETE_MODE=1
  shift
fi

BACKUP_DIR="${1:-${BACKUP_DIR:-/var/backups/traccar}}"
DEPLOY="${DEPLOY:-/opt/traccar}"
KEEP="${KEEP:-7}"
PROGRESS_FILE="${2:-${BACKUP_PROGRESS_FILE:-$BACKUP_DIR/backup-progress.txt}}"
# v3: options file (offline maps toggle). Written by BackupResource; the third
# argument / env is used on manual runs, the cron path falls back to the file
# next to the deployment data folder.
OPTIONS_FILE="${3:-${BACKUP_OPTIONS_FILE:-$DEPLOY/data/backup-options.conf}}"

# v2 knobs (all optional):
BACKUP_TMPDIR="${BACKUP_TMPDIR:-}"            # staging base dir; default $BACKUP_DIR
DB_TYPE_OVERRIDE="${DB_TYPE:-}"               # h2 | postgresql; default: auto-detect
MIN_FREE_MARGIN_MB="${BACKUP_MIN_FREE_MARGIN_MB:-512}"
LOG_MAX_BYTES="${BACKUP_LOG_MAX_BYTES:-10485760}"

# ─── v4: --delete mode ────────────────────────────────────────────────────────
# Usage: traccar-backup.sh --delete BACKUP_DIR NAME
# Runs BEFORE the backup machinery (umask/locking/log redirect/progress file)
# starts, so a deletion can never interfere with a backup's bookkeeping. The
# Java API builds this invocation with the same sudoers-restricted rule that
# the manual backup uses.
if [[ "$DELETE_MODE" == "1" ]]; then

  fail_delete() {
    echo "delete failed: $1" >&2
    exit 3
  }

  DELETE_NAME="${2:-}"
  [[ -n "$DELETE_NAME" ]] || fail_delete "usage: traccar-backup.sh --delete BACKUP_DIR NAME"
  [[ -d "$BACKUP_DIR" ]] || fail_delete "backup directory does not exist: $BACKUP_DIR"
  [[ "$DELETE_NAME" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*\.tar\.gz$ ]] \
    || fail_delete "invalid archive name: $DELETE_NAME"

  # Refuse while a backup is running (progress state + live pid).
  PROGRESS_FILE="$BACKUP_DIR/backup-progress.txt"
  if [[ -r "$PROGRESS_FILE" ]]; then
    _del_state="$(awk -F'|' 'NR==1 { print $2 }' "$PROGRESS_FILE" 2>/dev/null || true)"
    _del_pid="$(awk -F'|' 'NR==1 { print $5 }' "$PROGRESS_FILE" 2>/dev/null | tr -d '[:space:]' || true)"
    if [[ "$_del_state" == "running" && "$_del_pid" =~ ^[0-9]+$ ]] && kill -0 "$_del_pid" 2>/dev/null; then
      fail_delete "a backup is currently running (pid $_del_pid); try again later"
    fi
  fi

  # Containment: the canonical path must resolve INSIDE the backup directory.
  _dir_canon="$(readlink -f -- "$BACKUP_DIR")"
  _target_canon="$(readlink -f -- "$BACKUP_DIR/$DELETE_NAME" 2>/dev/null || true)"
  [[ -n "$_target_canon" && "$_target_canon" == "$_dir_canon/"* ]] \
    || fail_delete "archive resolves outside the backup directory"
  [[ -f "$_target_canon" && "$(basename "$_target_canon")" == "$DELETE_NAME" ]] \
    || fail_delete "archive not found: $DELETE_NAME"

  _freed="$(du -B1 "$_target_canon" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
  _freed="${_freed:-0}"
  rm -f -- "$_target_canon"
  printf '%s — delete: %s (freed %s MB, by %s)\n' \
    "$(date '+%F %T')" "$DELETE_NAME" "$((_freed / 1048576))" \
    "${SUDO_USER:-$(id -un 2>/dev/null || echo unknown)}" >> "$BACKUP_DIR/backup.log"
  echo "deleted: $DELETE_NAME (freed $((_freed / 1048576)) MB)"
  exit 0
fi

umask 022
mkdir -p "$BACKUP_DIR"
# v4: deterministic directory permissions. The web download endpoint reads
# these archives as the (non-root) service user; a restrictive inherited mode
# on a pre-existing directory would break the download mid-stream.
chmod 0755 "$BACKUP_DIR" 2>/dev/null || true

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

# ─── v3: read the offline-maps toggle from the backup options file ──────────
# Parse (never "source") the file: it is written by the Traccar service user
# and this script runs as root, so only well-formed KEY=VALUE lines are read.
# Missing file / missing key / any value other than 1|true → maps EXCLUDED.
INCLUDE_OFFLINE_MAPS_OPT="0"
OFFLINE_MAPS_DIR_OPT=""
if [[ -r "$OPTIONS_FILE" ]]; then
  _option_value="$(sed -n 's/^INCLUDE_OFFLINE_MAPS=//p' "$OPTIONS_FILE" | head -n 1 | tr -d '[:space:]')"
  if [[ "$_option_value" == "1" || "$_option_value" == "true" || "$_option_value" == "TRUE" ]]; then
    INCLUDE_OFFLINE_MAPS_OPT="1"
  fi
  _option_value="$(sed -n 's/^OFFLINE_MAPS_DIR=//p' "$OPTIONS_FILE" | head -n 1 | tr -d '[:space:]')"
  if [[ "$_option_value" == /* ]]; then
    OFFLINE_MAPS_DIR_OPT="$_option_value"
  fi
fi

# Fallback when the options file carries no absolute directory (e.g. a
# hand-written file without OFFLINE_MAPS_DIR): read offlineMaps.path from
# traccar.xml (root-level first, then conf/, matching where the install keeps
# its config) and resolve a relative path against DEPLOY, exactly like the
# server resolves it against its working directory.
if [[ -z "$OFFLINE_MAPS_DIR_OPT" ]]; then
  _xml=""
  if [[ -r "$DEPLOY/traccar.xml" ]]; then
    _xml="$DEPLOY/traccar.xml"
  elif [[ -r "$DEPLOY/conf/traccar.xml" ]]; then
    _xml="$DEPLOY/conf/traccar.xml"
  fi
  if [[ -n "$_xml" ]]; then
    _option_value="$(sed -n "s|.*<entry key=['\"]offlineMaps.path['\"]>\([^<]*\)</entry>.*|\1|p" "$_xml" | head -n 1 | tr -d '[:space:]')"
    if [[ -n "$_option_value" ]]; then
      case "$_option_value" in
        /*) OFFLINE_MAPS_DIR_OPT="$_option_value" ;;
        *)  OFFLINE_MAPS_DIR_OPT="$DEPLOY/${_option_value#./}" ;;
      esac
    fi
  fi
fi

if [[ -z "$OFFLINE_MAPS_DIR_OPT" ]]; then
  OFFLINE_MAPS_DIR_OPT="$DEPLOY/data/offline-maps"
fi

# Normalize: strip trailing slashes (a trailing slash would break the tar
# exclude pattern, which matches member names stored without one).
while [[ "$OFFLINE_MAPS_DIR_OPT" == */ && "$OFFLINE_MAPS_DIR_OPT" != "/" ]]; do
  OFFLINE_MAPS_DIR_OPT="${OFFLINE_MAPS_DIR_OPT%/}"
done

# Tar member path of the maps folder, only when it lives inside the deployment
# tree that gets archived. An empty value means the archive never contained
# the maps (e.g. custom offlineMaps.path outside DEPLOY), so the toggle is a
# no-op for the archive contents.
DEPLOY_BASE="$(basename "$DEPLOY")"
OFFLINE_MAPS_TAR_PATH=""
if [[ "$OFFLINE_MAPS_DIR_OPT" == "$DEPLOY"/* ]]; then
  _relative="${OFFLINE_MAPS_DIR_OPT#"$DEPLOY/"}"
  if [[ -n "$_relative" && "$_relative" != "." ]]; then
    OFFLINE_MAPS_TAR_PATH="$DEPLOY_BASE/$_relative"
  fi
fi

echo "offline maps toggle: INCLUDE_OFFLINE_MAPS=$INCLUDE_OFFLINE_MAPS_OPT, dir $OFFLINE_MAPS_DIR_OPT, tar path ${OFFLINE_MAPS_TAR_PATH:-<outside archive>}, options file $OPTIONS_FILE"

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

# v3 note on the du probes below: each probe carries "|| true" so that a
# missing optional folder (logs/database/media/offline maps) can never abort
# the whole backup through pipefail + set -e. With pipefail, "du missing_dir |
# awk" would otherwise return du's non-zero exit inside the command
# substitution and kill the script (an empty variable from a failed du would
# also break the arithmetic under set -u). Missing folders are already
# normalised to 0 with the "${VAR:-0}" fallbacks.
SRC_TOTAL_BYTES="$(du -sb "$DEPLOY" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
SRC_LOGS_BYTES="$(du -sb "$DEPLOY/logs" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
SRC_LOGS_BYTES="${SRC_LOGS_BYTES:-0}"
SRC_TOTAL_BYTES="${SRC_TOTAL_BYTES:-0}"
SRC_BYTES=$((SRC_TOTAL_BYTES - SRC_LOGS_BYTES))
(( SRC_BYTES < 1048576 )) && SRC_BYTES=1048576   # sanity floor for tiny/empty trees

SRC_DB_BYTES="$(du -sb "$DEPLOY/database" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
SRC_MEDIA_BYTES="$(du -sb "$DEPLOY/media" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
SRC_DB_BYTES="${SRC_DB_BYTES:-0}"
SRC_MEDIA_BYTES="${SRC_MEDIA_BYTES:-0}"

# v3: size of the offline maps folder (measured wherever it lives, so the log
# stays meaningful even for a custom offlineMaps.path outside DEPLOY). The
# folder may legitimately not exist yet (no maps uploaded) — hence || true.
SRC_MAPS_BYTES="$(du -sb "$OFFLINE_MAPS_DIR_OPT" 2>/dev/null | awk 'NR==1 { print $1 }' || true)"
SRC_MAPS_BYTES="${SRC_MAPS_BYTES:-0}"

# v3: decide how the maps folder is treated by this run.
#   included         → archived (tar has no exclusion for it)
#   excluded         → tar-excluded and subtracted from the space estimate
#   outside-archive  → maps dir is not inside DEPLOY, so it was never archived;
#                      the toggle is a no-op and a warning is logged
if [[ "$INCLUDE_OFFLINE_MAPS_OPT" == "1" ]]; then
  if [[ -n "$OFFLINE_MAPS_TAR_PATH" ]]; then
    MAPS_MODE="included"
  else
    MAPS_MODE="outside-archive"
    echo "offline maps WARNING: $OFFLINE_MAPS_DIR_OPT is outside $DEPLOY; it is NOT part of the archive (toggle has no effect)"
  fi
else
  MAPS_MODE="excluded"
fi

# The maps folder is part of the deployment tree, so it was counted inside
# SRC_BYTES; make the "other" number add up for the reader.
SRC_COUNTED_MAPS_BYTES=0
if [[ "$MAPS_MODE" != "outside-archive" ]]; then
  SRC_COUNTED_MAPS_BYTES="$SRC_MAPS_BYTES"
fi
SRC_OTHER_BYTES=$((SRC_BYTES - SRC_DB_BYTES - SRC_MEDIA_BYTES - SRC_COUNTED_MAPS_BYTES))
(( SRC_OTHER_BYTES < 0 )) && SRC_OTHER_BYTES=0
echo "source breakdown: total=$((SRC_TOTAL_BYTES / 1048576)) MB, excluded logs=$((SRC_LOGS_BYTES / 1048576)) MB, database=$((SRC_DB_BYTES / 1048576)) MB, media=$((SRC_MEDIA_BYTES / 1048576)) MB, offline maps=$((SRC_COUNTED_MAPS_BYTES / 1048576)) MB (${MAPS_MODE}), other=$((SRC_OTHER_BYTES / 1048576)) MB"

# v3: preflight estimate honours the toggle — with maps excluded the archive
# is smaller, so a nightly backup can succeed even when free space would not
# hold a maps-included archive.
ESTIMATE_BYTES=$((SRC_BYTES - SRC_COUNTED_MAPS_BYTES))
(( ESTIMATE_BYTES < 1048576 )) && ESTIMATE_BYTES=1048576   # sanity floor for tiny/empty trees

STAGE_BASE="${BACKUP_TMPDIR:-$BACKUP_DIR}"
mkdir -p "$STAGE_BASE"
STAGE_FS_AVAIL="$(fs_avail_bytes "$STAGE_BASE")"
BACKUP_FS_AVAIL="$(fs_avail_bytes "$BACKUP_DIR")"
STAGE_FS_AVAIL="${STAGE_FS_AVAIL:-0}"
BACKUP_FS_AVAIL="${BACKUP_FS_AVAIL:-0}"
echo "preflight: staging fs avail $((STAGE_FS_AVAIL / 1048576)) MB, backup fs avail $((BACKUP_FS_AVAIL / 1048576)) MB"

# v3: the required space follows the toggle — with maps excluded the estimate
# is based on the tree WITHOUT the maps folder (ESTIMATE_BYTES).
REQUIRED_BYTES=$((ESTIMATE_BYTES * 115 / 100 + MIN_FREE_MARGIN_MB * 1048576))
if [[ "$STAGE_FS_AVAIL" -lt "$REQUIRED_BYTES" || "$BACKUP_FS_AVAIL" -lt "$REQUIRED_BYTES" ]]; then
  echo "preflight: NOT ENOUGH DISK SPACE — estimated archive need $((REQUIRED_BYTES / 1048576)) MB (source $((ESTIMATE_BYTES / 1048576)) MB, offline maps ${MAPS_MODE} + margin)"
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

# 1) Full Traccar deployment folder, excluding runtime log files and (v3) the
#    offline maps folder when the settings/backups switch is OFF. The source
#    path follows DEPLOY (-C dirname $DEPLOY + basename) instead of the
#    hard-coded /opt traccar of v1, so non-standard installs work too.
TAR_EXCLUDES=("--exclude=${DEPLOY_BASE}/logs")
if [[ "$MAPS_MODE" == "excluded" && -n "$OFFLINE_MAPS_TAR_PATH" ]]; then
  TAR_EXCLUDES+=("--exclude=${OFFLINE_MAPS_TAR_PATH}")
fi
write_progress "running" 25 "Archiving Traccar deployment (offline maps ${MAPS_MODE})"
tar czf "$TMP/opt-traccar.tar.gz" "${TAR_EXCLUDES[@]}" \
    -C "$(dirname "$DEPLOY")" "$DEPLOY_BASE"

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
# v4: deterministic archive permissions so the web download endpoint (running
# as the service user) can read root-created archives. Best-effort: a chmod
# failure must not fail an otherwise complete backup.
chmod 0644 "$OUT" 2>/dev/null || echo "WARNING: could not chmod 0644 $OUT"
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
