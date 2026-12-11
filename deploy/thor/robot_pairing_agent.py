#!/usr/bin/env python3
"""Headless Bluetooth pairing for the robot kit (no screen, no keyboard).

1. Names the Bluetooth adapter "RobotKit". The app's "Pair to kit" button looks for that name.
2. Registers itself with BlueZ as the agent.
3. Opens a pairing window for --window-s seconds (default 180 = 3 minutes) after it starts
4. Marks every phone that pairs as "trusted", so it can reconnect later without asking again.

"""

import argparse
import logging
import signal
import sys
import time

import dbus                 
import dbus.mainloop.glib
import dbus.service          
from gi.repository import GLib   


KIT_NAME = 'RobotKit'             
ADAPTER_PATH = '/org/bluez/hci0'                    # the Thor's BT adapter
BLUEZ = 'org.bluez'                                 
AGENT_IFACE = 'org.bluez.Agent1'                    # the methods BlueZ calls on an agent 
AGENT_MANAGER_IFACE = 'org.bluez.AgentManager1'     # where agents register
ADAPTER_IFACE = 'org.bluez.Adapter1'
DEVICE_IFACE = 'org.bluez.Device1'
PROPS_IFACE = 'org.freedesktop.DBus.Properties'
AGENT_PATH = '/robotkit/agent'                      # where BlueZ will call the agent
CAPABILITY = 'NoInputNoOutput'                      # NoInputNoOutput for no screen and no keyboard

log = logging.getLogger('robot-pairing-agent')


# Raising this from an agent method tells BlueZ to refuses the pairing
class Rejected(dbus.DBusException):
    _dbus_error_name = 'org.bluez.Error.Rejected'


def props_of(bus, path):
    """The Properties interface of a BlueZ object, for Get/Set."""
    return dbus.Interface(bus.get_object(BLUEZ, path), PROPS_IFACE)


def set_adapter(bus, name, value):
    """Set one property of the adapter, e.g. set_adapter(bus, 'Discoverable', dbus.Boolean(True))."""
    props_of(bus, ADAPTER_PATH).Set(ADAPTER_IFACE, name, value)


def describe(bus, device):
    """'Pixel 8 [AA:BB:CC:DD:EE:FF]' for log messages."""
    try:
        p = props_of(bus, device)
        return f"{p.Get(DEVICE_IFACE, 'Alias')} [{p.Get(DEVICE_IFACE, 'Address')}]"
    except dbus.DBusException:
        return str(device)


def trust(bus, device):
    """Mark a phone as trusted so it can reconnect later without the agent being asked."""
    try:
        props_of(bus, device).Set(DEVICE_IFACE, 'Trusted', dbus.Boolean(True))
    except dbus.DBusException as e:
        log.warning(f'could not trust {device}: {e}')


class PairingWindow:
    """Open for `window_s` seconds after start (or after SIGUSR1), then closed.

    While open the adapter is Discoverable (phones can find it in a scan) and Pairable
    (BlueZ accepts pairing requests). The agent below also checks is_open() before saying yes.
    """

    def __init__(self, bus, window_s):
        self.bus = bus
        self.window_s = window_s
        self.closes_at = 0.0     # time.monotonic() when the window closes
        self.timer = None       

    def is_open(self):
        return time.monotonic() < self.closes_at

    def open(self):
        """Open (or reopen) the window for window_s seconds."""
        self.closes_at = time.monotonic() + self.window_s
        set_adapter(self.bus, 'Pairabl # GLib timer that will close ite', dbus.Boolean(True))
        set_adapter(self.bus, 'Discoverable', dbus.Boolean(True))
        log.info(f'pairing window OPEN for {self.window_s:.0f}s')

        # Schedule the close
        if self.timer is not None:
            GLib.source_remove(self.timer)
        self.timer = GLib.timeout_add(int(self.window_s * 1000), self._on_timer)

    def close(self):
        self.closes_at = 0.0
        set_adapter(self.bus, 'Discoverable', dbus.Boolean(False))
        set_adapter(self.bus, 'Pairable', dbus.Boolean(False))
        log.info('pairing window closed')

    def _on_timer(self):
        self.timer = None
        try:
            self.close()
        except dbus.DBusException as e:
            log.warning(f'could not close the pairing window: {e}')
        return False   # False = run this timer only once


# The agent, BlueZ calls these methods to pair

