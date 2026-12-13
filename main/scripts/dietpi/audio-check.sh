#!/bin/bash
set -euo pipefail
if [[ $(id -un) != dietpi ]]; then
    echo "Run as dietpi so ALSA uses /home/dietpi/.asoundrc" >&2
    exit 1
fi
grep -E '^dtparam=audio=on|^dtoverlay=audremap' /boot/firmware/config.txt
aplay -l
if ! grep -q 'Headphones' /proc/asound/cards; then
    echo "Missing BCM2835 analog output. Check config.txt and reboot." >&2
    exit 1
fi
amixer -c Headphones sset Headphone 35% unmute ||
    amixer -c Headphones sset PCM 35% unmute
espeak-ng --stdout "Echo Vision audio test" | aplay -D default
