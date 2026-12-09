#!/usr/bin/env bash
# Started by robot-bluetooth-interface.service at boot.
# Sets up the same environment as a terminal, then runs: ros2 run app_interface bluetooth_interface
# The node waits for the phone app to connect and launches the rest of the robot itself.
#
set -eo pipefail

ROS_SETUP="${ROS_SETUP:-/opt/ros/jazzy/setup.bash}"
VENV="${VENV:-$HOME/venvs/kinova-gemini}"
WORKSPACE="${WORKSPACE:-$HOME/kinova-gemini-2}"

# ROS setup scripts read unset variables, so no `set -u` here
source "$ROS_SETUP"
if [[ -f "$VENV/bin/activate" ]]; then
    source "$VENV/bin/activate"
fi
source "$WORKSPACE/install/setup.bash"

# Wait (up to 30 s) for the Bluetooth radio to be powered
for _ in $(seq 30); do
    if busctl get-property org.bluez /org/bluez/hci0 org.bluez.Adapter1 Powered 2>/dev/null \
            | grep -q true; then
        break
    fi
    sleep 1
done

exec ros2 run app_interface bluetooth_interface
