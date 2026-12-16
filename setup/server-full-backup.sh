#!/usr/bin/env bash
set -Eeuo pipefail
# =====================================================================
#  server-full-backup.sh — بکاپ کامل سطح‌فایل کل سرور روی درایو خارجی
#
#  اجرا (با کاربر دارای sudo):
#      sudo server-full-backup.sh /media/mustafa/BACKUP
#  آرگومان = نقطهٔ اتصال (mount point) درایو خارجی (فلش یا هارد)
#
#  خروجی:  <درایو>/server-full-YYYY-MM-DD-HHMM/
#    server-rootfs.tar.gz   کل سیستم‌فایل (بدون proc/sys/dev/run/tmp)
#    boot.tar.gz/_boot_efi.tar.gz   پارتیشن‌های boot/EFI در صورت جدا بودن
#    traccar-app-backup.tar.gz      بکاپ تازهٔ اپلیکیشن + دامپ دیتابیس
#    pg-globals.sql                 نقش‌ها و مجوزهای PostgreSQL (در صورت وجود)
#    packages-manual.txt            فهرست بسته‌های نصب‌شدهٔ دستی apt
#    packages-dpkg.txt              فهرست کامل بسته‌ها
#    disk-layout-*.sfdisk.txt       نقشهٔ پارتیشن‌بندی هر دیسک
#    lsblk.txt / blkid.txt          شناسه‌ها و ساختار دیسک‌ها
#    system-info.txt                نسخهٔ OS، هاست‌نیم، کرنل، شبکه، ماونت‌ها
#    SHA256SUMS                     کنترل صحت آرشیوها
#    RESTORE.txt                    خلاصهٔ دستورهای بازگردانی
#
#  نگهداری: به‌طور پیش‌فرض ۳ بکاپ کامل آخر روی درایو می‌ماند
#           (تغییر: KEEP=5 sudo server-full-backup.sh ...)
# =====================================================================

KEEP="${KEEP:-3}"
DEST_ROOT="${1:-}"

if [[ -z "$DEST_ROOT" ]]; then
    echo "استفاده: sudo $0 /media/mustafa/BACKUP" >&2
    exit 1
fi
if [[ $EUID -ne 0 ]]; then
    echo "خطا: این اسکریپت باید با sudo اجرا شود." >&2
    exit 1
fi
if ! findmnt --mountpoint "$DEST_ROOT" >/dev/null; then
    echo "خطا: درایو مقصد متصل (mount) نیست: $DEST_ROOT" >&2
    echo "ابتدا درایو خارجی را وصل کرده و منتظر mount شدن آن شوید." >&2
    exit 1
fi
SRC_DEV="$(findmnt -no SOURCE /)"
DST_DEV="$(findmnt -no SOURCE "$DEST_ROOT")"
if [[ "$SRC_DEV" == "$DST_DEV" ]]; then
    echo "خطا: مقصد روی همان دیسک سیستم (/) است؛ درایو خارجی جدا وصل کنید." >&2
    exit 1
fi

ROOT_USED_KB="$(df -k --output=used / | tail -1 | tr -d ' ')"
AVAIL_KB="$(df -k --output=avail "$DEST_ROOT" | tail -1 | tr -d ' ')"
echo "==> فضای مصرفی دیسک سیستم: $((ROOT_USED_KB / 1024)) MB — فضای خالی درایو مقصد: $((AVAIL_KB / 1024)) MB"
if (( ROOT_USED_KB > AVAIL_KB )); then
    echo "!! هشدار: فضای درایو مقصد کمتر از داده‌های سرور است؛ بکاپ ممکن است ناقص بماند." >&2
fi

STAMP="$(date +%F-%H%M)"
DEST="$DEST_ROOT/server-full-$STAMP"
mkdir -p "$DEST"

echo "==> 1) بکاپ تازهٔ اپلیکیشن Traccar (شامل دامپ دیتابیس)"
if [[ -x /usr/local/bin/traccar-backup.sh ]]; then
    if /usr/local/bin/traccar-backup.sh; then
        echo "    بکاپ اپلیکیشن با موفقیت انجام شد."
    else
        echo "    هشدار: بکاپ اپلیکیشن ناموفق بود (شاید یکی در حال اجراست)؛ با جدیدترین آرشیو موجود ادامه می‌دهیم." >&2
    fi
else
    echo "    هشدار: /usr/local/bin/traccar-backup.sh پیدا نشد؛ فقط بکاپ سطح فایل گرفته می‌شود." >&2
fi
LATEST_APP_BACKUP=""
if compgen -G '/var/backups/traccar/traccar-full-*.tar.gz' >/dev/null; then
    LATEST_APP_BACKUP="$(ls -t /var/backups/traccar/traccar-full-*.tar.gz | head -1)"
fi

echo "==> 2) ثبت اطلاعات سیستم و ساختار دیسک"
{
    echo "### تاریخ بکاپ: $(date)"
    echo "### هاست‌نیم: $(hostname)"
    lsb_release -a 2>/dev/null || cat /etc/os-release
    uname -a
    echo
    echo "### شبکه:"
    ip -brief addr 2>/dev/null || true
    echo
    echo "### ماونت‌ها:"
    findmnt -l 2>/dev/null | head -50
} > "$DEST/system-info.txt"
lsblk -f > "$DEST/lsblk.txt" 2>&1 || true
blkid > "$DEST/blkid.txt" 2>&1 || true
lsblk -dno NAME,TYPE | awk '$2=="disk"{print $1}' | while read -r d; do
    sfdisk -d "/dev/$d" > "$DEST/disk-layout-${d}.sfdisk.txt" 2>/dev/null || true
