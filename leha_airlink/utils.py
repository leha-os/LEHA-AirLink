"""Platform utilities, network resolution, native dialogs, clipboard, Share menu, and firewall controls."""

import base64
import ctypes
import json
import os
import platform
import re
import socket
import subprocess
import sys
import tempfile
import threading
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from . import PORT_DISCOVERY_UDP, PORT_MOBILE_HTTP, PORT_TRANSFER_TCP


def get_local_ip() -> str:
    """Resolve the active LAN IPv4 address."""
    candidates: List[str] = []
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.5)
        try:
            sock.connect(("10.255.255.255", 1))
            ip = sock.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
        finally:
            sock.close()
    except OSError:
        pass

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254."):
                candidates.append(ip)
    except OSError:
        pass

    for prefix in ("192.168.", "10.", "172."):
        for ip in candidates:
            if ip.startswith(prefix):
                return ip

    return candidates[0] if candidates else "127.0.0.1"


def get_all_lan_ips() -> List[str]:
    """List all non-loopback IPv4 interfaces."""
    ips: List[str] = []
    primary = get_local_ip()
    if primary:
        ips.append(primary)
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127.") and not ip.startswith("169.254."):
                ips.append(ip)
    except OSError:
        pass
    return ips or ["127.0.0.1"]


def sanitize_filename(name: str) -> str:
    """Remove path traversal segments and invalid filename characters."""
    clean = name.replace("\\", "/").split("/")[-1]
    clean = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", clean).strip()
    if not clean or clean in {".", ".."}:
        return "unnamed_file"
    return clean


def sanitize_relative_path(rel_path: str) -> Path:
    """Sanitize a relative directory tree path safely."""
    parts = [
        sanitize_filename(part)
        for part in rel_path.replace("\\", "/").split("/")
        if part and part not in {".", ".."}
    ]
    if not parts:
        return Path("unnamed_file")
    return Path(*parts)


def resolve_destination_path(base_dir: Path, rel_path: str, policy: str = "rename") -> Tuple[Optional[Path], str]:
    """Compute destination file path applying conflict resolution policy."""
    safe_rel = sanitize_relative_path(rel_path)
    target = base_dir / safe_rel
    target.parent.mkdir(parents=True, exist_ok=True)

    if not target.exists():
        return target, "create"

    if policy == "skip":
        return None, "skipped"

    if policy == "overwrite":
        return target, "overwrite"

    stem = target.stem
    suffix = target.suffix
    counter = 2
    while True:
        candidate = target.with_name(f"{stem} ({counter}){suffix}")
        if not candidate.exists():
            return candidate, "renamed"
        counter += 1


def open_folder_in_os(path_str: str) -> bool:
    """Launch the native file manager at the specified directory."""
    target = Path(path_str)
    target.mkdir(parents=True, exist_ok=True)
    try:
        if os.name == "nt":
            os.startfile(str(target))  # type: ignore[attr-defined]
        elif sys.platform == "darwin":
            subprocess.Popen(["open", str(target)])
        else:
            subprocess.Popen(["xdg-open", str(target)])
        return True
    except OSError:
        return False


def open_file_in_os(path_str: str) -> bool:
    """Open an existing file with the native OS default handler."""
    target = Path(path_str)
    if not target.exists():
        return False
    try:
        if os.name == "nt":
            os.startfile(str(target))  # type: ignore[attr-defined]
        elif sys.platform == "darwin":
            subprocess.Popen(["open", str(target)])
        else:
            subprocess.Popen(["xdg-open", str(target)])
        return True
    except OSError:
        return False


