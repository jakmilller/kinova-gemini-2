#!/usr/bin/env bash
# Undo deploy/thor/install.sh: sudo deploy/thor/uninstall.sh
set -euo pipefail

if [[ $EUID -ne 0 ]]; then
    echo "run with sudo" >&2
    exit 1
fi

CONF=/etc/bluetooth/main.conf
BACKUP=/etc/bluetooth/main.conf.robot-kit.bak

systemctl disable --now robot-bluetooth-interface 2>/dev/null || true
rm -f /etc/systemd/system/robot-bluetooth-interface.service /etc/default/robot-kit
rm -f /etc/sudoers.d/robot-kit-wifi
rm -f /etc/polkit-1/rules.d/50-robot-kit-wifi.rules   # from older installs
systemctl disable --now robot-pairing-agent 2>/dev/null || true
rm -f /etc/systemd/system/robot-pairing-agent.service
rm -rf /usr/local/lib/robot-kit
systemctl daemon-reload

if [[ -f "$BACKUP" ]]; then
    mv "$BACKUP" "$CONF"
    echo "restored $CONF"
fi
systemctl restart bluetooth

sleep 2
busctl set-property org.bluez /org/bluez/hci0 org.bluez.Adapter1 Alias s "" 2>/dev/null || true

echo "Done. Phones paired to the kit stay paired"