done
apt-mark showmanual > "$DEST/packages-manual.txt" 2>/dev/null || true
dpkg --get-selections > "$DEST/packages-dpkg.txt" 2>/dev/null || true

echo "==> 3) دامپ سراسری PostgreSQL (نقش‌ها و مجوزها)"
if command -v psql >/dev/null 2>&1 && id postgres >/dev/null 2>&1; then
    if ! sudo -u postgres pg_dumpall --globals-only > "$DEST/pg-globals.sql" 2>/dev/null; then
        echo "    هشدار: pg_dumpall ناموفق بود (شاید PostgreSQL نصب نیست)." >&2
    fi
else
    echo "    PostgreSQL یافت نشد (احتمالاً دیتابیس H2 است)؛ این مرحله رد شد."
fi

echo "==> 4) آرشیو کامل سیستم‌فایل (این مرحله طولانی است — صبر کنید)"
TAR_RC=0
tar czf "$DEST/server-rootfs.tar.gz" \
    --one-file-system \
    --numeric-owner \
    --exclude='./proc/*' \
    --exclude='./sys/*' \
    --exclude='./dev/*' \
    --exclude='./run/*' \
    --exclude='./tmp/*' \
    --exclude='./var/cache/apt/archives/*.deb' \
    --exclude='./var/lib/postgresql/*' \
    --exclude='./var/backups/traccar/*' \
    --exclude='./home/*/.cache' \
    --exclude='./home/*/traccar-web/node_modules' \
    --exclude='./home/*/.gradle' \
    -C / . || TAR_RC=$?
if (( TAR_RC == 1 )); then
    echo "    نکته: چند فایل هنگام آرشیو در حال تغییر بودند (لاگ‌ها و...) — طبیعی است."
elif (( TAR_RC > 1 )); then
    echo "خطا: ساخت آرشیو سیستم‌فایل شکست خورد (کد $TAR_RC)." >&2
    exit "$TAR_RC"
fi

echo "==> 5) پارتیشن‌های boot جداگانه (در صورت وجود)"
for m in /boot /boot/efi; do
    if mountpoint -q "$m" 2>/dev/null; then
        name="${m//\//_}"
        tar czf "$DEST/${name}.tar.gz" --numeric-owner --one-file-system -C / "${m#/}"
        echo "    $m اضافه شد ($name.tar.gz)"
    fi
done

echo "==> 6) کپی بکاپ اپلیکیشن Traccar"
if [[ -n "$LATEST_APP_BACKUP" ]]; then
    cp "$LATEST_APP_BACKUP" "$DEST/traccar-app-backup.tar.gz"
    echo "    $(basename "$LATEST_APP_BACKUP") → traccar-app-backup.tar.gz"
else
    echo "    هشدار: هیچ آرشیو اپلیکیشنی در /var/backups/traccar پیدا نشد." >&2
fi

echo "==> 7) کنترل صحت (SHA-256)"
sha256sum "$DEST"/*.tar.gz > "$DEST/SHA256SUMS"
if [[ -f "$DEST/pg-globals.sql" ]]; then
    ( cd "$DEST" && sha256sum pg-globals.sql >> SHA256SUMS )
fi

echo "==> 8) حذف بکاپ‌های قدیمی روی درایو (نگهداری $KEEP نسخهٔ آخر)"
( cd "$DEST_ROOT" && ls -1dt server-full-* | tail -n +$((KEEP + 1)) | xargs -r rm -rf -- ) || true

cat > "$DEST/RESTORE.txt" <<'EOF'
راهنمای کوتاه بازگردانی (شرح کامل: سند «راهنمای بکاپ کامل سرور و بازگردانی»)
=====================================================================

بازگردانی سریع روی هارد/سرور جدید با تصویر Clonezilla:
  تصویر دیسک کل سرور جداگانه با Clonezilla گرفته شده است؛ اگر آن را دارید،
  فقط با بوت فلش Clonezilla و گزینهٔ restoredisk همه‌چیز برمی‌گردد.

بازگردانی فایل‌محور روی سرور تازه (خلاصه):
  1) اوبونتو هم‌نسخهٔ فایل system-info.txt نصب شود و کاربر mustafa ساخته شود.
  2) sha256sum -c SHA256SUMS  ← صحت آرشیوها.
  3) بسته‌ها:  xargs apt install -y < packages-manual.txt
  4) بازگردانی انتخابی از server-rootfs.tar.gz:
       sudo tar xzf server-rootfs.tar.gz -C / \
         ./opt/traccar ./home/mustafa ./usr/local/bin \
         ./etc/nginx ./etc/sudoers.d ./etc/systemd/system/traccar.service \
         ./etc/letsencrypt ./etc/cron.d ./var/spool/cron --numeric-owner
  5) دیتابیس PostgreSQL:
       sudo -u postgres psql -f pg-globals.sql
       از traccar-app-backup.tar.gz فایل traccar-db.sql.gz را خارج و بازیابی کنید.
     دیتابیس H2: از traccar-app-backup.tar.gz فایل opt-traccar.tar.gz را روی
       /opt/traccar باز کنید (سرویس هنگام بکاپ متوقف بوده و فایل‌ها سالم‌اند).
  6) sudo systemctl daemon-reload
     sudo systemctl enable --now traccar nginx
EOF

echo ""
echo "بکاپ کامل سرور با موفقیت انجام شد:"
echo "    مسیر: $DEST"
du -sh "$DEST" | awk '{print "    حجم کل: " $1}'
df -h "$DEST_ROOT" | tail -1 | awk '{print "    فضای باقی‌ماندهٔ درایو: " $4}'