_PS_MODERN_FOLDER_TEMPLATE = """$code = @"
using System;
using System.Runtime.InteropServices;

public static class LehaModernFolder {
    [ComImport, Guid("DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7")]
    private class FileOpenDialogRCW {}

    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("d57c7288-d4ad-4768-be02-9d969532d960")]
    private interface IFileOpenDialog {
        [PreserveSig] int Show(IntPtr parent);
        void SetFileTypes(); void SetFileTypeIndex(); void GetFileTypeIndex(); void Advise(); void Unadvise();
        void SetOptions(uint fos);
        void GetOptions(out uint fos);
        void SetDefaultFolder(IShellItem psi);
        void SetFolder(IShellItem psi);
        void GetFolder(out IShellItem ppsi);
        void GetCurrentSelection(out IShellItem ppsi);
        void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string pszName);
        void GetFileName([MarshalAs(UnmanagedType.LPWStr)] out string pszName);
        void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string pszTitle);
        void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string pszText);
        void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string pszLabel);
        void GetResult(out IShellItem ppsi);
    }

    [ComImport, InterfaceType(ComInterfaceType.InterfaceIsIUnknown), Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE")]
    private interface IShellItem {
        void BindToHandler(); void GetParent();
        void GetDisplayName(uint sigdnName, [MarshalAs(UnmanagedType.LPWStr)] out string ppszName);
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern int SHCreateItemFromParsingName(string pszPath, IntPtr pbc, ref Guid riid, out IShellItem ppv);

    public static string Pick(string initialDir) {
        var dlg = (IFileOpenDialog)new FileOpenDialogRCW();
        uint opts;
        dlg.GetOptions(out opts);
        dlg.SetOptions(opts | 0x00000020u | 0x00000040u | 0x00000800u);
        dlg.SetTitle("LEHA AirLink - Chọn thư mục");
        if (!string.IsNullOrEmpty(initialDir)) {
            Guid iid = new Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE");
            IShellItem folder;
            if (SHCreateItemFromParsingName(initialDir, IntPtr.Zero, ref iid, out folder) == 0 && folder != null) {
                dlg.SetFolder(folder);
            }
        }
        int hr = dlg.Show(IntPtr.Zero);
        if (hr != 0) return null;
        IShellItem item;
        dlg.GetResult(out item);
        if (item == null) return null;
        string path;
        item.GetDisplayName(0x80058000u, out path);
        return path;
    }
}
"@
Add-Type -TypeDefinition $code -Language CSharp
$picked = [LehaModernFolder]::Pick('__INIT__')
$json = ConvertTo-Json -InputObject $picked -Compress
[System.IO.File]::WriteAllText('__OUT__', $json, [System.Text.Encoding]::UTF8)
"""


