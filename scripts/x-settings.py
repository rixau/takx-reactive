#!/usr/bin/env python3
"""Be the XSETTINGS manager of $DISPLAY with GNOME's HiDPI settings, for HiDPI sessions on the private display (#155).

On GNOME/X11, gsd-xsettings publishes Xft/DPI, Gdk/WindowScalingFactor and Gtk/FontName on the display, and Java's
XToolkit reads them as the desktop properties gnome.Xft/DPI, ... that FlatLaf derives TAKX's UI scale from. A session's
private X server (Xvfb or Xephyr, docs/decisions/126-private-session-display.md) has no settings manager, so TAKX there
sees no Xft/DPI at all. This publishes the owner's GNOME values (or others) so a session's TAKX scales as on the desktop.
Plain ctypes on libX11, like x-host-window.py. Prints "ready" once it owns _XSETTINGS_S0; runs until SIGTERM.

Usage: x-settings.py [--dpi 192] [--window-scale 2] [--font 'Ubuntu Sans 11']
"""
import argparse
import ctypes
import os
import signal
import struct
import sys

p = argparse.ArgumentParser()
p.add_argument("--dpi", type=float, default=192.0, help="Xft/DPI in dots per inch (GNOME at 200%%: 192)")
p.add_argument("--window-scale", type=int, default=2, help="Gdk/WindowScalingFactor (GNOME at 200%%: 2)")
p.add_argument("--font", default="Ubuntu Sans 11", help="Gtk/FontName")
a = p.parse_args()


def setting_int(name, value):
    n = name.encode()
    return struct.pack("<BBH", 0, 0, len(n)) + n + b"\0" * (-len(n) % 4) + struct.pack("<Ii", 0, value)


def setting_str(name, value):
    n, v = name.encode(), value.encode()
    return (struct.pack("<BBH", 1, 0, len(n)) + n + b"\0" * (-len(n) % 4) + struct.pack("<II", 0, len(v)) + v
            + b"\0" * (-len(v) % 4))


settings = [
    setting_int("Xft/DPI", int(round(a.dpi * 1024))),
    setting_int("Gdk/WindowScalingFactor", a.window_scale),
    setting_int("Gdk/UnscaledDPI", int(round(a.dpi * 1024 / max(a.window_scale, 1)))),
    setting_int("Xft/Antialias", 1),
    setting_int("Xft/Hinting", 1),
    setting_str("Xft/HintStyle", "hintslight"),
    setting_str("Xft/RGBA", "rgb"),
    setting_str("Gtk/FontName", a.font),
]
data = struct.pack("<B3xII", 0, 1, len(settings)) + b"".join(settings)

x = ctypes.cdll.LoadLibrary("libX11.so.6")
x.XOpenDisplay.restype = ctypes.c_void_p
x.XOpenDisplay.argtypes = [ctypes.c_char_p]
x.XDefaultRootWindow.restype = ctypes.c_ulong
x.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
x.XCreateSimpleWindow.restype = ctypes.c_ulong
x.XCreateSimpleWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong] + [ctypes.c_int] * 2 + [ctypes.c_uint] * 3 + [ctypes.c_ulong] * 2
x.XInternAtom.restype = ctypes.c_ulong
x.XInternAtom.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
x.XChangeProperty.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                              ctypes.c_char_p, ctypes.c_int]
x.XSetSelectionOwner.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]
x.XGetSelectionOwner.restype = ctypes.c_ulong
x.XGetSelectionOwner.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
x.XSendEvent.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_long, ctypes.c_void_p]
x.XFlush.argtypes = [ctypes.c_void_p]


class ClientMessage(ctypes.Structure):
    _fields_ = [("type", ctypes.c_int), ("serial", ctypes.c_ulong), ("send_event", ctypes.c_int),
                ("display", ctypes.c_void_p), ("window", ctypes.c_ulong), ("message_type", ctypes.c_ulong),
                ("format", ctypes.c_int), ("l", ctypes.c_long * 5)]


class XEvent(ctypes.Union):
    _fields_ = [("xclient", ClientMessage), ("pad", ctypes.c_long * 24)]


d = x.XOpenDisplay(None)
if not d:
    sys.exit("cannot open the display")
root = x.XDefaultRootWindow(d)
w = x.XCreateSimpleWindow(d, root, 0, 0, 1, 1, 0, 0, 0)
prop = x.XInternAtom(d, b"_XSETTINGS_SETTINGS", 0)
sel = x.XInternAtom(d, b"_XSETTINGS_S0", 0)
x.XChangeProperty(d, w, prop, prop, 8, 0, data, len(data))  # PropModeReplace
x.XSetSelectionOwner(d, sel, w, 0)
if x.XGetSelectionOwner(d, sel) != w:
    sys.exit("another XSETTINGS manager owns _XSETTINGS_S0")
ev = XEvent()
ev.xclient.type = 33  # ClientMessage
ev.xclient.window = root
ev.xclient.message_type = x.XInternAtom(d, b"MANAGER", 0)
ev.xclient.format = 32
ev.xclient.l[0], ev.xclient.l[1], ev.xclient.l[2] = 0, sel, w
x.XSendEvent(d, root, 0, 1 << 17, ctypes.byref(ev))  # StructureNotifyMask
x.XFlush(d)
print("ready", flush=True)
signal.signal(signal.SIGTERM, lambda *_: os._exit(0))
while True:
    signal.pause()
