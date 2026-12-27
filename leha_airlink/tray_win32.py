"""Lightweight pure-Win32 system tray icon and native balloon notification controller.

Eliminates PowerShell subprocess overhead for instant tray wake-up and notifications on Windows.
"""

import os
import threading
from pathlib import Path
from typing import Callable, Optional


class WindowsTrayController:
    """Hosts a native Win32 notification area icon with context menu and zero-overhead balloon toasts."""

    WM_USER = 0x0400
    WM_TRAY = WM_USER + 20
    WM_COMMAND = 0x0111
    WM_DESTROY = 0x0002
    WM_LBUTTONUP = 0x0202
    WM_LBUTTONDBLCLK = 0x0203
    WM_RBUTTONUP = 0x0205
    NIN_BALLOONUSERCLICK = 0x0405

    NIM_ADD = 0x00000000
    NIM_MODIFY = 0x00000001
    NIM_DELETE = 0x00000002
    NIF_MESSAGE = 0x00000001
    NIF_ICON = 0x00000002
    NIF_TIP = 0x00000004
    NIF_INFO = 0x00000010
    NIIF_INFO = 0x00000001

    IMAGE_ICON = 1
    LR_LOADFROMFILE = 0x00000010
    LR_DEFAULTSIZE = 0x00000040
    MF_STRING = 0x00000000
    MF_SEPARATOR = 0x00000800
    TPM_LEFTALIGN = 0x0000
    TPM_BOTTOMALIGN = 0x0020
    TPM_RIGHTBUTTON = 0x0002

    CMD_OPEN = 1001
    CMD_SEND_LINK = 1002
    CMD_DROPZONE = 1003
    CMD_TOGGLE_TUNNEL = 1004
    CMD_EXIT = 1005

    def __init__(
        self,
        icon_path: Path,
        tooltip: str,
        on_open: Callable[[], None],
        on_send_link: Callable[[], None],
        on_dropzone: Callable[[], None],
        on_toggle_tunnel: Callable[[], None],
        on_exit: Callable[[], None],
    ) -> None:
        self._icon_path = icon_path
        self._tooltip = tooltip[:120]
        self._on_open = on_open
        self._on_send_link = on_send_link
        self._on_dropzone = on_dropzone
        self._on_toggle_tunnel = on_toggle_tunnel
        self._on_exit = on_exit
        self._thread: Optional[threading.Thread] = None
        self._hwnd: int = 0
        self._hicon: int = 0
        self._started = threading.Event()
        self._lock = threading.Lock()
        self._active = False
        self._last_toast_action: Optional[Callable[[], None]] = None

    def start(self) -> None:
        if os.name != "nt":
            return
        with self._lock:
            if self._active:
                return
            self._active = True
        self._thread = threading.Thread(target=self._run_loop, name="leha-win32-tray", daemon=True)
        self._thread.start()
        self._started.wait(timeout=2.0)

    def stop(self) -> None:
        if os.name != "nt":
            return
        with self._lock:
            if not self._active:
                return
            self._active = False
            hwnd = self._hwnd
        if hwnd:
            try:
                import ctypes
                ctypes.windll.user32.PostMessageW(hwnd, 0x0010, 0, 0)  # WM_CLOSE
            except Exception:
                pass

    def show_toast(self, title: str, message: str, on_click: Optional[Callable[[], None]] = None, play_sound: bool = False) -> None:
        """Display a native Windows tray balloon notification without spawning any subprocess."""
        self._last_toast_action = on_click
        if os.name != "nt" or not self._hwnd:
            return
        if play_sound:
            try:
                import winsound
                winsound.MessageBeep(winsound.MB_OK)
            except Exception:
                pass
        try:
            import ctypes
            from ctypes import wintypes

            nid = self._make_nid(ctypes, wintypes)
            nid.uFlags = self.NIF_INFO
            nid.szInfoTitle = (title or "LEHA AirLink")[:63]
            nid.szInfo = (message or "")[:255]
            nid.dwInfoFlags = self.NIIF_INFO
            ctypes.windll.shell32.Shell_NotifyIconW(self.NIM_MODIFY, ctypes.byref(nid))
        except Exception:
            pass

    def _make_nid(self, ctypes_mod, wintypes_mod):
        class GUID(ctypes_mod.Structure):
            _fields_ = [
                ("Data1", wintypes_mod.DWORD),
                ("Data2", wintypes_mod.WORD),
                ("Data3", wintypes_mod.WORD),
                ("Data4", ctypes_mod.c_ubyte * 8),
            ]

        class NOTIFYICONDATAW(ctypes_mod.Structure):
            _fields_ = [
                ("cbSize", wintypes_mod.DWORD),
                ("hWnd", wintypes_mod.HWND),
                ("uID", wintypes_mod.UINT),
                ("uFlags", wintypes_mod.UINT),
                ("uCallbackMessage", wintypes_mod.UINT),
                ("hIcon", wintypes_mod.HICON),
                ("szTip", wintypes_mod.WCHAR * 128),
                ("dwState", wintypes_mod.DWORD),
                ("dwStateMask", wintypes_mod.DWORD),
                ("szInfo", wintypes_mod.WCHAR * 256),
                ("uTimeoutOrVersion", wintypes_mod.UINT),
                ("szInfoTitle", wintypes_mod.WCHAR * 64),
                ("dwInfoFlags", wintypes_mod.DWORD),
                ("guidItem", GUID),
                ("hBalloonIcon", wintypes_mod.HICON),
            ]

        nid = NOTIFYICONDATAW()
        nid.cbSize = ctypes_mod.sizeof(NOTIFYICONDATAW)
        nid.hWnd = self._hwnd
        nid.uID = 1
        return nid

    def _run_loop(self) -> None:
        try:
            import ctypes
            from ctypes import wintypes

            user32 = ctypes.windll.user32
            kernel32 = ctypes.windll.kernel32
            shell32 = ctypes.windll.shell32

            WNDPROCTYPE = ctypes.WINFUNCTYPE(
                ctypes.c_ssize_t,
                wintypes.HWND,
                wintypes.UINT,
                wintypes.WPARAM,
                wintypes.LPARAM,
            )

            class WNDCLASSW(ctypes.Structure):
                _fields_ = [
                    ("style", wintypes.UINT),
                    ("lpfnWndProc", WNDPROCTYPE),
                    ("cbClsExtra", ctypes.c_int),
                    ("cbWndExtra", ctypes.c_int),
                    ("hInstance", wintypes.HINSTANCE),
                    ("hIcon", wintypes.HICON),
                    ("hCursor", wintypes.HCURSOR),
                    ("hbrBackground", wintypes.HBRUSH),
                    ("lpszMenuName", wintypes.LPCWSTR),
                    ("lpszClassName", wintypes.LPCWSTR),
                ]

            def _show_context_menu(hwnd: int) -> None:
                hmenu = user32.CreatePopupMenu()
                if not hmenu:
                    return
                try:
                    user32.AppendMenuW(hmenu, self.MF_STRING, self.CMD_OPEN, "Open LEHA AirLink")
                    user32.AppendMenuW(hmenu, self.MF_SEPARATOR, 0, None)
                    user32.AppendMenuW(hmenu, self.MF_STRING, self.CMD_SEND_LINK, "Instant Send Link...")
                    user32.AppendMenuW(hmenu, self.MF_STRING, self.CMD_DROPZONE, "Create Receive Dropzone...")
                    user32.AppendMenuW(hmenu, self.MF_STRING, self.CMD_TOGGLE_TUNNEL, "Toggle Public HTTPS Tunnel")
                    user32.AppendMenuW(hmenu, self.MF_SEPARATOR, 0, None)
                    user32.AppendMenuW(hmenu, self.MF_STRING, self.CMD_EXIT, "Exit LEHA AirLink")

                    pt = wintypes.POINT()
                    user32.GetCursorPos(ctypes.byref(pt))
                    user32.SetForegroundWindow(hwnd)
                    user32.TrackPopupMenu(
                        hmenu,
                        self.TPM_LEFTALIGN | self.TPM_BOTTOMALIGN | self.TPM_RIGHTBUTTON,
                        pt.x,
                        pt.y,
                        0,
                        hwnd,
                        None,
                    )
                    user32.PostMessageW(hwnd, 0, 0, 0)
                finally:
                    user32.DestroyMenu(hmenu)

            def _wnd_proc(hwnd, msg, wparam, lparam):
                if msg == self.WM_TRAY:
                    evt = lparam & 0xFFFF
                    if evt in (self.WM_LBUTTONUP, self.WM_LBUTTONDBLCLK):
                        threading.Thread(target=self._on_open, daemon=True).start()
                    elif evt == self.WM_RBUTTONUP:
                        _show_context_menu(hwnd)
                    elif evt == self.NIN_BALLOONUSERCLICK:
                        cb = self._last_toast_action or self._on_open
                        threading.Thread(target=cb, daemon=True).start()
                    return 0
                if msg == self.WM_COMMAND:
                    cmd = wparam & 0xFFFF
                    if cmd == self.CMD_OPEN:
                        threading.Thread(target=self._on_open, daemon=True).start()
                    elif cmd == self.CMD_SEND_LINK:
                        threading.Thread(target=self._on_send_link, daemon=True).start()
                    elif cmd == self.CMD_DROPZONE:
                        threading.Thread(target=self._on_dropzone, daemon=True).start()
                    elif cmd == self.CMD_TOGGLE_TUNNEL:
                        threading.Thread(target=self._on_toggle_tunnel, daemon=True).start()
                    elif cmd == self.CMD_EXIT:
                        threading.Thread(target=self._on_exit, daemon=True).start()
                    return 0
                if msg == self.WM_DESTROY:
                    user32.PostQuitMessage(0)
                    return 0
                return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

            wnd_proc_cb = WNDPROCTYPE(_wnd_proc)
            hinst = kernel32.GetModuleHandleW(None)
            cls_name = f"LEHA_AirLink_Tray_{os.getpid()}"

            wc = WNDCLASSW()
            wc.lpfnWndProc = wnd_proc_cb
            wc.hInstance = hinst
            wc.lpszClassName = cls_name
            user32.RegisterClassW(ctypes.byref(wc))

            hwnd = user32.CreateWindowExW(0, cls_name, cls_name, 0, 0, 0, 0, 0, 0, 0, hinst, None)
            if not hwnd:
                self._started.set()
                return
            self._hwnd = hwnd

            hicon = 0
            if self._icon_path and self._icon_path.is_file():
                hicon = user32.LoadImageW(
                    0,
                    str(self._icon_path),
                    self.IMAGE_ICON,
                    0,
                    0,
                    self.LR_LOADFROMFILE | self.LR_DEFAULTSIZE,
                )
            if not hicon:
                hicon = user32.LoadIconW(0, 32512)  # IDI_APPLICATION
            self._hicon = hicon

            nid = self._make_nid(ctypes, wintypes)
            nid.uFlags = self.NIF_MESSAGE | self.NIF_ICON | self.NIF_TIP
            nid.uCallbackMessage = self.WM_TRAY
            nid.hIcon = hicon
            nid.szTip = self._tooltip
            shell32.Shell_NotifyIconW(self.NIM_ADD, ctypes.byref(nid))
            self._started.set()

            msg = wintypes.MSG()
            while user32.GetMessageW(ctypes.byref(msg), 0, 0, 0) > 0:
                user32.TranslateMessage(ctypes.byref(msg))
                user32.DispatchMessageW(ctypes.byref(msg))

            nid_del = self._make_nid(ctypes, wintypes)
            shell32.Shell_NotifyIconW(self.NIM_DELETE, ctypes.byref(nid_del))
            if self._hicon:
                try:
                    user32.DestroyIcon(self._hicon)
                except Exception:
                    pass
            self._hwnd = 0
        except Exception:
            self._started.set()