def _run_win32_com_dialog(kind: str, initial_dir: str = "") -> Tuple[bool, Any]:
    """Open the modern Windows 10/11 Explorer dialog via COM IFileOpenDialog on a clean STA thread."""
    if os.name != "nt":
        return False, None

    result_box: Dict[str, Any] = {"ok": False, "value": [] if kind == "files" else None}

    def _sta_worker() -> None:
        from ctypes import wintypes

        class GUID(ctypes.Structure):
            _fields_ = [
                ("Data1", wintypes.DWORD),
                ("Data2", wintypes.WORD),
                ("Data3", wintypes.WORD),
                ("Data4", ctypes.c_ubyte * 8),
            ]

        def _vtable(ptr_val: int):
            vtable_addr = ctypes.cast(ctypes.c_void_p(ptr_val), ctypes.POINTER(ctypes.c_void_p))[0]
            return ctypes.cast(ctypes.c_void_p(vtable_addr), ctypes.POINTER(ctypes.c_void_p))

        def _release(ptr_val: int) -> None:
            if not ptr_val:
                return
            try:
                vt = _vtable(ptr_val)
                rel = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(vt[2])
                rel(ctypes.c_void_p(ptr_val))
            except Exception:
                pass

        ole32 = ctypes.windll.ole32
        shell32 = ctypes.windll.shell32
        user32 = ctypes.windll.user32

        ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, wintypes.DWORD]
        ole32.CoInitializeEx.restype = ctypes.c_long
        ole32.CoCreateInstance.argtypes = [
            ctypes.POINTER(GUID),
            ctypes.c_void_p,
            wintypes.DWORD,
            ctypes.POINTER(GUID),
            ctypes.POINTER(ctypes.c_void_p),
        ]
        ole32.CoCreateInstance.restype = ctypes.c_long
        ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
        ole32.CoTaskMemFree.restype = None

        shell32.SHCreateItemFromParsingName.argtypes = [
            wintypes.LPCWSTR,
            ctypes.c_void_p,
            ctypes.POINTER(GUID),
            ctypes.POINTER(ctypes.c_void_p),
        ]
        shell32.SHCreateItemFromParsingName.restype = ctypes.c_long

        COINIT_APARTMENTTHREADED = 0x2
        COINIT_DISABLE_OLE1DDE = 0x4
        CLSCTX_INPROC_SERVER = 0x1
        FOS_PICKFOLDERS = 0x00000020
        FOS_FORCEFILESYSTEM = 0x00000040
        FOS_ALLOWMULTISELECT = 0x00000200
        FOS_PATHMUSTEXIST = 0x00000800
        FOS_FILEMUSTEXIST = 0x00001000
        SIGDN_FILESYSPATH = 0x80058000
        HRESULT_CANCELLED = -2147023673  # 0x800704C7

        clsid_open = GUID(0xDC1C5A9C, 0xE88A, 0x4DDE, (ctypes.c_ubyte * 8)(0xA5, 0xA1, 0x60, 0xF8, 0x2A, 0x20, 0xAE, 0xF7))
        iid_open = GUID(0xD57C7288, 0xD4AD, 0x4768, (ctypes.c_ubyte * 8)(0xBE, 0x02, 0x9D, 0x96, 0x95, 0x32, 0xD9, 0x60))
        iid_item = GUID(0x43826D1E, 0xE718, 0x42EE, (ctypes.c_ubyte * 8)(0xBC, 0x55, 0xA1, 0xE2, 0x61, 0xC3, 0x7B, 0xFE))

        hr_init = ole32.CoInitializeEx(None, COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE)
        need_uninit = hr_init in (0, 1)
        dlg_ptr = ctypes.c_void_p()
        init_item = ctypes.c_void_p()

        try:
            try:
                user32.AllowSetForegroundWindow(-1)
            except Exception:
                pass

            hr = ole32.CoCreateInstance(
                ctypes.byref(clsid_open),
                None,
                CLSCTX_INPROC_SERVER,
                ctypes.byref(iid_open),
                ctypes.byref(dlg_ptr),
            )
            if hr < 0 or not dlg_ptr.value:
                return

            vt = _vtable(dlg_ptr.value)
            show_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wintypes.HWND)(vt[3])
            set_opts_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wintypes.DWORD)(vt[9])
            get_opts_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(wintypes.DWORD))(vt[10])
            set_folder_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_void_p)(vt[12])
            set_title_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, wintypes.LPCWSTR)(vt[17])
            get_result_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(vt[20])
            get_results_fn = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(vt[27])

            opts = wintypes.DWORD(0)
            get_opts_fn(dlg_ptr, ctypes.byref(opts))
            if kind == "folder":
                new_opts = opts.value | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST
                set_title_fn(dlg_ptr, "LEHA AirLink - Chọn thư mục")
            else:
                new_opts = opts.value | FOS_ALLOWMULTISELECT | FOS_FORCEFILESYSTEM | FOS_FILEMUSTEXIST
                set_title_fn(dlg_ptr, "LEHA AirLink - Chọn tệp")
            set_opts_fn(dlg_ptr, new_opts)

            if initial_dir and os.path.isdir(initial_dir):
                hr_dir = shell32.SHCreateItemFromParsingName(
                    initial_dir, None, ctypes.byref(iid_item), ctypes.byref(init_item)
                )
                if hr_dir >= 0 and init_item.value:
                    set_folder_fn(dlg_ptr, init_item)

            # Use NULL hwndOwner (0) to avoid cross-process ownership errors with Edge/Chrome/Vivaldi
            hr_show = show_fn(dlg_ptr, wintypes.HWND(0))
            if hr_show == HRESULT_CANCELLED:
                result_box["ok"] = True
                result_box["value"] = [] if kind == "files" else None
                return
            if hr_show < 0:
                return

            if kind == "folder":
                item_ptr = ctypes.c_void_p()
                if get_result_fn(dlg_ptr, ctypes.byref(item_ptr)) >= 0 and item_ptr.value:
                    try:
                        ivt = _vtable(item_ptr.value)
                        get_name_fn = ctypes.WINFUNCTYPE(
                            ctypes.c_long, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p)
                        )(ivt[5])
                        name_ptr = ctypes.c_void_p()
                        if get_name_fn(item_ptr, SIGDN_FILESYSPATH, ctypes.byref(name_ptr)) >= 0 and name_ptr.value:
                            try:
                                result_box["value"] = ctypes.wstring_at(name_ptr.value)
                            finally:
                                ole32.CoTaskMemFree(name_ptr)
                        result_box["ok"] = True
                    finally:
                        _release(item_ptr.value)
            else:
                arr_ptr = ctypes.c_void_p()
                if get_results_fn(dlg_ptr, ctypes.byref(arr_ptr)) >= 0 and arr_ptr.value:
                    selected: List[str] = []
                    try:
                        avt = _vtable(arr_ptr.value)
                        get_count_fn = ctypes.WINFUNCTYPE(
                            ctypes.c_long, ctypes.c_void_p, ctypes.POINTER(wintypes.DWORD)
                        )(avt[7])
                        get_at_fn = ctypes.WINFUNCTYPE(
                            ctypes.c_long, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p)
                        )(avt[8])
                        count = wintypes.DWORD(0)
                        if get_count_fn(arr_ptr, ctypes.byref(count)) >= 0:
                            for idx in range(count.value):
                                it_ptr = ctypes.c_void_p()
                                if get_at_fn(arr_ptr, idx, ctypes.byref(it_ptr)) >= 0 and it_ptr.value:
                                    try:
                                        ivt = _vtable(it_ptr.value)
                                        get_name_fn = ctypes.WINFUNCTYPE(
                                            ctypes.c_long, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p)
                                        )(ivt[5])
                                        name_ptr = ctypes.c_void_p()
                                        if get_name_fn(it_ptr, SIGDN_FILESYSPATH, ctypes.byref(name_ptr)) >= 0 and name_ptr.value:
                                            try:
                                                selected.append(ctypes.wstring_at(name_ptr.value))
                                            finally:
                                                ole32.CoTaskMemFree(name_ptr)
                                    finally:
                                        _release(it_ptr.value)
                        result_box["ok"] = True
                        result_box["value"] = selected
                    finally:
                        _release(arr_ptr.value)
        except Exception:
            pass
        finally:
            if init_item.value:
                _release(init_item.value)
            if dlg_ptr.value:
                _release(dlg_ptr.value)
            if need_uninit:
                try:
                    ole32.CoUninitialize()
                except Exception:
                    pass

    worker = threading.Thread(target=_sta_worker, name="leha-win32-dlg", daemon=True)
    worker.start()
    worker.join(timeout=300.0)
    return bool(result_box["ok"]), result_box["value"]


