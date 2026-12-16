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


def _run_tk_temp_dialog(kind: str, initial_dir: str = "") -> Tuple[bool, Any]:
    """Run tkinter filedialog in an isolated child process writing UTF-8 JSON to a temp file."""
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
        kwargs: Dict[str, Any] = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        proc = subprocess.run(
            [sys.executable, "-c", script, out_file, kind, initial_dir or ""],
            capture_output=True,
            timeout=180,
            **kwargs,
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


def _run_windows_ps_dialog(kind: str, initial_dir: str = "") -> Tuple[bool, Any]:
    """Native Windows file/folder dialog via PowerShell STA writing UTF-8 JSON to a temp file."""
    if os.name != "nt":
        return False, None

    fd, out_file = tempfile.mkstemp(prefix="leha_psdlg_", suffix=".json")
    os.close(fd)
    try:
        escaped_out = out_file.replace("'", "''")
        escaped_init = (initial_dir or "").replace("'", "''")
        if kind == "files":
            ps_body = (
                "Add-Type -AssemblyName System.Windows.Forms\n"
                "[System.Windows.Forms.Application]::EnableVisualStyles()\n"
                "$owner = New-Object System.Windows.Forms.Form\n"
                "$owner.TopMost = $true\n"
                "$owner.StartPosition = 'CenterScreen'\n"
                "$owner.ShowInTaskbar = $false\n"
                "$owner.Opacity = 0\n"
                "$owner.Show()\n"
                "$dlg = New-Object System.Windows.Forms.OpenFileDialog\n"
                "$dlg.Title = 'LEHA AirLink - Select Files'\n"
                "$dlg.Multiselect = $true\n"
                "$dlg.AutoUpgradeEnabled = $true\n"
                "$res = @()\n"
                "if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {\n"
                "  $res = @($dlg.FileNames)\n"
                "}\n"
                "$owner.Close(); $owner.Dispose()\n"
                "$json = ConvertTo-Json -InputObject $res -Compress\n"
                f"[System.IO.File]::WriteAllText('{escaped_out}', $json, [System.Text.Encoding]::UTF8)\n"
            )
        else:
            ps_body = (
                "Add-Type -AssemblyName System.Windows.Forms\n"
                "[System.Windows.Forms.Application]::EnableVisualStyles()\n"
                "$owner = New-Object System.Windows.Forms.Form\n"
                "$owner.TopMost = $true\n"
                "$owner.StartPosition = 'CenterScreen'\n"
                "$owner.ShowInTaskbar = $false\n"
                "$owner.Opacity = 0\n"
                "$owner.Show()\n"
                "$dlg = New-Object System.Windows.Forms.FolderBrowserDialog\n"
                "$dlg.Description = 'LEHA AirLink - Select Folder'\n"
                "$dlg.UseDescriptionForTitle = $true\n"
                "$dlg.ShowNewFolderButton = $true\n"
                f"if ('{escaped_init}' -ne '' -and (Test-Path -LiteralPath '{escaped_init}')) {{ $dlg.SelectedPath = '{escaped_init}' }}\n"
                "$res = $null\n"
                "if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {\n"
                "  $res = $dlg.SelectedPath\n"
                "}\n"
                "$owner.Close(); $owner.Dispose()\n"
                "$json = ConvertTo-Json -InputObject $res -Compress\n"
                f"[System.IO.File]::WriteAllText('{escaped_out}', $json, [System.Text.Encoding]::UTF8)\n"
            )

        encoded = base64.b64encode(ps_body.encode("utf-16le")).decode("ascii")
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
                if kind == "files":
                    if isinstance(parsed, str):
                        return True, [parsed]
                    if isinstance(parsed, list):
                        return True, [str(x) for x in parsed if x]
                    return True, []
                return True, parsed if isinstance(parsed, str) and parsed else None
    except Exception:
        pass
    finally:
        try:
            os.unlink(out_file)
        except OSError:
            pass
    return False, None


def pick_files_dialog_ex() -> Tuple[bool, List[str]]:
    """Open native multi-file chooser using temp-file Tk with Windows PowerShell STA fallback."""
    ok, res = _run_tk_temp_dialog("files")
    if ok:
        return True, list(res or [])
    ok, res = _run_windows_ps_dialog("files")
    if ok:
        return True, list(res or [])
    return False, []


def pick_folder_dialog_ex(initial_dir: str = "") -> Tuple[bool, Optional[str]]:
    """Open native folder chooser using temp-file Tk with Windows PowerShell STA fallback."""
    ok, res = _run_tk_temp_dialog("folder", initial_dir=initial_dir)
    if ok:
        return True, res if isinstance(res, str) and res else None
    ok, res = _run_windows_ps_dialog("folder", initial_dir=initial_dir)
    if ok:
        return True, res if isinstance(res, str) and res else None
    return False, None


def pick_files_dialog() -> List[str]:
    """Open native multi-file chooser and return selected paths."""
    _, paths = pick_files_dialog_ex()
    return paths


def pick_folder_dialog(initial_dir: str = "") -> Optional[str]:
    """Open native folder chooser and return selected directory path."""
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
        vbs_launcher = app_root / "LEHA_AirLink.vbs"
        if vbs_launcher.exists():
            cmd = f'wscript.exe "{vbs_launcher}"'
        else:
            main_py = app_root / "main.py"
            flag = " --minimized" if minimized else ""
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
    """Check whether LEHA AirLink is registered in the Windows Explorer right-click / SendTo menus."""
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
        if share_vbs.exists():
            cmd = f'wscript.exe "{share_vbs}" "%1"'
        elif getattr(sys, "frozen", False):
            cmd = f'"{sys.executable}" --share "%1"'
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
                    winreg.SetValueEx(k, "", 0, winreg.REG_SZ, "Gửi nhanh qua LEHA AirLink")
                    winreg.SetValueEx(k, "MUIVerb", 0, winreg.REG_SZ, "Gửi nhanh qua LEHA AirLink")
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
            return True, "Installed LEHA AirLink into Windows Share / SendTo menus."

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
        return True, "Removed LEHA AirLink from Windows Share / SendTo menus."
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
