#!/usr/bin/env bash
set -Eeuo pipefail
# =====================================================================
#  traccar-deploy.sh — نسخهٔ اصلاح‌شده
#
#  تغییرات نسبت به نسخهٔ قبلی:
#   ۱) نصب خودکار «اسکریپت بکاپ دستی» و «فایل مجوز sudo» در هر بار اجرا
#      (/usr/local/bin/traccar-backup.sh و /etc/sudoers.d/traccar-backup)
#      → رفع خطای «sudo: I'm sorry traccar...» هنگام بکاپ دستی از رابط وب،
#        و جلوگیری از خراب‌شدن بکاپ پس از هر به‌روزرسانی.
#   ۲) بررسی وجود فایل‌های بکاپ در مخزن «قبل از» هر تغییری روی سیستم.
#   ۳) اعتبارسنجی فایل sudoers با visudo قبل از نصب نهایی (اگر نامعتبر
#      باشد، هیچ تغییری روی سیستم اعمال نمی‌شود).
#   ۴) تلهٔ خطا: اگر اسکریپت در میانهٔ کار شکست بخورد، سرویس traccar
#      دوباره روشن می‌شود تا سیستم بی‌خدمت نماند.
#   ۵) بررسی نهایی: تأیید مجوز sudo کاربر سرویس + وضعیت سرویس.
#   ۶) گام ۱ و ۲ بازنویسی شد: به‌جای «git pull --ff-only» (که وقتی فایلی
#      در سرور تغییر محلیِ کامیت‌نشده دارد و همان فایل در فورک هم تغییر
#      کرده، با خطای «Your local changes ... would be overwritten by
#      merge» کل deploy را متوقف می‌کند) از الگوی امن
#      fetch → stash → reset استفاده می‌شود:
#      • تغییرات محلی کامیت‌نشده به‌جای گیرانداختن deploy، در git stash
#        با برچسب تاریخ نگه داشته می‌شوند؛
#      • فایل‌های ردیابی‌نشده‌ای که فورک همان مسیرشان را track کرده هم
#        قبل از reset در stash پشتیبان می‌شوند (رونویسی بی‌پشتیبان نمی‌شود)؛
#      • کامیت محلی push‌نشده در شاخهٔ deploy-backup/… پشتیبان می‌شود؛
#      • فایل‌های ردیابی‌نشدهٔ معمولی (مثل .env) و پوشه‌های ignored
#        (مثل node_modules و build) دست‌نخورده می‌مانند.
#   ۷) در انتهای نسخهٔ قبلی یک «}» سرگردان وجود داشت که پایانِ اجراهای
#      موفق را با syntax error می‌شکست — حذف شد.
# =====================================================================

SRC="$HOME/traccar"        # مخزن اصلی (فورک traccar)
WEB="$HOME/traccar-web"    # کلون مستقل رابط وب (فورک traccar-web)
DEPLOY="/opt/traccar"

# --- فایل‌های بکاپ دستی (از مخزن سرورِ به‌روز) ---
BACKUP_SCRIPT_SRC="$SRC/tools/traccar-backup.sh"
SUDOERS_SRC="$SRC/setup/traccar-backup-sudoers"
BACKUP_SCRIPT_DST="/usr/local/bin/traccar-backup.sh"
SUDOERS_DST="/etc/sudoers.d/traccar-backup"

# --- تلهٔ خطا: سرویس را در صورت شکست اسکریپت روشن نگه دار ---
SERVICE_STOPPED=0
on_error() {
    if [[ "$SERVICE_STOPPED" == "1" ]]; then
        echo "!! خطا رخ داد؛ تلاش برای روشن‌کردن مجدد سرویس traccar ..." >&2
        sudo systemctl start traccar || true
    fi
    exit 1
}
trap on_error ERR

