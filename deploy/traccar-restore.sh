#!/usr/bin/env bash
# Usage: sudo bash traccar-restore.sh /var/backups/traccar/traccar-full-<DATE>.tar.gz
set -euo pipefail

ARCHIVE="${1:-}"
[ -f "$ARCHIVE" ] || { echo "Usage: sudo bash $0 <backup.tar.gz>"; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
echo "==> 1) باز کردن بکاپ..."
tar xzf "$ARCHIVE" -C "$WORK"

echo "==> 2) نصب پیش‌نیازها (روی سرور تازه؛ اگر موجود است رد می‌شود)..."
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq openjdk-21-jdk nginx postgresql ufw || true

echo "==> 3) ساخت کاربر سرویس..."
id -u traccar &>/dev/null || useradd -r -M -s /usr/sbin/nologin traccar

echo "==> 4) بازگردانی /opt/traccar (برنامه + کانفیگ + داده‌ها)..."
rm -rf /opt/traccar
mkdir -p /opt/traccar
tar xzf "$WORK/opt-traccar.tar.gz" -C /opt
mkdir -p /opt/traccar/logs /opt/traccar/database /opt/traccar/media

echo "==> 5) بازگردانی systemd و nginx و گواهی HTTPS..."
cp "$WORK/traccar.service" /etc/systemd/system/traccar.service
systemctl daemon-reload
if [ -f "$WORK/etc/nginx/traccar" ]; then
  cp "$WORK/etc/nginx/traccar" /etc/nginx/sites-available/traccar
  ln -sf /etc/nginx/sites-available/traccar /etc/nginx/sites-enabled/traccar
  rm -f /etc/nginx/sites-enabled/default
  nginx -t
fi
[ -f "$WORK/letsencrypt.tar.gz" ] && tar xzf "$WORK/letsencrypt.tar.gz" -C /etc

echo "==> 6) بازیابی دیتابیس PostgreSQL (اگر در بکاپ بود)..."
if [ -f "$WORK/traccar-db.sql.gz" ]; then
  systemctl enable --now postgresql
  DBPASS=$(grep -oP "key='database.password'>\K[^<]+" /opt/traccar/traccar.xml || true)
  sudo -u postgres psql -tc "SELECT 1 FROM pg_roles WHERE rolname='traccar'" | grep -q 1 || \
    sudo -u postgres psql -c "CREATE USER traccar WITH PASSWORD '${DBPASS}';"
  sudo -u postgres psql -c "DROP DATABASE IF EXISTS traccar;"
  sudo -u postgres psql -c "CREATE DATABASE traccar OWNER traccar;"
  gunzip -c "$WORK/traccar-db.sql.gz" | sudo -u postgres psql -d traccar -q
fi
# اگر H2 باشد، دیتابیس به‌همراه /opt/traccar در گام 4 برمی‌گردد

echo "==> 7) فایروال..."
for P in 22 80 443 5055 5023; do ufw allow $P/tcp >/dev/null 2>&1 || true; done
ufw --force enable >/dev/null 2>&1 || true

echo "==> 8) راه‌اندازی..."
chown -R traccar:traccar /opt/traccar
systemctl enable --now traccar
systemctl reload nginx 2>/dev/null || systemctl restart nginx
sleep 5
systemctl --no-pager status traccar | head -n 5
echo "==> بازیابی کامل شد. آدرس https://keyhangps.cloud را تست کنید."
