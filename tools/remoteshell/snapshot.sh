#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Take a snapshot of a live CarPlay session, for keeping.
#
#     sh tools/remoteshell/snapshot.sh [label]
#
# Everything lands under /mnt/fnos/Shared/idroid/snapshots/<UTC stamp>-<label>/, one file per
# source, so a session that worked can be diffed against one that did not afterwards. This is
# the only record that survives a reboot: radio.log and ikernel.log are rewritten by the next
# run of the panel.
#
# What it takes, and why each one:
#   radio.log            every iAP2 frame in and out, the join, the endpoint, the injection
#   ikernel.log          the guest's own view: routing, Wi-Fi report, mdns
#   carplay-start.hex    the car's start session, byte for byte (only when the panel wrote it)
#   accessory-route      the endpoint the panel published, and the interface index
#   accessory-v4 / -if   the address it published and the link it sits on
#   network-v4           what the panel last reported to the guest as its address
#   carkitd.plist        the guest's own record: auth complete, pairing created, vehicle info
#   wifi.plist           whether the network was marked as a CarPlay network
#   sockets.txt          who was connected to the car's AirPlay port while it ran
#   versions.txt         the panel build and the toolchain that produced it
set -e
here=$(cd "$(dirname "$0")" && pwd)
label=${1:-session}
stamp=$(date -u +%Y%m%dT%H%M%SZ)
out="/mnt/fnos/Shared/idroid/snapshots/$stamp-$label"
mkdir -p "$out"

P=dev.idroid.panel.fork

# run-as drops the stdout of the app before it reaches this shell, so each read is redirected
# inside the sh it runs, into a file this script created 0666 first.
pull() {
  # pull <remote path inside files/> <local name>
  # One round trip, and every path in it is the phone's: this shell runs on the other machine.
  # base64 because two of these are binary plists, and a plist put through a text channel
  # comes back exactly as long and no longer parseable.
  python3 "$here/rsh.py" ": > /data/local/tmp/pull.b64; chmod 666 /data/local/tmp/pull.b64; \
run-as $P /system/bin/sh -c \"base64 files/$1 > /data/local/tmp/pull.b64\"; \
cat /data/local/tmp/pull.b64; rm -f /data/local/tmp/pull.b64" 2>/dev/null | base64 -d > "$out/$2" 2>/dev/null || true
}

pull radio.log radio.log
pull ikernel.log ikernel.log
pull carplay-start.hex carplay-start.hex
pull accessory-route accessory-route
pull accessory-v4 accessory-v4
pull accessory-if accessory-if
pull network-v4 network-v4
pull root/private/var/mobile/Library/Preferences/com.apple.internal.carkitd.plist carkitd.plist
pull root/private/var/preferences/SystemConfiguration/com.apple.wifi.plist wifi.plist

python3 "$here/rsh.py" "dumpsys package $P | grep -E 'versionCode|versionName'" > "$out/versions.txt" 2>/dev/null || true
python3 "$here/rsh.py" "ss -tn 2>/dev/null | grep -E ':7000|192\.168|10\.' " > "$out/sockets.txt" 2>/dev/null || true
python3 "$here/rsh.py" "ip -4 addr show wlan0" >> "$out/versions.txt" 2>/dev/null || true
python3 "$here/rsh.py" "dumpsys wifi | grep -m2 -i 'current SSID'" >> "$out/versions.txt" 2>/dev/null || true

# The frames are the point of the snapshot: say out loud how many of each it caught, so a
# snapshot that missed the session is obvious without opening six files.
echo "snapshot: $out"
for f in radio.log ikernel.log carkitd.plist; do
  [ -f "$out/$f" ] && printf '  %-16s %s bytes\n' "$f" "$(wc -c < "$out/$f")"
done
[ -f "$out/radio.log" ] && printf '  4301 frames: %s, joins: %s, injected: %s\n' \
  "$(grep -ac '4301' "$out/radio.log" 2>/dev/null || echo 0)" \
  "$(grep -ac 'carplay wifi:' "$out/radio.log" 2>/dev/null || echo 0)" \
  "$(grep -ac 'injected' "$out/radio.log" 2>/dev/null || echo 0)"