# ------------------------------------------------------------------
# sync_repo <مسیر-مخزن> <نام-نمایشی>
#
# همگام‌سازی امن مخزن با origin/master — جایگزین «git pull --ff-only».
# ترتیب کار:
#   ۱) fetch از origin؛
#   ۲) تغییرات محلیِ فایل‌های track‌شده → git stash (بدون از دست رفتن)؛
#   ۳) فایل‌های ردیابی‌نشدهٔ هم‌مسیر با فایل‌های جدید فورک → stash؛
#   ۴) کامیت‌های محلی push‌نشده → شاخهٔ پشتیبان deploy-backup/…؛
#   ۵) reset --hard به origin/master (working tree دقیقاً برابر فورک).
# ------------------------------------------------------------------
sync_repo() {
    local repo="$1" name="$2"
    local stash_msg
    local collisions=()
    local collisions_txt
    local incoming
    local ahead
    local backup_branch

    if [ ! -d "$repo/.git" ]; then
        echo "خطا: «$repo» مخزن گیت نیست یا وجود ندارد." >&2
        echo "       ابتدا آن را مطابق راهنمای setup کلون کنید." >&2
        exit 1
    fi

    cd "$repo"
    git fetch origin --prune

    stash_msg="auto-stash قبل از deploy ($name) — $(date '+%F %H:%M')"

    # ۱) تغییرات محلیِ فایل‌های track‌شده → stash
    #    (هویت جایگزین می‌دهیم تا حتی اگر user.name/email تنظیم نشده
    #    باشد هم stash کار کند)
    if git status --porcelain --ignore-submodules=all | grep -qv '^??'; then
        if ! git -c user.name='traccar-deploy' -c user.email='traccar-deploy@localhost' \
                stash push -m "$stash_msg" >/dev/null; then
            echo "خطا: ذخیرهٔ تغییرات محلی «$repo» در stash ممکن نشد؛ دستی بررسی کنید:" >&2
            echo "       git -C $repo status    و    git -C $repo stash" >&2
            exit 1
        fi
        echo "    ! تغییرات محلیِ کامیت‌نشده پیدا شد و در stash ذخیره شد (هیچ چیز از بین نمی‌رود)."
        echo "      بازیابی در صورت نیاز: git -C $repo stash list  سپس  git -C $repo stash pop"
    fi

    # ۲) فایل‌های ردیابی‌نشده‌ای که فورک همین مسیرشان را track کرده است →
    #    قبل از reset در stash پشتیبان می‌شوند تا نسخهٔ محلی‌شان
    #    بی‌پشتیبان رونویسی نشود. بقیهٔ فایل‌های ردیابی‌نشده سر جایشان می‌مانند.
    collisions_txt="$(
        git -c core.quotepath=false ls-files --others --exclude-standard \
        | grep -Fxf <(git -c core.quotepath=false ls-tree -r --name-only origin/master) \
        || true
    )"
    if [ -n "$collisions_txt" ]; then
        mapfile -t collisions <<< "$collisions_txt"
        git -c user.name='traccar-deploy' -c user.email='traccar-deploy@localhost' \
            stash push -u -m "$stash_msg (فایل‌های هم‌مسیر فورک)" -- "${collisions[@]}" >/dev/null
        echo "    ! فایل‌های ردیابی‌نشدهٔ محلی که فورک مسیرشان را track کرده، در stash ذخیره شد:"
        printf '      %s\n' "${collisions[@]}"
    fi

    # ۳) کامیت‌های محلی push‌نشده → شاخهٔ پشتیبان
    #    (قانون این سرور: تغییرات از ماشین توسعه push می‌شوند؛ سرور فقط مصرف‌کننده است)
    ahead="$(git log --oneline origin/master..HEAD 2>/dev/null || true)"
    if [ -n "$ahead" ]; then
        backup_branch="deploy-backup/$(date '+%Y%m%d-%H%M%S')"
        git branch "$backup_branch" HEAD >/dev/null
        echo "    ! کامیت محلی push‌نشده در «$name» پیدا شد؛ در شاخهٔ «$backup_branch» پشتیبان شد"
        echo "      و working tree با origin/master هم‌تراز می‌شود."
    fi

    # ۴) گزارش کامیت‌های جدید فورک
    incoming="$(git log --oneline HEAD..origin/master)"
    if [ -n "$incoming" ]; then
        echo "    کامیت‌های جدید فورک که اعمال می‌شوند:"
        printf '%s\n' "$incoming" | head -n 5 | sed 's/^/      /'
        if [ "$(printf '%s\n' "$incoming" | wc -l)" -gt 5 ]; then
            echo "      ... (فهرست کامل: git -C $repo log --oneline HEAD..origin/master)"
        fi
    else
        echo "    مخزن از قبل با فورک هم‌تراز است."
    fi

    # ۵) هم‌ترازسازی نهایی: working tree دقیقاً برابر origin/master
    #    (پوشه‌های ignored مثل node_modules و build دست‌نخورده می‌مانند)
    git reset --hard origin/master >/dev/null
    echo "    HEAD اکنون: $(git log --oneline -1)"
}

echo "==> 1) دریافت آخرین نسخه سرور از fork"
sync_repo "$SRC" "سرور traccar"

echo "==> 2) دریافت آخرین نسخه رابط وب از fork"
sync_repo "$WEB" "رابط وب traccar-web"