def _run_win32_ps_modern_folder_dialog(initial_dir: str = "") -> Tuple[bool, Optional[str]]:
    """Fallback modern Windows 10/11 Explorer folder dialog via compiled C# IFileOpenDialog in PowerShell STA."""
    if os.name != "nt":
        return False, None

    fd, out_file = tempfile.mkstemp(prefix="leha_fdir_", suffix=".json")
    os.close(fd)
    try:
        esc_out = out_file.replace("'", "''")
        esc_init = (initial_dir or "").replace("'", "''")
        ps = _PS_MODERN_FOLDER_TEMPLATE.replace("__INIT__", esc_init).replace("__OUT__", esc_out)
        encoded = base64.b64encode(ps.encode("utf-16le")).decode("ascii")
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-STA", "-WindowStyle", "Hidden", "-EncodedCommand", encoded],
            capture_output=True,
            timeout=180,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if proc.returncode == 0 and os.path.isfile(out_file):
            raw = Path(out_file).read_text(encoding="utf-8-sig").strip()
            if raw:
                parsed = json.loads(raw)
                return True, parsed if isinstance(parsed, str) and parsed else None
    except Exception:
        pass
    finally:
        try:
            os.unlink(out_file)
        except OSError:
            pass
    return False, None


def _run_tk_temp_dialog(kind: str, initial_dir: str = "") -> Tuple[bool, Any]:
    """Non-Windows tkinter file/folder dialog running in an isolated child process."""
    if getattr(sys, "frozen", False):
        return False, None

    fd, out_file = tempfile.mkstemp(prefix="leha_dlg_", suffix=".json")
    os.close(fd)
    try:
        script = (
            "import json, pathlib, sys, tkinter as tk\n"
            "from tkinter import filedialog\n"
            "out_path, kind, init_dir = sys.argv[1], sys.argv[2], sys.argv[3]\n"
            "root = tk.Tk()\n"
            "root.withdraw()\n"
            "root.attributes('-topmost', True)\n"
            "root.update()\n"
            "if kind == 'files':\n"
            "    res = list(filedialog.askopenfilenames(parent=root, title='LEHA AirLink - Select Files'))\n"
            "else:\n"
            "    kw = {'parent': root, 'title': 'LEHA AirLink - Select Folder'}\n"
            "    if init_dir:\n"
            "        kw['initialdir'] = init_dir\n"
            "    res = filedialog.askdirectory(**kw) or None\n"
            "root.destroy()\n"
            "pathlib.Path(out_path).write_text(json.dumps(res, ensure_ascii=False), encoding='utf-8')\n"
        )
        proc = subprocess.run(
            [sys.executable, "-c", script, out_file, kind, initial_dir or ""],
            capture_output=True,
            timeout=180,
        )
        if proc.returncode == 0 and os.path.isfile(out_file):
            raw = Path(out_file).read_text(encoding="utf-8").strip()
            if raw:
                return True, json.loads(raw)
    except Exception:
        pass
    finally:
        try:
            os.unlink(out_file)
        except OSError:
            pass
    return False, None


