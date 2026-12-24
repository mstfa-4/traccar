#!/usr/bin/env bash
# =====================================================================
#  نصب Ollama بدون نیاز به ollama.com (ویژه سرورهای داخل ایران)
#  Ollama v0.40.25 — Linux amd64 — شامل کتابخانه‌های CUDA برای NVIDIA
#
#  اجرا:   sudo bash ollama-install-iran.sh
#
#  منبع دانلود: GitHub Releases
#  (اگر GitHub در دسترس نبود، به‌صورت خودکار از آینه‌ی SourceForge
#   گرفته می‌شود — همان فایل، همان SHA256)
# =====================================================================
set -euo pipefail

VER="v0.40.25"
FILE="ollama-linux-amd64.tar.zst"
SHA256="48dae470e2cf4a5d42d36dcf8a9364facef4bd277bf2a7a5e7518a9991d4ef99"
GH_URL="https://github.com/ollama/ollama/releases/download/${VER}/${FILE}"
SF_URL="https://sourceforge.net/projects/ollama.mirror/files/${VER}/${FILE}/download"

if [ "$(id -u)" -ne 0 ]; then
  echo "خطا: این اسکریپت را با sudo اجرا کنید:  sudo bash $0" >&2
  exit 1
fi

cd /tmp

# ---------------- ۱) ابزار استخراج ----------------
if ! command -v zstd >/dev/null 2>&1; then
  echo "[1/6] نصب zstd ..."
  apt-get update -qq && apt-get install -y zstd
else
  echo "[1/6] zstd از قبل نصب است."
fi

# ---------------- ۲) دانلود ----------------
if [ -f "$FILE" ] && echo "${SHA256}  ${FILE}" | sha256sum -c --status; then
  echo "[2/6] فایل ${FILE} از قبل کامل و سالم است."
else
  echo "[2/6] دانلود ${FILE} (حدود ۱.۷ گیگابایت) از GitHub ..."
  if ! curl -fSL --retry 3 --retry-delay 2 -C - -o "$FILE" "$GH_URL"; then
    echo "      دانلود از GitHub ناموفق بود؛ آینه‌ی SourceForge امتحان می‌شود ..."
    rm -f "$FILE"
    curl -fSL --retry 3 --retry-delay 2 -C - -o "$FILE" "$SF_URL"
  fi
fi

# ---------------- ۳) بررسی صحت ----------------
echo "[3/6] بررسی SHA256 ..."
echo "${SHA256}  ${FILE}" | sha256sum -c -

# ---------------- ۴) نصب فایل‌ها ----------------
echo "[4/6] نصب در /usr/local (مطابق نصب‌کننده رسمی) ..."
rm -rf /usr/local/lib/ollama
install -o0 -g0 -m755 -d /usr/local/bin
install -o0 -g0 -m755 -d /usr/local/lib/ollama
tar --zstd -xf "$FILE" -C /usr/local

# ---------------- ۵) کاربر و گروه‌ها ----------------
echo "[5/6] ساخت کاربر و گروه‌ها ..."
id ollama >/dev/null 2>&1 || useradd -r -s /bin/false -U -m -d /usr/share/ollama ollama
if getent group render >/dev/null 2>&1; then usermod -a -G render ollama; fi
if getent group video  >/dev/null 2>&1; then usermod -a -G video  ollama; fi
usermod -a -G ollama "${SUDO_USER:-root}"

# ---------------- ۶) سرویس systemd ----------------
echo "[6/6] ساخت و فعال‌سازی سرویس ..."
cat > /etc/systemd/system/ollama.service <<'EOF'
[Unit]
Description=Ollama Service
After=network-online.target

[Service]
ExecStart=/usr/local/bin/ollama serve
User=ollama
Group=ollama
Restart=always
RestartSec=3
Environment="PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

[Install]
WantedBy=default.target
EOF
systemctl daemon-reload
systemctl enable ollama
systemctl restart ollama

# ---------------- بررسی نهایی ----------------
sleep 2
echo
echo "================ نتیجه ================"
/usr/local/bin/ollama --version || true
echo
if curl -sf http://127.0.0.1:11434/ >/dev/null; then
  echo "سرویس Ollama فعال است:  http://127.0.0.1:11434"
else
  echo "هشدار: سرویس بالا نیامد؛ لاگ خطا:  journalctl -u ollama -e --no-pager"
fi
echo
if command -v nvidia-smi >/dev/null 2>&1; then
  echo "کارت گرافیک شناسایی شد:"
  nvidia-smi --query-gpu=name,driver_version,memory.total --format=csv,noheader || true
else
  echo "هشدار: درایور NVIDIA یافت نشد (nvidia-smi نیست) — مدل روی CPU اجرا می‌شود."
  echo "برای GPU ابتدا درایور را نصب کنید:  sudo ubuntu-drivers install nvidia-driver-570"
fi
echo
echo "گام بعدی: دانلود مدل با اسکریپت qwen-modelscope-import.sh"
