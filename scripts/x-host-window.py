#!/usr/bin/env python3
"""Keep an unmapped window open on $DISPLAY and print its id, for `Xephyr -parent` (#126).

Xephyr draws into the window, but it is never mapped, so the window manager never manages, shows or focuses it:
nothing appears on the owner's desktop. Plain ctypes on libX11, so it needs nothing but python3.
Usage: x-host-window.py WIDTH HEIGHT  (runs until SIGTERM)
"""
import ctypes
import os
import signal
import sys

x = ctypes.cdll.LoadLibrary("libX11.so.6")
x.XOpenDisplay.restype = ctypes.c_void_p
x.XOpenDisplay.argtypes = [ctypes.c_char_p]
x.XDefaultRootWindow.restype = ctypes.c_ulong
x.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
x.XCreateSimpleWindow.restype = ctypes.c_ulong
x.XCreateSimpleWindow.argtypes = [ctypes.c_void_p, ctypes.c_ulong] + [ctypes.c_int] * 2 + [ctypes.c_uint] * 3 + [ctypes.c_ulong] * 2
x.XStoreName.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_char_p]
x.XFlush.argtypes = [ctypes.c_void_p]

d = x.XOpenDisplay(None)
if not d:
    sys.exit("cannot open the display")
w = x.XCreateSimpleWindow(d, x.XDefaultRootWindow(d), 0, 0, int(sys.argv[1]), int(sys.argv[2]), 0, 0, 0)
x.XStoreName(d, w, b"takx-session private display (never mapped)")
x.XFlush(d)
print("0x%x" % w, flush=True)
signal.signal(signal.SIGTERM, lambda *_: os._exit(0))
while True:
    signal.pause()