def pick_files_dialog_ex() -> Tuple[bool, List[str]]:
    """Open modern native multi-file chooser."""
    if os.name == "nt":
        ok, res = _run_win32_com_dialog("files")
        if ok:
            return True, list(res or [])
    ok, res = _run_tk_temp_dialog("files")
    if ok:
        return True, list(res or [])
    return False, []


def pick_folder_dialog_ex(initial_dir: str = "") -> Tuple[bool, Optional[str]]:
    """Open modern Windows 10/11 Explorer folder picker (never falls back to legacy tree dialog on Windows)."""
    if os.name == "nt":
        ok, res = _run_win32_com_dialog("folder", initial_dir=initial_dir)
        if ok:
            return True, res if isinstance(res, str) and res else None
        ok, res = _run_win32_ps_modern_folder_dialog(initial_dir=initial_dir)
        if ok:
            return True, res
        return False, None
    ok, res = _run_tk_temp_dialog("folder", initial_dir=initial_dir)
    if ok:
        return True, res if isinstance(res, str) and res else None
    return False, None


def pick_files_dialog() -> List[str]:
    """Open modern native multi-file chooser and return selected paths."""
    _, paths = pick_files_dialog_ex()
    return paths


def pick_folder_dialog(initial_dir: str = "") -> Optional[str]:
    """Open modern native folder chooser and return selected directory path."""
    _, folder = pick_folder_dialog_ex(initial_dir)
    return folder