class Agent(dbus.service.Object):

    def __init__(self, bus, window):
        super().__init__(bus, AGENT_PATH)
        self.bus = bus
        self.window = window

    def _approve_if_open(self, device, what):
        """es while the window is open, no otherwise."""
        if self.window.is_open():
            log.info(f'{what}: accepted {describe(self.bus, device)}')
            trust(self.bus, device)
            return
        log.info(f'{what}: rejected {describe(self.bus, device)} (pairing window closed)')
        raise Rejected('pairing window closed')

    # Pairing requests

    @dbus.service.method(AGENT_IFACE, in_signature='o', out_signature='')
    def RequestAuthorization(self, device):
        self._approve_if_open(device, 'pairing')

    @dbus.service.method(AGENT_IFACE, in_signature='ou', out_signature='')
    def RequestConfirmation(self, device, passkey):
        self._approve_if_open(device, 'pairing')

    @dbus.service.method(AGENT_IFACE, in_signature='o', out_signature='s')
    def RequestPinCode(self, device):
        self._approve_if_open(device, 'PIN pairing')
        return '0000'

    @dbus.service.method(AGENT_IFACE, in_signature='o', out_signature='u')
    def RequestPasskey(self, device):
        self._approve_if_open(device, 'passkey pairing')
        return dbus.UInt32(0)

    # Connections 

    @dbus.service.method(AGENT_IFACE, in_signature='os', out_signature='')
    def AuthorizeService(self, device, uuid):
        try:
            p = props_of(self.bus, device)
            if p.Get(DEVICE_IFACE, 'Paired') and p.Get(DEVICE_IFACE, 'Trusted'):
                return
        except dbus.DBusException:
            pass
        self._approve_if_open(device, f'service {uuid}')

    # Methods required by BlueZ but aren't used in this application

    @dbus.service.method(AGENT_IFACE, in_signature='ouq', out_signature='')
    def DisplayPasskey(self, device, passkey, entered):
        pass

    @dbus.service.method(AGENT_IFACE, in_signature='os', out_signature='')
    def DisplayPinCode(self, device, pincode):
        pass

    @dbus.service.method(AGENT_IFACE, in_signature='', out_signature='')
    def Cancel(self):
        log.info('pairing cancelled')

    @dbus.service.method(AGENT_IFACE, in_signature='', out_signature='')
    def Release(self):
        log.info('agent released by BlueZ')


def wait_for_adapter(bus, timeout_s=60):
    """At boot bluetooth can take a few seconds to appear, wait."""
    for _ in range(timeout_s):
        try:
            props_of(bus, ADAPTER_PATH).Get(ADAPTER_IFACE, 'Address')
            return True
        except dbus.DBusException:
            time.sleep(1)
    return False


def main():
    ap = argparse.ArgumentParser(description='Headless Bluetooth pairing for the robot kit.')
    ap.add_argument('--window-s', type=float, default=180.0,
                    help='how long pairing stays open after start in seconds')
    args = ap.parse_args()

    logging.basicConfig(level=logging.INFO, format='%(name)s: %(message)s', stream=sys.stdout)

    # dbus to talk to Linux OS 
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    bus = dbus.SystemBus()   

    if not wait_for_adapter(bus):
        log.error(f'no Bluetooth adapter at {ADAPTER_PATH}')
        return 1   

    # Set up the adapter
    set_adapter(bus, 'Powered', dbus.Boolean(True))       # radio on
    set_adapter(bus, 'Alias', dbus.String(KIT_NAME))      # the name phones see
    set_adapter(bus, 'DiscoverableTimeout', dbus.UInt32(0))
    set_adapter(bus, 'PairableTimeout', dbus.UInt32(0))
    log.info(f'adapter {ADAPTER_PATH} named "{KIT_NAME}"')

    # Register the agent 
    window = PairingWindow(bus, args.window_s)
    Agent(bus, window)  
    manager = dbus.Interface(bus.get_object(BLUEZ, '/org/bluez'), AGENT_MANAGER_IFACE)
    manager.RegisterAgent(AGENT_PATH, CAPABILITY)
    manager.RequestDefaultAgent(AGENT_PATH)   
    log.info(f'agent registered ({CAPABILITY})')

    # BlueZ sends a PropertiesChanged signal when a device's properties change. When 'Paired'
    # becomes true, trust the phone
    def on_device_changed(interface, changed, invalidated, path=None):
        if interface == DEVICE_IFACE and changed.get('Paired'):
            trust(bus, path)
            log.info(f'paired: {describe(bus, path)}')

    bus.add_signal_receiver(on_device_changed,
                            dbus_interface=PROPS_IFACE, signal_name='PropertiesChanged',
                            arg0=DEVICE_IFACE,       
                            path_keyword='path')     

    # Signals from outside 
    loop = GLib.MainLoop()

    # SIGUSR1: reopen the pairing window
    def on_usr1():
        window.open()
        return True  

    # SIGTERM: stop the loop and clean up below
    def on_stop():
        loop.quit()
        return False

    GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGUSR1, on_usr1)
    GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGTERM, on_stop)
    GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGINT, on_stop)

    # Run 
    window.open()   
    try:
        loop.run()  # wait here for BlueZ calls, timers and signals until stopped
    finally:
        try:
            window.close()
            manager.UnregisterAgent(AGENT_PATH)
        except dbus.DBusException:
            pass
        log.info('stopped')
    return 0


if __name__ == '__main__':
    sys.exit(main())
