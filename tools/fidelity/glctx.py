"""Konteks GL headless untuk harness.

Di VM ini: Xvfb + Mesa llvmpipe lewat GLX (ctypes), karena tidak ada
libEGL sistem dan Chrome bawaan menolak start tanpa policy khusus.
Di mesin lain yang punya EGL, moderngl backend egl juga bisa; yang
penting konteks GL current sebelum Engine dibuat.
"""
import ctypes


def make_current(width=64, height=64):
    x11 = ctypes.CDLL("libX11.so.6")
    glx = ctypes.CDLL("libGL.so.1")
    x11.XOpenDisplay.restype = ctypes.c_void_p
    dpy = x11.XOpenDisplay(None)
    if not dpy:
        raise RuntimeError("XOpenDisplay gagal; jalankan di bawah xvfb-run -a")
    screen = x11.XDefaultScreen(ctypes.c_void_p(dpy))

    class XVisualInfo(ctypes.Structure):
        _fields_ = [("visual", ctypes.c_void_p), ("visualid", ctypes.c_ulong),
                    ("screen", ctypes.c_int), ("depth", ctypes.c_int),
                    ("cls", ctypes.c_int), ("red_mask", ctypes.c_ulong),
                    ("green_mask", ctypes.c_ulong),
                    ("blue_mask", ctypes.c_ulong),
                    ("colormap_size", ctypes.c_int),
                    ("bits_per_rgb", ctypes.c_int)]

    # GLX_RGBA=4, DOUBLEBUFFER=5, RED/GREEN/BLUE/ALPHA_SIZE=8/9/10/11
    attribs = (ctypes.c_int * 12)(4, 8, 8, 9, 8, 10, 8, 11, 8, 5, 0, 0)
    glx.glXChooseVisual.restype = ctypes.POINTER(XVisualInfo)
    vi = glx.glXChooseVisual(ctypes.c_void_p(dpy), screen, attribs)
    if not vi:
        raise RuntimeError("glXChooseVisual gagal")
    glx.glXCreateContext.restype = ctypes.c_void_p
    ctx = glx.glXCreateContext(ctypes.c_void_p(dpy), vi, None, True)
    root = x11.XRootWindow(ctypes.c_void_p(dpy), screen)
    x11.XCreateSimpleWindow.restype = ctypes.c_ulong
    win = x11.XCreateSimpleWindow(ctypes.c_void_p(dpy), ctypes.c_ulong(root),
                                  0, 0, width, height, 0, 0, 0)
    if not glx.glXMakeCurrent(ctypes.c_void_p(dpy), ctypes.c_ulong(win),
                              ctypes.c_void_p(ctx)):
        raise RuntimeError("glXMakeCurrent gagal")
    return dpy, ctx, win