def read_clipboard_files() -> List[str]:
    """Read copied file paths from Windows Explorer clipboard via CF_HDROP."""
    if os.name != "nt":
        return []
    CF_HDROP = 15
    user32 = ctypes.windll.user32
    shell32 = ctypes.windll.shell32
    files: List[str] = []

    if not user32.OpenClipboard(0):
        return files
    try:
        hdrop = user32.GetClipboardData(CF_HDROP)
        if not hdrop:
            return files
        count = shell32.DragQueryFileW(hdrop, 0xFFFFFFFF, None, 0)
        for idx in range(count):
            buf = ctypes.create_unicode_buffer(2048)
            shell32.DragQueryFileW(hdrop, idx, buf, 2048)
            if buf.value and os.path.exists(buf.value):
                files.append(buf.value)
    except Exception:
        return []
    finally:
        user32.CloseClipboard()
    return files


def set_windows_startup(enabled: bool, minimized: bool = False) -> Tuple[bool, str]:
    """Register or remove LEHA AirLink in HKCU Windows Run key."""
    if os.name != "nt":
        return False, "Windows startup integration is only available on Windows."
    try:
        import winreg

        key_path = r"Software\Microsoft\Windows\CurrentVersion\Run"
        app_root = Path(__file__).resolve().parent.parent
        flag = " --minimized" if minimized else ""
        if getattr(sys, "frozen", False):
            cmd = f'"{sys.executable}"{flag}'
        elif (app_root / "LEHA_AirLink.vbs").exists() and not minimized:
            cmd = f'wscript.exe "{app_root / "LEHA_AirLink.vbs"}"'
        else:
            main_py = app_root / "main.py"
            cmd = f'"{sys.executable}" "{main_py}"{flag}'

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key_path, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.SetValueEx(key, "LEHAAirLink", 0, winreg.REG_SZ, cmd)
            else:
                try:
                    winreg.DeleteValue(key, "LEHAAirLink")
                except FileNotFoundError:
                    pass
        return True, "Windows startup configuration updated."
    except Exception as exc:
        return False, str(exc)


def check_windows_share_menu_status() -> bool:
    """Check whether LEHA AirLink is registered in the Windows Explorer right-click/SendTo menus."""
    if os.name != "nt":
        return False
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Classes\*\shell\LEHAAirLink", 0, winreg.KEY_READ):
            return True
    except OSError:
        return False