echo "==> 3) بررسی فایل‌های بکاپ در مخزن (قبل از هر تغییری روی سیستم)"
if [[ ! -f "$BACKUP_SCRIPT_SRC" ]]; then
    echo "خطا: فایل $BACKUP_SCRIPT_SRC در مخزن پیدا نشد." >&2
    echo "فورک شما باید نسخهٔ به‌روز سرور را داشته باشد (شامل پوشه‌های tools/ و setup/)." >&2
    exit 1
fi
if [[ ! -f "$SUDOERS_SRC" ]]; then
    echo "خطا: فایل $SUDOERS_SRC در مخزن پیدا نشد." >&2
    exit 1
fi

# کاربرِ اجرای سرویس traccar (خالی = یعنی root؛ در آن صورت sudo لازم نیست)
SERVICE_USER="$(systemctl show traccar -p User --value || true)"
SERVICE_USER="${SERVICE_USER:-root}"
echo "    کاربر سرویس: $SERVICE_USER"

echo "==> 4) بیلد رابط وب"
cd "$WEB"
npm ci || npm install
npm run build

echo "==> 5) بیلد سرور"
cd "$SRC"
./gradlew -q assemble

echo "==> 6) نصب اسکریپت بکاپ دستی و مجوز sudo (جدید)"
# خودِ اسکریپت بکاپ — همیشه نصب/به‌روزرسانی می‌شود؛ مالک root و قابل‌اجرا
sudo install -o root -g root -m 0755 "$BACKUP_SCRIPT_SRC" "$BACKUP_SCRIPT_DST"

if [[ "$SERVICE_USER" != "root" ]]; then
    # sudoers را ابتدا در یک فایل موقت آماده می‌کنیم، با visudo اعتبارسنجی
    # می‌کنیم و «فقط اگر سالم بود» نصبش می‌کنیم.
    TMP_SUDOERS="$(mktemp)"
    cp "$SUDOERS_SRC" "$TMP_SUDOERS"
    # اگر کاربر سرویس چیز دیگری غیر از «traccar» است، نامش را جایگزین کن
    if [[ "$SERVICE_USER" != "traccar" ]]; then
        sed -i "s/^traccar /${SERVICE_USER} /" "$TMP_SUDOERS"
    fi
    if ! sudo visudo -c -f "$TMP_SUDOERS"; then
        echo "خطا: فایل sudoers اعتبارسنجی نشد؛ هیچ تغییری در sudoers سیستم اعمال نشد." >&2
        rm -f "$TMP_SUDOERS"
        exit 1
    fi
    sudo install -o root -g root -m 0440 "$TMP_SUDOERS" "$SUDOERS_DST"
    rm -f "$TMP_SUDOERS"
    sudo visudo -c -f "$SUDOERS_DST"
    # برای اعمال مجوز sudo لازم نیست سرویس ری‌استارت شود
else
    echo "    سرویس با کاربر root اجرا می‌شود؛ نصب sudoers لازم نیست."
fi

echo "==> 7) توقف سرویس و جایگزینی فایل‌ها"
cd "$SRC"
sudo systemctl stop traccar
SERVICE_STOPPED=1
sudo cp target/tracker-server.jar "$DEPLOY/traccar.jar"
sudo rm -rf "$DEPLOY/lib" "$DEPLOY/web" "$DEPLOY/schema"
sudo cp -r target/lib "$DEPLOY/lib"
sudo cp -r "$WEB/build" "$DEPLOY/web"
sudo cp -r schema "$DEPLOY/schema"
sudo chown -R traccar:traccar "$DEPLOY"

echo "==> 8) اجرای مجدد سرویس"
sudo systemctl start traccar
SERVICE_STOPPED=0
sleep 5
systemctl --no-pager status traccar | head -n 5

echo "==> 9) بررسی نهایی مجوز بکاپ دستی (جدید)"
if [[ "$SERVICE_USER" != "root" ]]; then
    if sudo -l -U "$SERVICE_USER" 2>/dev/null | grep -qF "$BACKUP_SCRIPT_DST"; then
        echo "OK: کاربر «$SERVICE_USER» مجاز به اجرای بکاپ دستی بدون رمز است."
    else
        echo "هشدار: مجوز sudo برای بکاپ دستی تأیید نشد. خروجی این دستور را بررسی کنید:" >&2
        echo "    sudo -l -U $SERVICE_USER" >&2
        exit 1
    fi
else
    echo "OK: سرویس با root اجرا می‌شود؛ بکاپ دستی بدون sudo کار می‌کند."
fi

echo ""
echo "به‌روزرسانی کامل شد."
echo "تست بکاپ دستی: رابط وب ← تنظیمات ← بکاپ‌ها ← «شروع بکاپ دستی»"
