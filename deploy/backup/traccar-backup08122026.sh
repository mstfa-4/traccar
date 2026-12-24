sudo tee /usr/local/bin/traccar-backup.sh > /dev/null <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

BACKUP_DIR="/var/backups/traccar"
DEPLOY="/opt/traccar"
KEEP=7

mkdir -p "$BACKUP_DIR"
exec >> "$BACKUP_DIR/backup.log" 2>&1
echo "===== $(date '+%F %T') — backup start ====="

STAMP=$(date +%F-%H%M)
OUT="$BACKUP_DIR/traccar-full-$STAMP.tar.gz"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

# تشخیص نوع دیتابیس از روی کانفیگ
DB_TYPE="h2"
grep -qi "postgresql" "$DEPLOY/traccar.xml" && DB_TYPE="postgresql"

STOPPED=0
if [ "$DB_TYPE" = "h2" ]; then
  systemctl stop traccar          # H2 فقط در حالت توقف سازگار است
  STOPPED=1
fi

mkdir -p "$TMP/etc/nginx"

# 1) کل پوشه سرویس (بدون لاگ‌ها)
tar czf "$TMP/opt-traccar.tar.gz" --exclude='traccar/logs' -C /opt traccar

# 2) دیتابیس PostgreSQL (آنلاین و سازگار)
if [ "$DB_TYPE" = "postgresql" ]; then
  sudo -u postgres pg_dump traccar | gzip > "$TMP/traccar-db.sql.gz"
fi

# 3) کانفیگ‌های سیستمی
cp /etc/systemd/system/traccar.service "$TMP/" || true
cp /etc/nginx/sites-available/traccar "$TMP/etc/nginx/" || true
cp /home/mustafa/traccar-deploy.sh "$TMP/" || true

# 4) اسکریپت بازیابی و گواهی HTTPS همراه بکاپ
cp /usr/local/bin/traccar-restore.sh "$TMP/" || true
tar czf "$TMP/letsencrypt.tar.gz" -C /etc letsencrypt || true

if [ "$STOPPED" = "1" ]; then
  systemctl start traccar
fi

# 5) ساخت آرشیو نهایی و تست سلامت
tar czf "$OUT" -C "$TMP" .
tar tzf "$OUT" > /dev/null && echo "archive integrity: OK"
echo "backup file: $OUT ($(du -h "$OUT" | cut -f1))"

# 6) سلامت سرویس بعد از چرخه توقف/اجرای مجدد
systemctl is-active --quiet traccar || { systemctl restart traccar; echo "traccar restarted"; }

# 7) نگهداری فقط ۷ نسخه آخر
ls -1t "$BACKUP_DIR"/traccar-full-*.tar.gz | tail -n +$((KEEP+1)) | xargs -r rm -f

# اگر مقصد دوم دارید، این خط را باز و مسیر بدهید:
# rsync -a "$BACKUP_DIR"/ /mnt/backup-hdd/traccar/

echo "===== $(date '+%F %T') — backup done ====="
EOF
sudo chmod +x /usr/local/bin/traccar-backup.sh