def set_windows_share_menu(enabled: bool, app_root: Optional[Path] = None) -> Tuple[bool, str]:
    """Install or remove LEHA AirLink in Windows Explorer context menu and SendTo folder (HKCU, no admin required)."""
    if os.name != "nt":
        return False, "Windows Explorer integration is only available on Windows."
    try:
        import winreg

        root = app_root or Path(__file__).resolve().parent.parent
        icon_path = root / "assets" / "leha_airlink.ico"
        share_vbs = root / "Share_Handler.vbs"
        if getattr(sys, "frozen", False):
            cmd = f'"{sys.executable}" --share "%1"'
        elif share_vbs.exists():
            cmd = f'wscript.exe "{share_vbs}" "%1"'
        else:
            cmd = f'"{sys.executable}" "{root / "main.py"}" --share "%1"'

        shell_roots = [
            r"Software\Classes\*\shell\LEHAAirLink",
            r"Software\Classes\Directory\shell\LEHAAirLink",
        ]
        sendto_lnk = Path(os.environ.get("APPDATA", str(Path.home()))) / "Microsoft" / "Windows" / "SendTo" / "LEHA AirLink.lnk"

        if enabled:
            for reg_path in shell_roots:
                with winreg.CreateKey(winreg.HKEY_CURRENT_USER, reg_path) as k:
                    winreg.SetValueEx(k, "", 0, winreg.REG_SZ, "Send with LEHA AirLink")
                    winreg.SetValueEx(k, "MUIVerb", 0, winreg.REG_SZ, "Send with LEHA AirLink")
                    if icon_path.exists():
                        winreg.SetValueEx(k, "Icon", 0, winreg.REG_SZ, str(icon_path))
                with winreg.CreateKey(winreg.HKEY_CURRENT_USER, reg_path + r"\command") as ck:
                    winreg.SetValueEx(ck, "", 0, winreg.REG_SZ, cmd)

            # Create Windows SendTo shortcut for multi-file right-click -> Send to -> LEHA AirLink
            if share_vbs.exists():
                ps_script = (
                    "$ws = New-Object -ComObject WScript.Shell; "
                    f"$s = $ws.CreateShortcut('{str(sendto_lnk)}'); "
                    "$s.TargetPath = 'wscript.exe'; "
                    f"$s.Arguments = '\"{str(share_vbs)}\"'; "
                    f"$s.WorkingDirectory = '{str(root)}'; "
                    f"$s.IconLocation = '{str(icon_path)},0'; "
                    "$s.Save()"
                )
                subprocess.run(
                    ["powershell", "-NoProfile", "-Command", ps_script],
                    capture_output=True,
                    timeout=10,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
            return True, "Installed LEHA AirLink into Windows Share/SendTo menus."

        for reg_path in shell_roots:
            try:
                winreg.DeleteKey(winreg.HKEY_CURRENT_USER, reg_path + r"\command")
            except OSError:
                pass
            try:
                winreg.DeleteKey(winreg.HKEY_CURRENT_USER, reg_path)
            except OSError:
                pass
        if sendto_lnk.exists():
            try:
                sendto_lnk.unlink()
            except OSError:
                pass
        return True, "Removed LEHA AirLink from Windows Share/SendTo menus."
    except Exception as exc:
        return False, str(exc)


def check_windows_firewall_status() -> bool:
    """Verify whether LEHA AirLink inbound firewall rules are present."""
    if os.name != "nt":
        return True
    try:
        proc = subprocess.run(
            ["netsh", "advfirewall", "firewall", "show", "rule", "name=LEHA AirLink Transfer"],
            capture_output=True,
            text=True,
            timeout=5,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return proc.returncode == 0 and "LEHA AirLink Transfer" in proc.stdout
    except Exception:
        return False


def open_windows_firewall_ports() -> Tuple[bool, str]:
    """Invoke elevated netsh commands to allow LEHA AirLink LAN ports."""
    if os.name != "nt":
        return True, "Firewall auto-configuration is not required on this OS."

    commands = [
        'netsh advfirewall firewall delete rule name="LEHA AirLink Transfer" >nul 2>&1',
        'netsh advfirewall firewall delete rule name="LEHA AirLink Discovery" >nul 2>&1',
        'netsh advfirewall firewall delete rule name="LEHA AirLink Mobile" >nul 2>&1',
        f'netsh advfirewall firewall add rule name="LEHA AirLink Transfer" dir=in action=allow protocol=TCP localport={PORT_TRANSFER_TCP}',
        f'netsh advfirewall firewall add rule name="LEHA AirLink Discovery" dir=in action=allow protocol=UDP localport={PORT_DISCOVERY_UDP}',
        f'netsh advfirewall firewall add rule name="LEHA AirLink Mobile" dir=in action=allow protocol=TCP localport={PORT_MOBILE_HTTP}',
    ]
    joined = " & ".join(commands)
    try:
        ret = ctypes.windll.shell32.ShellExecuteW(
            None, "runas", "cmd.exe", f"/c {joined}", None, 0
        )
        if int(ret) > 32:
            return True, "Windows Firewall rules requested."
        return False, "Administrator permission was denied."
    except Exception as exc:
        return False, str(exc)


def get_system_info() -> dict:
    """Gather host environment diagnostics."""
    return {
        "os": platform.system(),
        "os_release": platform.release(),
        "python": platform.python_version(),
        "ip": get_local_ip(),
        "ips": get_all_lan_ips(),
    }
