#!/usr/bin/env bash
# Set up headless Bluetooth pairing on the robot kit: sudo deploy/thor/install.sh
# Undo with: sudo deploy/thor/uninstall.sh
set -euo pipefail

if [[ $EUID -ne 0 ]]; then
    echo "run with sudo" >&2
    exit 1
fi

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONF=/etc/bluetooth/main.conf
BACKUP=/etc/bluetooth/main.conf.robot-kit.bak

python3 -c 'import dbus, gi' 2>/dev/null || apt-get install -y python3-dbus python3-gi

[[ -f "$BACKUP" ]] || cp -p "$CONF" "$BACKUP"
python3 - "$CONF" <<'EOF'
import re, sys
path = sys.argv[1]
# section -> {key: value}
wanted = {
    'General': {
        'JustWorksRepairing': 'confirm',
    },
    'Policy': {
        'AutoEnable': 'true',   # radio on at boot
    },
}
lines = open(path).read().splitlines()
for section, keys in wanted.items():
    start = next((i for i, l in enumerate(lines) if l.strip() == f'[{section}]'), None)
    if start is None:
        lines += ['', f'[{section}]']
        start = len(lines) - 1
    end = next((i for i in range(start + 1, len(lines)) if lines[i].startswith('[')), len(lines))
    for key, value in keys.items():
        pat = re.compile(rf'^\s*#?\s*{key}\s*=')
        hit = next((i for i in range(start + 1, end) if pat.match(lines[i])), None)
        if hit is not None:
            lines[hit] = f'{key} = {value}'
        else:
            lines.insert(start + 1, f'{key} = {value}')
            end += 1
open(path, 'w').write('\n'.join(lines) + '\n')
EOF
echo "updated $CONF (backup: $BACKUP)"

install -D -m 755 "$HERE/robot_pairing_agent.py" /usr/local/lib/robot-kit/robot_pairing_agent.py
install -m 644 "$HERE/robot-pairing-agent.service" /etc/systemd/system/robot-pairing-agent.service
systemctl daemon-reload
systemctl restart bluetooth
systemctl enable --now robot-pairing-agent

# Bluetooth interface node service
RUN_USER="${SUDO_USER:-}"
if [[ -z "$RUN_USER" || "$RUN_USER" == root ]]; then
    echo "run this with sudo from your normal account (the node runs as that user)" >&2
    exit 1
fi
RUN_HOME="$(getent passwd "$RUN_USER" | cut -d: -f6)"
WORKSPACE="$(cd "$HERE/../.." && pwd)"
if [[ ! -f "$WORKSPACE/install/setup.bash" ]]; then
    echo "warning: $WORKSPACE/install/setup.bash not found, run colcon build before rebooting" >&2
fi
cat > /etc/default/robot-kit <<EOF
# Paths used by run_bluetooth_interface.sh (written by deploy/thor/install.sh)
ROS_SETUP=/opt/ros/jazzy/setup.bash
VENV=$RUN_HOME/venvs/kinova-gemini
WORKSPACE=$WORKSPACE
EOF
# Let the node (running as $RUN_USER, with no login session) join the WiFi network the phone
# app sends. It runs one root-owned helper through sudo: NetworkManager lets only root switch
# away from a private (one-user) WiFi profile when nobody is logged in. The sudo rule allows
# exactly that script, without a password, and nothing else.
install -D -o root -g root -m 755 "$HERE/kit-wifi-join" /usr/local/lib/robot-kit/kit-wifi-join
SUDOERS=/etc/sudoers.d/robot-kit-wifi
SUDOERS_TMP="$(mktemp)"
cat > "$SUDOERS_TMP" <<EOF
# Written by deploy/thor/install.sh: the robot kit's Bluetooth node joins WiFi from the app
$RUN_USER ALL=(root) NOPASSWD: /usr/local/lib/robot-kit/kit-wifi-join
EOF
# A broken sudoers file can lock everyone out of sudo: check it before putting it in place
if visudo -cf "$SUDOERS_TMP" >/dev/null; then
    install -o root -g root -m 440 "$SUDOERS_TMP" "$SUDOERS"
    echo "installed $SUDOERS: $RUN_USER may run kit-wifi-join as root"
else
    echo "error: generated sudoers rule failed visudo check, not installed" >&2
fi
rm -f "$SUDOERS_TMP"
# Older installs used a NetworkManager polkit rule instead; the helper replaces it
rm -f /etc/polkit-1/rules.d/50-robot-kit-wifi.rules

install -m 755 "$HERE/run_bluetooth_interface.sh" /usr/local/lib/robot-kit/run_bluetooth_interface.sh
sed "s/@USER@/$RUN_USER/" "$HERE/robot-bluetooth-interface.service" \
    > /etc/systemd/system/robot-bluetooth-interface.service
chmod 644 /etc/systemd/system/robot-bluetooth-interface.service
systemctl daemon-reload
systemctl enable robot-bluetooth-interface
systemctl restart robot-bluetooth-interface

echo
echo "Done."
echo "Bluetooth node logs:  journalctl -u robot-bluetooth-interface -f"
echo "Reopen pairing for a few minutes:  sudo systemctl kill -s USR1 robot-pairing-agent"
echo "Stop the node (e.g. to run it by hand):  sudo systemctl stop robot-bluetooth-interface"
