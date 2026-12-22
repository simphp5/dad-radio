#!/bin/bash
# One-time setup on Raspberry Pi OS Lite 64-bit (Bookworm or newer), Raspberry Pi 5 (Pi 4 also works).
# Run: sudo bash setup.sh
set -e
cd "$(dirname "$0")"

apt-get update
apt-get install -y mpv bluez bluez-alsa-utils libasound2-plugin-bluez alsa-utils \
  ir-keytable python3-evdev python3-gpiozero python3-lgpio python3-venv \
  espeak-ng curl unzip network-manager flac
timedatectl set-timezone Asia/Kolkata

# yt-dlp (latest, not the old Debian one) + Deno, which yt-dlp needs for YouTube
curl -L -o /usr/local/bin/yt-dlp https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux_aarch64
chmod 755 /usr/local/bin/yt-dlp
curl -fsSL https://deno.land/install.sh | DENO_INSTALL=/usr/local sh -s -- -y
# keep yt-dlp updated every night (YouTube changes often)
echo "30 3 * * * root /usr/local/bin/yt-dlp -U >/dev/null 2>&1" > /etc/cron.d/yt-dlp-update

# Python packages the box needs that are not in apt
python3 -m venv --system-site-packages /opt/fmbox/venv
/opt/fmbox/venv/bin/pip install --upgrade paho-mqtt gTTS SpeechRecognition bleak

# Optional IR receiver on GPIO17
CFG=/boot/firmware/config.txt; [ -f "$CFG" ] || CFG=/boot/config.txt
grep -q "gpio-ir" "$CFG" || echo "dtoverlay=gpio-ir,gpio_pin=17" >> "$CFG"
cat > /etc/udev/rules.d/99-ir-protocols.rules <<'R'
ACTION=="add", SUBSYSTEM=="rc", RUN+="/usr/bin/ir-keytable -s %k -p nec,rc-5,rc-6,sony"
R

# Bluetooth audio service (A2DP source)
systemctl enable --now bluetooth
systemctl enable --now bluealsa || true

# App user, files, config
id fmbox >/dev/null 2>&1 || useradd -r -m -G audio,bluetooth,input,gpio fmbox
install -d -o fmbox /opt/fmbox /var/lib/fmbox /etc/fmbox
install -m 644 fmbox.py netman.py speech.py tamil.py media.py remote_ble.py /opt/fmbox/
[ -f /etc/fmbox/config.json ] || install -m 640 -o fmbox config.example.json /etc/fmbox/config.json
echo "fmbox ALL=(root) NOPASSWD: /sbin/shutdown, /usr/sbin/shutdown" > /etc/sudoers.d/fmbox
cat > /etc/polkit-1/rules.d/50-fmbox-network.rules <<'R'
polkit.addRule(function(action, subject) {
    if (action.id.indexOf("org.freedesktop.NetworkManager.") == 0 && subject.user == "fmbox") {
        return polkit.Result.YES;
    }
});
R

install -m 644 fmbox.service /etc/systemd/system/fmbox.service
systemctl daemon-reload
systemctl enable fmbox

echo
echo "Done. Next:"
echo " 1. Edit /etc/fmbox/config.json (device_id, mqtt login, Google key, mic)."
echo " 2. Find the USB mic name with: arecord -l   (put e.g. plughw:CARD=Device,DEV=0 in speech.mic_device)"
echo " 3. Test the Tamil voice: sudo -u fmbox /opt/fmbox/venv/bin/python /opt/fmbox/fmbox.py --say 'வணக்கம்'"
echo " 4. Reboot. Pair the speaker from the phone app (Speaker > Scan)."
