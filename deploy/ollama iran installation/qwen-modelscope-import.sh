#!/usr/bin/env bash
# =====================================================================
#  دانلود مدل qwen2.5:7b از ModelScope (بدون نیاز به VPN) و ساخت آن در Ollama
#
#  اجرا (بدون sudo):   bash qwen-modelscope-import.sh
#
#  پیش‌نیازها:
#    ۱) سرویس ollama فعال باشد (اول ollama-install-iran.sh اجرا شود)
#    ۲) فایل qwen2.5-7b.Modelfile کنار همین اسکریپت باشد
#
#  نکته: اگر دانلود وسط راه قطع شد، اسکریپت را دوباره اجرا کنید —
#        از همان نقطه ادامه می‌دهد (resume).
# =====================================================================
set -euo pipefail

DIR="/opt/qwen-gguf"
BASE="https://modelscope.cn/models/qwen/Qwen2.5-7B-Instruct-GGUF/resolve/master"

# نام فایل / حجم دقیق (بایت) / SHA256 — از ModelScope API
SHARD1="qwen2.5-7b-instruct-q4_k_m-00001-of-00002.gguf"
SZ1=3993201344
H1="dfce12e3862a5283ccfb88221b48480e58745165de856439950d0f22590580db"
SHARD2="qwen2.5-7b-instruct-q4_k_m-00002-of-00002.gguf"
SZ2=689872288
H2="539cf93f78e887edea1c04e2d7d8cdaca9d01dae9c9025bcb8accbe29df3d72a"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODELFILE="${SCRIPT_DIR}/qwen2.5-7b.Modelfile"

# --- پیش‌نیازها ---
systemctl is-active --quiet ollama || {
  echo "خطا: سرویس ollama فعال نیست. اول ollama-install-iran.sh را اجرا کنید." >&2
  exit 1
}
[ -f "$MODELFILE" ] || {
  echo "خطا: فایل qwen2.5-7b.Modelfile کنار این اسکریپت نیست." >&2
  exit 1
}

# --- پوشه دانلود (مالکیت کاربر جاری تا curl بتواند بنویسد) ---
sudo mkdir -p "$DIR"
sudo chown "$USER" "$DIR"
chmod 755 "$DIR"

fetch() { # $1=نام فایل  $2=حجم صحیح  $3=sha256
  local f="$1" size="$2" sha="$3" cur=0
  if [ -f "$DIR/$f" ]; then
    cur=$(stat -c%s "$DIR/$f")
  fi
  if [ "$cur" = "$size" ]; then
    echo "  $f از قبل کامل است (رد شد)."
    return 0
  fi
  echo "  دانلود $f ..."
  curl -fSL --retry 5 --retry-delay 3 -C - -o "$DIR/$f" "$BASE/$f"
  if [ "$(stat -c%s "$DIR/$f")" != "$size" ]; then
    echo "خطا: حجم $f کامل نیست. اسکریپت را دوباره اجرا کنید تا ادامه دهد." >&2
    exit 1
  fi
  echo "$sha  $DIR/$f" | sha256sum -c - >/dev/null
  echo "  $f سالم دانلود شد."
}

echo "[1/3] دانلود بخش‌های مدل qwen2.5:7b از ModelScope (مجموعاً حدود ۴.۷GB) ..."
fetch "$SHARD1" "$SZ1" "$H1"
fetch "$SHARD2" "$SZ2" "$H2"

echo "[2/3] آماده‌سازی فایل‌ها ..."
chmod 644 "$DIR"/*.gguf
cp -f "$MODELFILE" "$DIR/Modelfile"
chmod 644 "$DIR/Modelfile"

echo "[3/3] ساخت مدل qwen2.5:7b در Ollama (چند دقیقه طول می‌کشد) ..."
ollama create qwen2.5:7b -f "$DIR/Modelfile"

echo
echo "================ نتیجه ================"
ollama list
echo
echo "تست سریع مدل (پاسخ باید OK باشد):"
curl -s http://127.0.0.1:11434/api/chat \
  -d '{"model":"qwen2.5:7b","messages":[{"role":"user","content":"Say OK"}],"stream":false}' \
  | python3 -c "import json,sys; print(json.load(sys.stdin)['message']['content'])"
echo
echo "پایان. در پنل Traccar:  آدرس سرویس = http://127.0.0.1:11434   |   نام مدل = qwen2.5:7b"
