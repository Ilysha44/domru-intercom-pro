import os
import sys
import threading
from typing import Callable, Optional

from PIL import Image, ImageDraw

try:
    import winreg
    import win32api
    import win32con
    import win32gui

    HAS_WIN32 = True
except ImportError:
    HAS_WIN32 = False


AUTOSTART_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
AUTOSTART_NAME = "DomruIntercomPro"


def ensure_ico_file(ico_path: str) -> str:
    """Create a crisp multi-size .ico file for the Windows tray and taskbar."""
    if os.path.exists(ico_path) and os.path.getsize(ico_path) > 500:
        return ico_path
    os.makedirs(os.path.dirname(ico_path), exist_ok=True)
    s = 128
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([6, 6, s - 6, s - 6], radius=28, fill=(225, 29, 72, 255))
    d.rounded_rectangle([14, 14, s - 14, s - 14], radius=22, outline=(255, 255, 255, 70), width=3)
    d.ellipse([34, 28, 94, 88], outline=(255, 255, 255, 255), width=9)
    d.ellipse([52, 46, 76, 70], fill=(255, 255, 255, 255))
    d.rounded_rectangle([42, 98, 86, 108], radius=5, fill=(255, 255, 255, 230))
    img.save(ico_path, format="ICO", sizes=[(16, 16), (32, 32), (48, 48), (64, 64)])
    return ico_path


def is_windows_autostart_enabled() -> bool:
    if not HAS_WIN32 or sys.platform != "win32":
        return False
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, AUTOSTART_KEY, 0, winreg.KEY_READ) as key:
            val, _ = winreg.QueryValueEx(key, AUTOSTART_NAME)
            return bool(val)
    except OSError:
        return False


def set_windows_autostart(enabled: bool, script_path: str) -> bool:
    if not HAS_WIN32 or sys.platform != "win32":
        return False
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, AUTOSTART_KEY, 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                py_exe = sys.executable
                pyw = os.path.join(os.path.dirname(py_exe), "pythonw.exe")
                runner = pyw if os.path.exists(pyw) else py_exe
                cmd = f'"{runner}" "{os.path.abspath(script_path)}" --tray'
                winreg.SetValueEx(key, AUTOSTART_NAME, 0, winreg.REG_SZ, cmd)
            else:
                try:
                    winreg.DeleteValue(key, AUTOSTART_NAME)
                except FileNotFoundError:
                    pass
        return True
    except OSError:
        return False


class SystemTrayController:
    """Zero-extra-dependency native Windows System Tray icon using pywin32."""

    WM_TRAYICON = (win32con.WM_USER + 20) if HAS_WIN32 else 0
    ID_SHOW = 1001
    ID_OPEN_DOOR = 1002
    ID_COURIER = 1003
    ID_QUIT = 1004

    def __init__(
        self,
        ico_path: str,
        tooltip: str,
        on_show: Callable[[], None],
        on_open_door: Callable[[], None],
        on_toggle_courier: Callable[[], None],
        on_quit: Callable[[], None],
    ):
        self.ico_path = ico_path
        self.tooltip = tooltip[:120]
        self.on_show = on_show
        self.on_open_door = on_open_door
        self.on_toggle_courier = on_toggle_courier
        self.on_quit = on_quit

        self._hwnd: Optional[int] = None
        self._thread: Optional[threading.Thread] = None
        self._running = False

    def start(self) -> bool:
        if not HAS_WIN32 or sys.platform != "win32" or self._running:
            return False
        self._running = True
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()
        return True

    def stop(self) -> None:
        self._running = False
        if HAS_WIN32 and self._hwnd:
            try:
                win32gui.PostMessage(self._hwnd, win32con.WM_CLOSE, 0, 0)
            except Exception:
                pass

    def _run_loop(self) -> None:
        try:
            ico = ensure_ico_file(self.ico_path)
            hinst = win32api.GetModuleHandle(None)
            cls_name = f"DomruIntercomTray_{os.getpid()}_{id(self)}"

            wc = win32gui.WNDCLASS()
            wc.hInstance = hinst
            wc.lpszClassName = cls_name
            wc.lpfnWndProc = {
                win32con.WM_DESTROY: self._on_destroy,
                win32con.WM_CLOSE: self._on_close,
                win32con.WM_COMMAND: self._on_command,
                self.WM_TRAYICON: self._on_tray_event,
            }
            win32gui.RegisterClass(wc)

            style = win32con.WS_OVERLAPPED | win32con.WS_SYSMENU
            self._hwnd = win32gui.CreateWindow(
                cls_name, "DomruTray", style, 0, 0, 0, 0, 0, 0, hinst, None
            )

            hicon = win32gui.LoadImage(
                hinst,
                ico,
                win32con.IMAGE_ICON,
                0,
                0,
                win32con.LR_LOADFROMFILE | win32con.LR_DEFAULTSIZE,
            )
            flags = win32gui.NIF_ICON | win32gui.NIF_MESSAGE | win32gui.NIF_TIP
            nid = (self._hwnd, 0, flags, self.WM_TRAYICON, hicon, self.tooltip)
            win32gui.Shell_NotifyIcon(win32gui.NIM_ADD, nid)

            win32gui.PumpMessages()
        except Exception as e:
            print("[Tray error]:", e)

    def _on_tray_event(self, hwnd, msg, wparam, lparam):
        if lparam in (win32con.WM_LBUTTONDBLCLK, win32con.WM_LBUTTONUP):
            self.on_show()
        elif lparam == win32con.WM_RBUTTONUP:
            self._show_menu()
        return True

    def _show_menu(self) -> None:
        if not self._hwnd:
            return
        menu = win32gui.CreatePopupMenu()
        win32gui.AppendMenu(menu, win32con.MF_STRING, self.ID_SHOW, "Показать камеру")
        win32gui.SetMenuDefaultItem(menu, 0, True)
        win32gui.AppendMenu(menu, win32con.MF_STRING, self.ID_OPEN_DOOR, "Открыть дверь")
        win32gui.AppendMenu(menu, win32con.MF_STRING, self.ID_COURIER, "Режим курьера")
        win32gui.AppendMenu(menu, win32con.MF_SEPARATOR, 0, "")
        win32gui.AppendMenu(menu, win32con.MF_STRING, self.ID_QUIT, "Выход")

        pos = win32gui.GetCursorPos()
        try:
            win32gui.SetForegroundWindow(self._hwnd)
        except Exception:
            pass
        win32gui.TrackPopupMenu(
            menu, win32con.TPM_LEFTALIGN | win32con.TPM_BOTTOMALIGN, pos[0], pos[1], 0, self._hwnd, None
        )
        win32gui.PostMessage(self._hwnd, win32con.WM_NULL, 0, 0)
        win32gui.DestroyMenu(menu)

    def _on_command(self, hwnd, msg, wparam, lparam):
        cmd_id = win32api.LOWORD(wparam)
        if cmd_id == self.ID_SHOW:
            self.on_show()
        elif cmd_id == self.ID_OPEN_DOOR:
            self.on_open_door()
        elif cmd_id == self.ID_COURIER:
            self.on_toggle_courier()
        elif cmd_id == self.ID_QUIT:
            self.on_quit()
        return 0

    def _on_close(self, hwnd, msg, wparam, lparam):
        try:
            win32gui.Shell_NotifyIcon(win32gui.NIM_DELETE, (hwnd, 0))
        except Exception:
            pass
        win32gui.DestroyWindow(hwnd)
        return 0

    def _on_destroy(self, hwnd, msg, wparam, lparam):
        self._hwnd = None
        win32gui.PostQuitMessage(0)
        return 0
