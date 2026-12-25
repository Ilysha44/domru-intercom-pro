import ctypes
import datetime
import io
import os
import subprocess
import sys
import threading
import time
import tkinter as tk
import uuid
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor
from typing import Any, Callable, Dict, List, Optional, Tuple
from xml.sax.saxutils import escape as _xml_escape

import customtkinter as ctk
import vlc
from PIL import Image, ImageDraw, ImageOps, ImageTk

from api import (
    CallEvent,
    CameraEvent,
    DeviceInfo,
    DomruAPI,
    get_active_account,
    get_ready_accounts,
    is_account_ready,
    is_config_ready,
    load_config,
    save_config,
)
from icons import IconPack, make_placeholder_thumbnail, make_rounded_thumbnail
from modals import (
    C_ACCENT_TEXT,
    C_AMBER,
    C_ARCHIVE,
    C_ARCHIVE_BG,
    C_BORDER,
    C_CARD,
    C_CARD_HOVER,
    C_DOOR,
    C_SUCCESS,
    C_SUCCESS_BG,
    C_SURFACE,
    C_TEXT,
    C_TEXT_MUTED,
    C_TEXT_SUB,
    C_TRACK,
    C_VOID,
    FONT_FAMILY,
    THEME_MODE,
    FeedbackModal,
    HoverTooltip,
    SettingsModal,
    ShortcutsModal,
    SnapshotModal,
    apply_windows_dark_chrome,
)
from sip_client import DomruSipListener
from tray import (
    APP_USER_MODEL_ID,
    SingleInstanceGuard,
    SystemTrayController,
    apply_window_taskbar_identity,
    ensure_ico_file,
)
from updater import FEEDBACK_SURVEY_VERSION, check_for_updates

try:
    import winsound
except ImportError:
    winsound = None

C_LIVE = "#ef4444"
C_LIVE_BG = "#2b1218"
C_SUCCESS_HOVER = "#059669"
C_DOOR_HOVER = "#be123c"
C_AMBER_BG = "#2c200b"

RU_MONTHS = [
    "", "янв", "фев", "мар", "апр", "мая", "июн",
    "июл", "авг", "сен", "окт", "ноя", "дек",
]


def fmt_human_time(ts: int) -> str:
    dt = datetime.datetime.fromtimestamp(ts)
    now = datetime.datetime.now()
    if dt.date() == now.date():
        return f"Сегодня, {dt.strftime('%H:%M:%S')}"
    if dt.date() == (now - datetime.timedelta(days=1)).date():
        return f"Вчера, {dt.strftime('%H:%M:%S')}"
    return f"{dt.day} {RU_MONTHS[dt.month]}, {dt.strftime('%H:%M')}"


def fmt_short_time(ts: int, show_date: bool = False) -> str:
    dt = datetime.datetime.fromtimestamp(ts)
    if show_date:
        return f"{dt.day} {RU_MONTHS[dt.month]} {dt.strftime('%H:%M')}"
    return dt.strftime("%H:%M")


def fmt_file_size(num_bytes: int) -> str:
    if num_bytes < 1024 * 1024:
        return f"{max(1, num_bytes // 1024)} КБ"
    return f"{num_bytes / (1024 * 1024):.1f} МБ"


def create_app_icon_photo() -> ImageTk.PhotoImage:
    s = 128
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([6, 6, s - 6, s - 6], radius=28, fill=(225, 29, 72, 255))
    d.rounded_rectangle([14, 14, s - 14, s - 14], radius=22, outline=(255, 255, 255, 55), width=3)
    d.ellipse([34, 28, 94, 88], outline=(255, 255, 255, 255), width=8)
    d.ellipse([52, 46, 76, 70], fill=(255, 255, 255, 255))
    d.rounded_rectangle([42, 98, 86, 108], radius=5, fill=(255, 255, 255, 220))
    return ImageTk.PhotoImage(img.resize((32, 32), Image.Resampling.LANCZOS))


def send_windows_toast(title: str, body: str) -> None:
    if sys.platform != "win32":
        return

    def _run():
        try:
            t_esc = _xml_escape(str(title)).replace("'", "''")
            b_esc = _xml_escape(str(body)).replace("'", "''")
            ps = (
                "[Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, "
                "ContentType = WindowsRuntime] | Out-Null; "
                "[Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, "
                "ContentType = WindowsRuntime] | Out-Null; "
                f"$xml = '<toast><visual><binding template=\"ToastText02\">"
                f"<text id=\"1\">{t_esc}</text><text id=\"2\">{b_esc}</text>"
                f"</binding></visual></toast>'; "
                "$doc = New-Object Windows.Data.Xml.Dom.XmlDocument; $doc.LoadXml($xml); "
                "$toast = New-Object Windows.UI.Notifications.ToastNotification $doc; "
                "[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier("
                "'{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\\WindowsPowerShell\\v1.0\\powershell.exe'"
                ").Show($toast)"
            )
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            subprocess.Popen(
                ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                creationflags=creationflags,
            )
        except Exception:
            pass

    threading.Thread(target=_run, daemon=True).start()


class SecondaryCameraTile(ctk.CTkFrame):
    """Independent live VLC camera tile for Multi-Camera Split/Grid view."""

    def __init__(
        self,
        master,
        account: Dict[str, Any],
        api: DomruAPI,
        vlc_instance: vlc.Instance,
        icons: IconPack,
        light_stream: bool,
        on_focus: Callable[[str], None],
        on_open_door: Callable[[str], None],
    ):
        super().__init__(master, fg_color="#050608", corner_radius=10, border_width=1, border_color=C_BORDER)
        self.account = account
        self.acc_id = str(account["id"])
        self.api = api
        self.vlc_instance = vlc_instance
        self.icons = icons
        self.light_stream = light_stream
        self.on_focus = on_focus
        self.on_open_door = on_open_door

        self.is_muted = True  # Secondary cameras start muted so audio doesn't clash
        self.running = True
        self.player = self.vlc_instance.media_player_new()

        # Compact sleek header strip above VLC HWND
        self.hdr = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=34, cursor="hand2")
        self.hdr.pack(side="top", fill="x", padx=1, pady=(1, 0))
        self.hdr.pack_propagate(False)

        self.dot = ctk.CTkLabel(self.hdr, text="●", font=(FONT_FAMILY, 10, "bold"), text_color=C_AMBER)
        self.dot.pack(side="left", padx=(10, 5))

        label_txt = str(account.get("label") or "Камера")
        self.title_lbl = ctk.CTkLabel(
            self.hdr, text=label_txt, font=(FONT_FAMILY, 11, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.title_lbl.pack(side="left", fill="x", expand=True)

        # Quick independent door open button
        self.door_btn = ctk.CTkButton(
            self.hdr,
            text="Открыть",
            image=self.icons.get("lock_closed", 12, "#ffffff"),
            compound="left",
            width=78,
            height=24,
            corner_radius=6,
            fg_color=C_DOOR,
            hover_color=C_DOOR_HOVER,
            text_color="#ffffff",
            font=(FONT_FAMILY, 10, "bold"),
            command=self._handle_open,
        )
        self.door_btn.pack(side="right", padx=(4, 6), pady=5)

        # Independent mute button
        self.mute_btn = ctk.CTkButton(
            self.hdr,
            text="",
            image=self.icons.get("volume_off", 13, C_TEXT_MUTED),
            width=26,
            height=24,
            corner_radius=6,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            command=self.toggle_mute,
        )
        self.mute_btn.pack(side="right", padx=2, pady=5)
        HoverTooltip(self.mute_btn, "Звук этой камеры")

        # Click header to focus this camera (switches archive timeline & sidebar to it!)
        for w in (self.hdr, self.dot, self.title_lbl):
            w.bind("<Button-1>", lambda _e: self.on_focus(self.acc_id))

        # Native VLC video surface
        self.surface = tk.Frame(self, bg="#050608", highlightthickness=0, bd=0)
        self.surface.pack(side="top", fill="both", expand=True, padx=1, pady=1)

        self.update_idletasks()
        self.player.set_hwnd(self.surface.winfo_id())
        self.start_live()

    def start_live(self) -> None:
        if not self.running:
            return
        self.dot.configure(text_color=C_AMBER)

        def _worker():
            url, _ = self.api.get_stream_url(timestamp=None, light_stream=self.light_stream, speed=-1.0)
            if not self.running or not url:
                if self.running:
                    self.after(0, lambda: self.dot.configure(text_color=C_DOOR) if (self.running and self.dot.winfo_exists()) else None)
                return
            try:
                media = self.vlc_instance.media_new(url)
                self.player.set_media(media)
                self.player.play()
                self.player.audio_set_mute(self.is_muted)
                self.player.audio_set_volume(80)
                if self.running:
                    self.after(0, lambda: self.dot.configure(text_color=C_LIVE) if (self.running and self.dot.winfo_exists()) else None)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def toggle_mute(self) -> None:
        self.is_muted = not self.is_muted
        try:
            self.player.audio_set_mute(self.is_muted)
        except Exception:
            pass
        self.mute_btn.configure(
            image=self.icons.get("volume_off" if self.is_muted else "volume_on", 13, C_TEXT_MUTED if self.is_muted else C_TEXT)
        )

    def _handle_open(self) -> None:
        self.door_btn.configure(text="...", fg_color=C_SUCCESS)
        self.on_open_door(self.acc_id)
        self.after(2500, self._reset_door_btn)

    def _reset_door_btn(self) -> None:
        if self.running and self.door_btn.winfo_exists():
            self.door_btn.configure(text="Открыть", fg_color=C_DOOR)

    def set_ringing(self, ringing: bool) -> None:
        if self.winfo_exists():
            self.configure(border_color=C_DOOR if ringing else C_BORDER, border_width=2 if ringing else 1)

    def stop_and_destroy(self) -> None:
        self.running = False
        try:
            self.player.stop()
            self.player.release()
        except Exception:
            pass
        try:
            self.destroy()
        except Exception:
            pass


class ArchiveTimeline(tk.Canvas):
    """Interactive 72-hour archive scrubber with YouTube-style hover frame preview."""

    def __init__(
        self,
        master,
        on_seek: Callable[[Optional[int]], None],
        on_request_preview: Callable[[int, Callable[[int, Optional[bytes]], None]], None],
        **kwargs,
    ):
        super().__init__(
            master, height=48, bg=C_SURFACE, highlightthickness=0, bd=0, cursor="hand2", **kwargs
        )
        self.on_seek = on_seek
        self.on_request_preview = on_request_preview
        self.window_seconds = 6 * 3600
        self.max_quota = 72 * 3600
        self.is_live = True
        self.playhead_ts = int(time.time())
        self.call_events: List[CallEvent] = []
        self.cam_events: List[CameraEvent] = []

        self._hover_x: Optional[int] = None
        self._dragging = False
        self._drag_ts: Optional[int] = None
        self._pad_x = 14

        self._preview_win: Optional[tk.Toplevel] = None
        self._preview_img_lbl: Optional[tk.Label] = None
        self._preview_ts_lbl: Optional[tk.Label] = None
        self._preview_photo: Optional[ImageTk.PhotoImage] = None
        self._preview_after_id: Optional[str] = None
        self._preview_req_bucket: Optional[int] = None
        self._preview_cache: OrderedDict[int, ImageTk.PhotoImage] = OrderedDict()
        self._preview_placeholder = self._make_preview_placeholder()
        self._last_cfg_size: Tuple[int, int] = (0, 0)

        self.bind("<Configure>", self._on_configure)
        self.bind("<Motion>", self._on_motion)
        self.bind("<Leave>", self._on_leave)
        self.bind("<Button-1>", self._on_press)
        self.bind("<B1-Motion>", self._on_drag)
        self.bind("<ButtonRelease-1>", self._on_release)

    def clear_preview_cache(self) -> None:
        self._preview_cache.clear()
        self._preview_req_bucket = None

    def _on_configure(self, event) -> None:
        sz = (event.width, event.height)
        if sz != self._last_cfg_size:
            self._last_cfg_size = sz
            self.redraw()

    def _make_preview_placeholder(self) -> ImageTk.PhotoImage:
        img = Image.new("RGB", (176, 100), (14, 18, 28))
        d = ImageDraw.Draw(img)
        d.text((54, 43), "Загрузка...", fill=(100, 116, 139))
        return ImageTk.PhotoImage(img)

    def set_window_hours(self, hours: int) -> None:
        self.window_seconds = min(hours * 3600, self.max_quota)
        self.redraw()

    def set_events(self, calls: List[CallEvent], cam_events: List[CameraEvent]) -> None:
        self.call_events = calls
        self.cam_events = cam_events
        self.redraw()

    def set_state(self, is_live: bool, playhead_ts: int) -> None:
        self.is_live = is_live
        self.playhead_ts = playhead_ts
        if not self._dragging:
            self.redraw()

    def hide_preview(self) -> None:
        if self._preview_after_id:
            try:
                self.after_cancel(self._preview_after_id)
            except Exception:
                pass
            self._preview_after_id = None
        self._preview_req_bucket = None
        if self._preview_win:
            try:
                self._preview_win.withdraw()
            except Exception:
                pass

    def _ensure_preview_win(self) -> None:
        if self._preview_win and self._preview_win.winfo_exists():
            return
        win = tk.Toplevel(self)
        win.wm_overrideredirect(True)
        win.attributes("-topmost", True)
        win.configure(bg=C_ARCHIVE)

        inner = tk.Frame(win, bg="#0d111a", padx=4, pady=4)
        inner.pack(padx=1, pady=1)

        img_lbl = tk.Label(inner, image=self._preview_placeholder, bg="#050608", bd=0)
        img_lbl.pack()

        ts_lbl = tk.Label(inner, text="", bg="#0d111a", fg=C_TEXT, font=(FONT_FAMILY, 9, "bold"), pady=3)
        ts_lbl.pack(fill="x")

        self._preview_win = win
        self._preview_img_lbl = img_lbl
        self._preview_ts_lbl = ts_lbl

    def _update_preview_popup(self, canvas_x: int, ts: int) -> None:
        self._ensure_preview_win()
        if not self._preview_win or not self._preview_ts_lbl or not self._preview_img_lbl:
            return

        dt = datetime.datetime.fromtimestamp(ts)
        self._preview_ts_lbl.configure(text=f"{dt.day} {RU_MONTHS[dt.month]} • {dt.strftime('%H:%M:%S')}")

        pw, ph = 186, 134
        root_x = self.winfo_rootx() + canvas_x - pw // 2
        root_y = self.winfo_rooty() - ph - 8
        sw = self.winfo_screenwidth()
        root_x = max(10, min(sw - pw - 10, root_x))
        root_y = max(10, root_y)

        self._preview_win.wm_geometry(f"+{root_x}+{root_y}")
        self._preview_win.deiconify()

        bucket = (ts // 20) * 20
        if bucket in self._preview_cache:
            self._preview_cache.move_to_end(bucket)
            self._preview_photo = self._preview_cache[bucket]
            self._preview_img_lbl.configure(image=self._preview_photo)
            return

        if bucket == self._preview_req_bucket:
            return
        self._preview_req_bucket = bucket

        if self._preview_after_id:
            try:
                self.after_cancel(self._preview_after_id)
            except Exception:
                pass
        self._preview_after_id = self.after(150, lambda b=bucket: self._trigger_preview_fetch(b))

    def _trigger_preview_fetch(self, bucket: int) -> None:
        self._preview_after_id = None
        if self._hover_x is None:
            return
        self.on_request_preview(bucket, self._on_preview_loaded)

    def _on_preview_loaded(self, bucket: int, jpeg_bytes: Optional[bytes]) -> None:
        if not jpeg_bytes:
            return
        try:
            pil = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB")
            pil = ImageOps.fit(pil, (176, 100), method=Image.Resampling.LANCZOS)
            photo = ImageTk.PhotoImage(pil)
        except Exception:
            return

        self._preview_cache[bucket] = photo
        while len(self._preview_cache) > 60:
            self._preview_cache.popitem(last=False)

        if self._hover_x is not None and self._preview_req_bucket == bucket and self._preview_img_lbl:
            self._preview_photo = photo
            self._preview_img_lbl.configure(image=photo)

    def _bounds(self) -> Tuple[int, int, int, int]:
        now = int(time.time())
        w = max(self.winfo_width(), 200)
        return now - self.window_seconds, now, self._pad_x, w - self._pad_x

    def _x_to_ts(self, x: int) -> int:
        start_ts, end_ts, x0, x1 = self._bounds()
        frac = max(0.0, min(1.0, (x - x0) / max(1, (x1 - x0))))
        return int(start_ts + frac * (end_ts - start_ts))

    def _ts_to_x(self, ts: int) -> float:
        start_ts, end_ts, x0, x1 = self._bounds()
        frac = (ts - start_ts) / max(1, (end_ts - start_ts))
        return x0 + frac * (x1 - x0)

    def _on_motion(self, event) -> None:
        self._hover_x = event.x
        _, _, x0, x1 = self._bounds()
        if x0 <= event.x <= x1:
            self._update_preview_popup(event.x, self._x_to_ts(event.x))
        else:
            self.hide_preview()
        self.redraw()

    def _on_leave(self, _event) -> None:
        self._hover_x = None
        if not self._dragging:
            self.hide_preview()
            self.redraw()

    def _on_press(self, event) -> None:
        self._dragging = True
        self._hover_x = event.x
        self._drag_ts = self._x_to_ts(event.x)
        self._update_preview_popup(event.x, self._drag_ts)
        self.redraw()

    def _on_drag(self, event) -> None:
        if not self._dragging:
            return
        self._hover_x = event.x
        self._drag_ts = self._x_to_ts(event.x)
        self._update_preview_popup(event.x, self._drag_ts)
        self.redraw()

    def _on_release(self, event) -> None:
        if not self._dragging:
            return
        self._dragging = False
        ts = self._x_to_ts(event.x)
        self._drag_ts = None
        self.hide_preview()
        now = int(time.time())
        if now - ts <= 25:
            self.on_seek(None)
        else:
            self.on_seek(ts)
        self.redraw()

    def redraw(self) -> None:
        self.delete("all")
        w = self.winfo_width()
        h = self.winfo_height()
        if w < 40 or h < 20:
            return

        start_ts, end_ts, x0, x1 = self._bounds()
        track_y0 = 22
        track_y1 = 36

        self.create_rectangle(x0, track_y0, x1, track_y1, fill=C_TRACK, outline=C_BORDER, width=1)

        for ce in self.cam_events:
            ce_start = ce.timestamp
            ce_end = ce.timestamp + max(ce.duration, 15)
            if ce_end < start_ts or ce_start > end_ts:
                continue
            rx0 = max(x0 + 1, self._ts_to_x(ce_start))
            rx1 = min(x1 - 1, self._ts_to_x(ce_end))
            if rx1 - rx0 < 2:
                rx1 = min(x1 - 1, rx0 + 2)
            self.create_rectangle(rx0, track_y0 + 2, rx1, track_y1 - 2, fill="#1b355c", outline="")

        num_ticks = max(4, min(10, (x1 - x0) // 95))
        show_date = self.window_seconds > 24 * 3600
        for i in range(num_ticks + 1):
            frac = i / num_ticks
            tx = x0 + frac * (x1 - x0)
            tts = int(start_ts + frac * (end_ts - start_ts))
            self.create_line(tx, track_y1, tx, track_y1 + 4, fill=C_BORDER, width=1)
            label = "LIVE" if i == num_ticks else fmt_short_time(tts, show_date=show_date)
            anchor = "w" if i == 0 else ("e" if i == num_ticks else "center")
            color = C_LIVE if i == num_ticks else C_TEXT_MUTED
            self.create_text(
                tx, 10, text=label, fill=color, font=(FONT_FAMILY, 8, "bold" if i == num_ticks else "normal"), anchor=anchor
            )

        for ev in self.call_events:
            if not ev.is_call or ev.timestamp < start_ts or ev.timestamp > end_ts:
                continue
            ex = self._ts_to_x(ev.timestamp)
            col = C_DOOR if ev.is_missed else C_SUCCESS
            self.create_rectangle(ex - 1.5, track_y0 - 2, ex + 1.5, track_y1 + 2, fill=col, outline="")

        active_ts = self._drag_ts if self._dragging and self._drag_ts is not None else (end_ts if self.is_live else self.playhead_ts)
        if start_ts <= active_ts <= end_ts + 5:
            px = min(x1, max(x0, self._ts_to_x(active_ts)))
            head_col = C_LIVE if (self.is_live and not self._dragging) else C_ARCHIVE
            self.create_line(px, track_y0 - 4, px, track_y1 + 4, fill=head_col, width=2)
            self.create_polygon(px - 5, track_y0 - 7, px + 5, track_y0 - 7, px, track_y0 - 1, fill=head_col, outline="")

        if self._hover_x is not None and x0 <= self._hover_x <= x1:
            self.create_line(self._hover_x, track_y0 - 3, self._hover_x, track_y1 + 3, fill="#e2e8f0", width=1, dash=(2, 2))


class VmemVideoRenderer:
    """Lock-free triple-buffered libVLC vmem decoder (RV32 -> PIL) for zero-flicker 60fps zoom & pan."""

    FMT_CB_TYPE = ctypes.CFUNCTYPE(
        ctypes.c_uint,
        ctypes.POINTER(ctypes.c_void_p),
        ctypes.POINTER(ctypes.c_char),
        ctypes.POINTER(ctypes.c_uint),
        ctypes.POINTER(ctypes.c_uint),
        ctypes.POINTER(ctypes.c_uint),
        ctypes.POINTER(ctypes.c_uint),
    )

    def __init__(self, player: vlc.MediaPlayer):
        self.player = player
        self._lock = threading.Lock()
        self._bufs: List[Any] = []
        self._ptrs: List[int] = []
        self._buf_w = 0
        self._buf_h = 0
        self._vis_w = 0
        self._vis_h = 0
        self._vis_resolved = False
        self._vlc_idx = 0
        self._latest_idx = -1
        self._read_idx = -1
        self._frame_seq = 0
        self._detaching = False
        self.frame_event = threading.Event()

        # Keep strong references to ctypes callbacks for the lifetime of the player
        self._cb_fmt = self.FMT_CB_TYPE(self._on_format)
        self._cb_lock = vlc.CallbackDecorators.VideoLockCb(self._on_lock)
        self._cb_unlock = vlc.CallbackDecorators.VideoUnlockCb(self._on_unlock)
        self._cb_display = vlc.CallbackDecorators.VideoDisplayCb(self._on_display)

        self._attach()

    def _attach(self) -> None:
        attached_dynamic = False
        try:
            lib = getattr(vlc, "dll", None)
            if lib is not None and hasattr(lib, "libvlc_video_set_format_callbacks"):
                fn = lib.libvlc_video_set_format_callbacks
                fn.argtypes = [ctypes.c_void_p, self.FMT_CB_TYPE, ctypes.c_void_p]
                fn.restype = None
                fn(self.player, self._cb_fmt, None)
                attached_dynamic = True
        except Exception:
            attached_dynamic = False

        if not attached_dynamic:
            # Safe static fallback (1280x720 RV32) if libvlc dll symbol isn't exposed directly
            self._allocate_buffers(1280, 720)
            self.player.video_set_format("RV32", 1280, 720, 1280 * 4)

        self.player.video_set_callbacks(self._cb_lock, self._cb_unlock, self._cb_display, None)

    def _allocate_buffers(self, w: int, h: int) -> None:
        size = w * 4 * h
        bufs = [(ctypes.c_ubyte * size)() for _ in range(3)]
        ptrs = [ctypes.addressof(b) for b in bufs]
        with self._lock:
            self._bufs = bufs
            self._ptrs = ptrs
            self._buf_w = w
            self._buf_h = h
            self._vis_w = w
            self._vis_h = 1080 if (w == 1920 and 1080 < h <= 1096) else h
            self._vis_resolved = False
            self._vlc_idx = 0
            self._latest_idx = -1
            self._read_idx = -1

    def _on_format(self, _opaque, chroma, width, height, pitches, lines) -> int:
        if self._detaching:
            return 0
        w = int(width.contents.value) if width else 0
        h = int(height.contents.value) if height else 0
        if w <= 0 or h <= 0:
            w, h = 1280, 720
        chroma[0] = b"R"
        chroma[1] = b"V"
        chroma[2] = b"3"
        chroma[3] = b"2"
        pitch = w * 4
        pitches.contents.value = pitch
        lines.contents.value = h
        self._allocate_buffers(w, h)
        return 1

    def _on_lock(self, _opaque, planes):
        with self._lock:
            if not self._ptrs:
                return None
            # Always supply a valid writable plane pointer even while detaching so libVLC never segfaults!
            if self._detaching:
                planes[0] = self._ptrs[0]
                return None
            # Pick a buffer index that is neither the latest completed frame nor currently read by UI
            chosen = 0
            for idx in (0, 1, 2):
                if idx != self._latest_idx and idx != self._read_idx:
                    chosen = idx
                    break
            self._vlc_idx = chosen
            planes[0] = self._ptrs[chosen]
        return None

    def _on_unlock(self, _opaque, _picture, _planes) -> None:
        if self._detaching:
            return
        with self._lock:
            if not self._bufs:
                return
            self._latest_idx = self._vlc_idx
            self._frame_seq += 1
        self.frame_event.set()

    def _on_display(self, _opaque, _picture) -> None:
        pass

    def get_frame_seq(self) -> int:
        return self._frame_seq

    def acquire_latest_frame(self) -> Optional[Tuple[int, int, int, int, int, Any]]:
        """Acquire a tear-free reference to the newest decoded RV32 frame. Pair with release_read()."""
        with self._lock:
            if self._latest_idx < 0 or self._latest_idx >= len(self._bufs):
                return None
            idx = self._latest_idx
            self._read_idx = idx
            seq = self._frame_seq
            bw = self._buf_w
            bh = self._buf_h
            vw = self._vis_w
            vh = self._vis_h
            resolved = self._vis_resolved
            buf_ref = self._bufs[idx]

        # Resolve visible stream dimensions ONCE per format change (verify dims match current buffer!)
        if not resolved:
            try:
                sz = self.player.video_get_size(0)
                if sz and sz[0] > 0 and sz[1] > 0 and sz[0] <= bw and sz[1] <= bh:
                    vw, vh = int(sz[0]), int(sz[1])
                    with self._lock:
                        if self._buf_w == bw and self._buf_h == bh:
                            self._vis_w, self._vis_h = vw, vh
                            self._vis_resolved = True
            except Exception:
                pass
        return seq, bw, bh, vw, vh, buf_ref

    def release_read(self) -> None:
        with self._lock:
            self._read_idx = -1

    def get_latest_pil_image(self) -> Optional[Image.Image]:
        """Return a standalone RGB PIL.Image copy of the current full-resolution video frame."""
        frame = self.acquire_latest_frame()
        if frame is None:
            return None
        try:
            _seq, bw, bh, vw, vh, buf_ref = frame
            img = Image.frombuffer("RGB", (bw, bh), buf_ref, "raw", "BGRX", 0, 1)
            if vw != bw or vh != bh:
                return img.crop((0, 0, vw, vh))
            return img.copy()
        except Exception:
            return None
        finally:
            self.release_read()

    def reset_frame_state(self) -> None:
        with self._lock:
            self._latest_idx = -1

    def detach(self) -> None:
        self._detaching = True


class ZoomMinimapPanel(ctk.CTkFrame):
    """Embedded bottom-right HUD with live miniature video preview (drag to pan) and zoom slider (1x-5x)."""

    MAP_W = 192
    MAP_H = 108

    def __init__(
        self,
        parent: tk.Misc,
        on_zoom_change: Callable[[float], None],
        on_pan_change: Callable[[float, float], None],
        on_reset: Callable[[], None],
    ):
        super().__init__(
            parent,
            fg_color=C_SURFACE,
            corner_radius=10,
            border_width=1,
            border_color=C_ARCHIVE,
        )
        self._on_zoom = on_zoom_change
        self._on_pan = on_pan_change
        self._on_reset = on_reset

        self._photo_ref: Optional[ImageTk.PhotoImage] = None
        self._bg_item: Optional[int] = None
        self._rect_item: Optional[int] = None
        self._dot_item: Optional[int] = None
        self._visible = False
        self._zoom = 1.0
        self._pan_x = 0.5
        self._pan_y = 0.5
        self._last_badge_text = "1.0x"
        self._suppress_slider = False

        hdr = ctk.CTkFrame(self, fg_color="transparent")
        hdr.pack(fill="x", padx=8, pady=(6, 4))
        ctk.CTkLabel(hdr, text="Зум и область", font=(FONT_FAMILY, 10, "bold"), text_color=C_TEXT_SUB).pack(side="left")
        self._badge = ctk.CTkLabel(
            hdr, text="1.0x", fg_color=C_ARCHIVE_BG, text_color=C_ACCENT_TEXT,
            corner_radius=6, font=("Consolas", 10, "bold"), padx=6, pady=1,
        )
        self._badge.pack(side="right")

        self._canvas = tk.Canvas(
            self, width=self.MAP_W, height=self.MAP_H, bg="#050608",
            highlightthickness=1, highlightbackground=C_BORDER, cursor="fleur",
        )
        self._canvas.pack(padx=8, pady=(0, 6))
        self._canvas.bind("<ButtonPress-1>", self._on_map_drag)
        self._canvas.bind("<B1-Motion>", self._on_map_drag)
        self._canvas.bind("<Double-Button-1>", lambda _e: self._on_reset())

        ctrl = ctk.CTkFrame(self, fg_color="transparent")
        ctrl.pack(fill="x", padx=8, pady=(0, 8))

        self._slider = ctk.CTkSlider(
            ctrl, from_=1.0, to=5.0, number_of_steps=80, height=14,
            fg_color="#252d40", progress_color=C_ARCHIVE, button_color="#93c5fd",
            button_hover_color="#ffffff", command=self._handle_slider,
        )
        self._slider.set(1.0)
        self._slider.pack(side="left", fill="x", expand=True, padx=(0, 6))

        ctk.CTkButton(
            ctrl, text="1:1", width=34, height=24, corner_radius=6,
            fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 10, "bold"), command=self._on_reset,
        ).pack(side="right")

    def _handle_slider(self, val: float) -> None:
        if self._suppress_slider:
            return
        self._on_zoom(round(float(val), 2))

    def _on_map_drag(self, event) -> None:
        px = max(0.0, min(1.0, event.x / float(self.MAP_W)))
        py = max(0.0, min(1.0, event.y / float(self.MAP_H)))
        self._pan_x = px
        self._pan_y = py
        self._redraw_viewport_rect()
        self._on_pan(px, py)

    def update_live_frame(self, pil_thumb: Image.Image) -> None:
        """Update the minimap background in-place using PhotoImage.paste (zero allocation churn)."""
        if not self._visible:
            return
        try:
            if self._photo_ref is None:
                self._photo_ref = ImageTk.PhotoImage(pil_thumb)
                self._bg_item = self._canvas.create_image(0, 0, anchor="nw", image=self._photo_ref)
                self._canvas.tag_lower(self._bg_item)
            else:
                self._photo_ref.paste(pil_thumb)
        except Exception:
            pass

    def _redraw_viewport_rect(self) -> None:
        rw = self.MAP_W / max(1.0, self._zoom)
        rh = self.MAP_H / max(1.0, self._zoom)
        cx = max(rw / 2.0, min(self.MAP_W - rw / 2.0, self._pan_x * self.MAP_W))
        cy = max(rh / 2.0, min(self.MAP_H - rh / 2.0, self._pan_y * self.MAP_H))
        x1, y1, x2, y2 = cx - rw / 2.0, cy - rh / 2.0, cx + rw / 2.0, cy + rh / 2.0
        if self._rect_item is None:
            self._rect_item = self._canvas.create_rectangle(x1, y1, x2, y2, outline=C_ARCHIVE, width=2)
            self._dot_item = self._canvas.create_oval(cx - 2, cy - 2, cx + 2, cy + 2, fill="#93c5fd", outline="")
        else:
            self._canvas.coords(self._rect_item, x1, y1, x2, y2)
            self._canvas.coords(self._dot_item, cx - 2, cy - 2, cx + 2, cy + 2)
            self._canvas.tag_raise(self._rect_item)
            self._canvas.tag_raise(self._dot_item)

    def show_state(self, zoom: float, pan_x: float, pan_y: float) -> None:
        self._zoom = max(1.0, min(5.0, zoom))
        self._pan_x = max(0.0, min(1.0, pan_x))
        self._pan_y = max(0.0, min(1.0, pan_y))
        if self._zoom <= 1.01:
            self.hide()
            return
        self._suppress_slider = True
        self._slider.set(self._zoom)
        self._suppress_slider = False
        badge_txt = f"{self._zoom:.1f}x"
        if badge_txt != self._last_badge_text:
            self._last_badge_text = badge_txt
            self._badge.configure(text=badge_txt)
        self._redraw_viewport_rect()
        if not self._visible:
            self._visible = True
            self.place(relx=1.0, rely=1.0, x=-12, y=-12, anchor="se")
            self.lift()

    def hide(self) -> None:
        if self._visible:
            self._visible = False
            self.place_forget()


class IntercomProApp:
    def __init__(self, root: ctk.CTk, start_in_tray: bool = False):
        self.root = root
        self.script_path = (
            os.path.abspath(sys.executable)
            if getattr(sys, "frozen", False)
            else os.path.abspath(__file__)
        )
        self.cfg = load_config()
        self.icons = IconPack()

        # Multi-account API & instant SIP listener registries
        self.account_apis: Dict[str, DomruAPI] = {}
        self._sip_lock = threading.RLock()
        self._sip_retry_after_id: Optional[str] = None
        self._sip_retry_backoff = 15000
        self._sip_reprovisioning: set = set()
        self.sip_listeners: Dict[str, DomruSipListener] = {}
        self.sip_online: Dict[str, bool] = {}
        self._last_sip_ring_ts: Dict[str, float] = {}
        self.active_account: Dict[str, Any] = get_active_account(self.cfg)
        self._rebuild_api_registry()
        try:
            _tz_off = int(self.active_account.get("timezone_offset") or 10800)
        except (TypeError, ValueError):
            _tz_off = 10800
        self.device_info = DeviceInfo(timezone_offset=_tz_off)

        # Directories
        self.base_dir = os.path.dirname(self.script_path)
        self.captures_dir = os.path.join(self.base_dir, "captures")
        self.shots_dir = os.path.join(self.captures_dir, "screenshots")
        self.videos_dir = os.path.join(self.captures_dir, "videos")
        self.thumb_cache_dir = os.path.join(self.captures_dir, ".thumb_cache")
        for d in (self.shots_dir, self.videos_dir, self.thumb_cache_dir):
            os.makedirs(d, exist_ok=True)

        # App state
        self.running = True
        self.is_sleeping = False
        self._initial_layout_applied = False
        self._rec_starting = False
        self.view_mode = str(self.cfg.get("view_mode") or "single")  # single | grid
        self.is_live = True
        self.archive_ts = int(time.time())
        self.archive_speed = 1.0
        self.video_zoom = 1.0
        self.zoom_pan_x = 0.5
        self.zoom_pan_y = 0.5
        self._target_zoom = 1.0
        self._target_pan_x = 0.5
        self._target_pan_y = 0.5
        self._last_anim_ts = time.monotonic()
        self._last_vzoom_lbl = "1x"
        self._vid_photo_ref: Optional[ImageTk.PhotoImage] = None
        self._vid_photo_size: Tuple[int, int] = (0, 0)
        self._vid_canvas_item: Optional[int] = None
        self._vid_canvas_center: Tuple[int, int] = (0, 0)
        self._vid_canvas_size: Tuple[int, int] = (0, 0)
        self._vid_last_seq = -1
        self._vid_dirty = True
        self._last_render_ts = 0.0
        self._vid_disp_rect: Tuple[int, int, int, int] = (0, 0, 1, 1)  # (ox, oy, disp_w, disp_h)
        self._last_minimap_frame_ts = 0.0
        self._vid_drag_origin: Optional[Tuple[int, int, float, float]] = None
        self._win_last_pos: Tuple[int, int] = (-9999, -9999)
        self._win_dragging_until: float = 0.0
        self._ready_frame_lock = threading.Lock()
        self._ready_frame: Optional[Tuple[int, int, int, int, int, Image.Image, Optional[Image.Image]]] = None
        self.light_stream = bool(self.cfg.get("light_stream", False))
        self.is_muted = False
        self.volume = int(self.cfg.get("default_volume", 85))
        self.is_paused = False
        self.is_fullscreen = False
        self.is_topmost = False
        self.is_pip = False
        self.sidebar_visible = True
        self.saved_geometry = "1280x750"
        self._tray_toast_shown = False

        # Multi-camera tiles
        self.extra_tiles: List[SecondaryCameraTile] = []
        self._add_slot_card: Optional[ctk.CTkFrame] = None

        # Door safety, ringing & Courier Mode
        self.door_busy = False
        self._confirm_until: Optional[float] = None
        self.courier_until: Optional[float] = None
        self.ringing_account_id: Optional[str] = None

        # Recording & clip export
        self.rec_process: Optional[subprocess.Popen] = None
        self.rec_start_time: Optional[float] = None
        self.rec_output_path: Optional[str] = None
        self.current_rtsp_url: Optional[str] = None
        self._exporting_clips: set[int] = set()

        # Stream sync
        self.stream_lock = threading.Lock()
        self.stream_gen = 0
        self.last_stream_connected = False

        # Events & thumbnails
        self.call_events: List[CallEvent] = []
        self.cam_events: List[CameraEvent] = []
        self.active_filter = "all"
        self.visible_limit = 20
        self.last_seen_by_account: Dict[str, str] = {}
        self.thumb_executor = ThreadPoolExecutor(max_workers=4)
        self.preview_executor = ThreadPoolExecutor(max_workers=2)
        self._thumb_refs: List[Any] = []
        self._placeholder_thumb = make_placeholder_thumbnail()
        self._placeholder_tk = ImageTk.PhotoImage(self._placeholder_thumb._light_image)

        self._toast_after_id: Optional[str] = None
        self._pulse_phase = False

        # Window setup
        self.root.title("Дом.ру Интерком • Pro")
        self.root.configure(fg_color=C_VOID)
        self.root.geometry(self.saved_geometry)
        self.root.minsize(700, 470)
        ico_path = os.path.join(self.captures_dir, ".app_icon.ico")
        ensure_ico_file(ico_path)
        try:
            if sys.platform == "win32":
                self.root.iconbitmap(default=ico_path)
            else:
                self._app_icon = create_app_icon_photo()
                self.root.iconphoto(True, self._app_icon)
        except Exception:
            pass
        self.root.after(20, self._apply_native_window_chrome)

        # VLC Engine (vmem triple-buffered renderer for primary canvas — zero D3D11 swapchain flicker!)
        self.vlc_instance = vlc.Instance(
            "--network-caching=320",
            "--rtsp-tcp",
            "--quiet",
            "--no-video-title-show",
            "--no-snapshot-preview",
            "--no-osd",
        )
        self.player = self.vlc_instance.media_player_new()
        self.video_renderer = VmemVideoRenderer(self.player)

        # Build UI & Hotkeys
        self._build_ui()
        self._bind_hotkeys()
        self.root.bind_all("<Control-MouseWheel>", self._on_ctrl_wheel_zoom)
        self.root.bind("<Configure>", self._on_root_configure)

        self.root.update_idletasks()
        threading.Thread(target=self._video_composer_worker, daemon=True).start()
        self.root.after(16, self._video_render_loop)

        # Single-instance wake listener (clicking pinned taskbar icon wakes tray/hidden window!)
        self.instance_guard: Optional[SingleInstanceGuard] = None

        # Start Windows System Tray
        self.tray = SystemTrayController(
            ico_path=ico_path,
            tooltip="Дом.ру Интерком Pro",
            on_show=lambda: self.root.after(0, self.restore_from_tray),
            on_open_door=lambda: self.root.after(0, self.on_open_door),
            on_toggle_courier=lambda: self.root.after(0, self.toggle_courier_mode),
            on_quit=lambda: self.root.after(0, self.quit_app),
        )
        self.tray.start()

        # Background monitors
        threading.Thread(target=self._stream_watchdog_loop, daemon=True).start()
        threading.Thread(target=self._event_monitor_loop, daemon=True).start()
        if self.cfg.get("check_updates_on_start", True):
            self.root.after(4500, self._check_updates_silent_async)
        self._tick_ui()

        if not is_config_ready(self.cfg):
            self._set_status_pill("error", "ТРЕБУЕТСЯ НАСТРОЙКА")
            if start_in_tray:
                self.minimize_to_tray(silent=True)
            else:
                self.root.after(20, lambda: self._reveal_main_window_on_start(open_cfg=True))
        else:
            self._refresh_account_switcher_ui()
            threading.Thread(target=self._bootstrap_active_account, daemon=True).start()
            threading.Thread(target=self._start_sip_listeners, daemon=True).start()
            if start_in_tray:
                self.minimize_to_tray(silent=True)
            else:
                self.root.after(20, lambda: self._reveal_main_window_on_start(open_cfg=False))

    def _reveal_main_window_on_start(self, open_cfg: bool = False) -> None:
        """Reliably show and focus window inside mainloop so Windows never leaves it hidden."""
        self._initial_layout_applied = True
        self._apply_view_mode_layout()
        self.root.update_idletasks()
        self.root.deiconify()
        try:
            self.root.state("normal")
        except Exception:
            pass
        self.root.lift()
        self.root.focus_force()
        try:
            self.root.attributes("-topmost", True)
            self.root.after(150, lambda: self.root.attributes("-topmost", self.is_topmost))
        except Exception:
            pass
        self._apply_native_window_chrome()
        if open_cfg:
            self.root.after(180, self.open_settings)
        else:
            self.switch_to_live()
            self._schedule_feedback_prompt_if_needed()

    @property
    def api(self) -> DomruAPI:
        acc_id = str(self.active_account.get("id") or "acc_1")
        if acc_id not in self.account_apis:
            self.account_apis[acc_id] = DomruAPI(self.active_account)
        return self.account_apis[acc_id]

    def _apply_native_window_chrome(self) -> None:
        apply_windows_dark_chrome(self.root)
        if sys.platform == "win32":
            try:
                import ctypes
                hwnd = ctypes.windll.user32.GetParent(self.root.winfo_id()) or self.root.winfo_id()
                exe_path = os.path.join(self.base_dir, "DomruIntercomPro-Windows.exe")
                if not os.path.exists(exe_path):
                    exe_path = os.path.join(self.base_dir, "DomruIntercom.exe")
                ico_path = os.path.join(self.captures_dir, ".app_icon.ico")
                if getattr(sys, "frozen", False):
                    cmd = f'"{sys.executable}"'
                    icon_res = f"{sys.executable},0"
                elif os.path.exists(exe_path):
                    cmd = f'"{exe_path}"'
                    icon_res = f"{exe_path},0"
                else:
                    pyw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
                    runner = pyw if os.path.exists(pyw) else sys.executable
                    cmd = f'"{runner}" "{self.script_path}"'
                    icon_res = ico_path
                apply_window_taskbar_identity(hwnd, cmd, icon_res, "Дом.ру Интерком Pro")
            except Exception:
                pass

    def _rebuild_api_registry(self) -> None:
        self.account_apis.clear()
        for acc in self.cfg.get("accounts") or []:
            self.account_apis[str(acc["id"])] = DomruAPI(acc)
        self.active_account = get_active_account(self.cfg)
        if not is_account_ready(self.active_account):
            ready = get_ready_accounts(self.cfg)
            if ready:
                self.active_account = ready[0]
                self.cfg["active_account_id"] = self.active_account["id"]

    # ------------------------------------------------------------------ UI BUILD
    def _build_ui(self) -> None:
        # 1. Top Header Bar
        self.header = ctk.CTkFrame(self.root, fg_color=C_SURFACE, corner_radius=0, height=54)
        self.header.pack(side="top", fill="x")
        self.header.pack_propagate(False)

        hdr_left = ctk.CTkFrame(self.header, fg_color="transparent")
        hdr_left.pack(side="left", padx=14, fill="y")

        ctk.CTkLabel(hdr_left, text="", image=self.icons.get("dot", 12, C_DOOR), width=14).pack(
            side="left", padx=(0, 8)
        )

        title_box = ctk.CTkFrame(hdr_left, fg_color="transparent")
        title_box.pack(side="left", pady=6)

        self.title_label = ctk.CTkLabel(
            title_box, text="Домофон Дом.ру", font=(FONT_FAMILY, 14, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.title_label.pack(anchor="w")

        self.subtitle_label = ctk.CTkLabel(
            title_box, text="Умный подъезд • Архив 72ч", font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w"
        )
        self.subtitle_label.pack(anchor="w")

        # Account Switcher Dropdown (shown cleanly when 2+ accounts exist)
        self.acc_switcher = ctk.CTkOptionMenu(
            hdr_left,
            values=["Камера 1"],
            width=150,
            height=28,
            corner_radius=8,
            fg_color=C_CARD,
            button_color=C_CARD_HOVER,
            button_hover_color="#2a344c",
            dropdown_fg_color=C_SURFACE,
            text_color=C_TEXT,
            font=(FONT_FAMILY, 11, "bold"),
            command=self._on_header_account_select,
        )

        # Status badge pill
        self.status_pill = ctk.CTkFrame(
            hdr_left, fg_color=C_AMBER_BG, corner_radius=999, border_width=1, border_color="#4a3512", height=26
        )
        self.status_pill.pack(side="left", padx=(14, 0))

        self.status_dot = ctk.CTkLabel(
            self.status_pill, text="●", font=(FONT_FAMILY, 10, "bold"), text_color=C_AMBER
        )
        self.status_dot.pack(side="left", padx=(10, 4), pady=2)

        self.status_pill_text = ctk.CTkLabel(
            self.status_pill, text="ПОДКЛЮЧЕНИЕ...", font=(FONT_FAMILY, 11, "bold"), text_color=C_AMBER
        )
        self.status_pill_text.pack(side="left", padx=(0, 10), pady=2)

        # Header Right Controls
        hdr_right = ctk.CTkFrame(self.header, fg_color="transparent")
        hdr_right.pack(side="right", padx=12, fill="y")

        self.sidebar_btn = ctk.CTkButton(
            hdr_right,
            text="События",
            image=self.icons.get("sidebar", 16, C_TEXT),
            compound="left",
            width=94,
            height=32,
            corner_radius=8,
            fg_color=C_CARD_HOVER,
            hover_color="#283147",
            border_width=1,
            border_color=C_ARCHIVE,
            text_color=C_TEXT,
            font=(FONT_FAMILY, 12, "bold"),
            command=self.toggle_sidebar,
        )
        self.sidebar_btn.pack(side="right", padx=(6, 0), pady=11)

        self.settings_btn = self._icon_btn(hdr_right, "settings", "Настройки и аккаунты (Ctrl+,)", self.open_settings)
        self.settings_btn.pack(side="right", padx=3, pady=11)

        self.help_btn = self._icon_btn(hdr_right, "help", "Горячие клавиши (?)", self.show_shortcuts)
        self.help_btn.pack(side="right", padx=3, pady=11)

        self.tray_btn = self._icon_btn(hdr_right, "tray", "Свернуть в трей (умный сон)", self.minimize_to_tray)
        self.tray_btn.pack(side="right", padx=3, pady=11)

        self.fs_btn = self._icon_btn(hdr_right, "fullscreen", "Полный экран (F)", self.toggle_fullscreen)
        self.fs_btn.pack(side="right", padx=3, pady=11)

        self.pip_btn = self._icon_btn(hdr_right, "pip", "Мини-режим PiP (P)", self.toggle_pip)
        self.pip_btn.pack(side="right", padx=3, pady=11)

        self.pin_btn = self._icon_btn(hdr_right, "pin", "Поверх всех окон (T)", self.toggle_topmost)
        self.pin_btn.pack(side="right", padx=3, pady=11)

        # Multi-Camera Split/Grid View toggle button
        self.grid_btn = ctk.CTkButton(
            hdr_right,
            text="Мульти",
            image=self.icons.get("grid", 14, C_TEXT_SUB),
            compound="left",
            width=84,
            height=32,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 11, "bold"),
            command=self.toggle_view_mode,
        )
        self.grid_btn.pack(side="right", padx=(0, 6), pady=11)
        HoverTooltip(self.grid_btn, "Смотреть 2+ камеры одновременно (G)")

        self.courier_btn = ctk.CTkButton(
            hdr_right,
            text="Курьер",
            image=self.icons.get("courier", 15, C_TEXT_SUB),
            compound="left",
            width=86,
            height=32,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 11, "bold"),
            command=self.toggle_courier_mode,
        )
        self.courier_btn.pack(side="right", padx=(0, 6), pady=11)
        HoverTooltip(self.courier_btn, "Авто-открытие двери на следующий звонок")

        self.quality_btn = ctk.CTkButton(
            hdr_right,
            text="SD" if self.light_stream else "HD",
            width=42,
            height=32,
            corner_radius=8,
            fg_color=C_ARCHIVE_BG if not self.light_stream else C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_ARCHIVE if not self.light_stream else C_BORDER,
            text_color=C_ACCENT_TEXT if not self.light_stream else C_TEXT_SUB,
            font=(FONT_FAMILY, 11, "bold"),
            command=self.toggle_quality,
        )
        self.quality_btn.pack(side="right", padx=(0, 6), pady=11)
        HoverTooltip(self.quality_btn, "Качество видеопотока: HD / SD")

        self.header_divider = ctk.CTkFrame(self.root, fg_color=C_BORDER, height=1, corner_radius=0)
        self.header_divider.pack(side="top", fill="x")

        # 2. Main Split Workspace
        self.workspace = ctk.CTkFrame(self.root, fg_color=C_VOID, corner_radius=0)
        self.workspace.pack(side="top", fill="both", expand=True)

        self.sidebar = ctk.CTkFrame(self.workspace, fg_color=C_SURFACE, corner_radius=0, width=364)
        self.sidebar.pack(side="right", fill="y")
        self.sidebar.pack_propagate(False)

        self.sidebar_divider = ctk.CTkFrame(self.workspace, fg_color=C_BORDER, width=1, corner_radius=0)
        self.sidebar_divider.pack(side="right", fill="y")

        self._build_sidebar()

        # Left/Center Stage
        self.stage = ctk.CTkFrame(self.workspace, fg_color=C_VOID, corner_radius=0)
        self.stage.pack(side="left", fill="both", expand=True)

        # Incoming Call Banner
        self.call_banner = ctk.CTkFrame(
            self.stage, fg_color="#2c101b", corner_radius=10, border_width=1, border_color=C_DOOR, height=48
        )
        self.call_banner.pack_propagate(False)
        ctk.CTkLabel(self.call_banner, text="", image=self.icons.get("bell", 18, "#fb7185")).pack(
            side="left", padx=(14, 8)
        )
        self.call_banner_text = ctk.CTkLabel(
            self.call_banner, text="Входящий звонок в домофон!", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT
        )
        self.call_banner_text.pack(side="left")
        ctk.CTkButton(
            self.call_banner, text="Скрыть", width=72, height=30, corner_radius=7,
            fg_color="transparent", hover_color="#3f1727", text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 11), command=self._hide_call_banner,
        ).pack(side="right", padx=(4, 10))
        ctk.CTkButton(
            self.call_banner, text="Открыть дверь", width=126, height=30, corner_radius=7,
            fg_color=C_SUCCESS, hover_color=C_SUCCESS_HOVER, text_color="#ffffff",
            font=(FONT_FAMILY, 12, "bold"), command=self._open_ringing_door,
        ).pack(side="right", padx=4)

        # Bottom Control Dock
        self.dock = ctk.CTkFrame(self.stage, fg_color=C_SURFACE, corner_radius=0, height=70)
        self.dock.pack(side="bottom", fill="x")
        self.dock.pack_propagate(False)
        ctk.CTkFrame(self.stage, fg_color=C_BORDER, height=1, corner_radius=0).pack(side="bottom", fill="x")

        self._build_dock()

        # Archive Timeline Bar
        self.timeline_bar = ctk.CTkFrame(self.stage, fg_color=C_SURFACE, corner_radius=0, height=58)
        self.timeline_bar.pack(side="bottom", fill="x")
        self.timeline_bar.pack_propagate(False)
        self.timeline_divider = ctk.CTkFrame(self.stage, fg_color=C_BORDER, height=1, corner_radius=0)
        self.timeline_divider.pack(side="bottom", fill="x")

        self._build_timeline_bar()

        # Subtle Toast Bar
        self.toast_bar = ctk.CTkFrame(
            self.stage, fg_color=C_CARD, corner_radius=8, border_width=1, border_color=C_BORDER, height=34
        )
        self.toast_bar.pack_propagate(False)
        self.toast_label = ctk.CTkLabel(self.toast_bar, text="", font=(FONT_FAMILY, 11, "bold"), text_color=C_TEXT)
        self.toast_label.pack(side="left", padx=14)
        self.toast_action_btn = ctk.CTkButton(
            self.toast_bar, text="Открыть Галерею", width=120, height=24, corner_radius=6,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", font=(FONT_FAMILY, 11),
            command=self._open_gallery_tab,
        )

        # Video Stage Grid Container (hosts Single OR 2..4 Multi-Camera Tiles cleanly!)
        self.video_outer = ctk.CTkFrame(self.stage, fg_color=C_VOID, corner_radius=0)
        self.video_outer.pack(side="top", fill="both", expand=True, padx=10, pady=8)

        # Primary Camera Tile (always holds self.video_surface so VLC HWND never breaks!)
        self.primary_tile = ctk.CTkFrame(
            self.video_outer, fg_color="#050608", corner_radius=10, border_width=1, border_color="#1a2030"
        )
        # Mini header on primary tile (only shown in Grid/Multi mode!)
        self.primary_tile_hdr = ctk.CTkFrame(self.primary_tile, fg_color=C_SURFACE, corner_radius=0, height=34)
        self.primary_tile_hdr.pack_propagate(False)
        self.primary_tile_dot = ctk.CTkLabel(
            self.primary_tile_hdr, text="●", font=(FONT_FAMILY, 10, "bold"), text_color=C_ARCHIVE
        )
        self.primary_tile_dot.pack(side="left", padx=(10, 5))
        self.primary_tile_title = ctk.CTkLabel(
            self.primary_tile_hdr, text="Активная камера", font=(FONT_FAMILY, 11, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.primary_tile_title.pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(
            self.primary_tile_hdr, text="АКТИВНАЯ", fg_color=C_ARCHIVE_BG, text_color=C_ACCENT_TEXT,
            corner_radius=5, font=(FONT_FAMILY, 9, "bold"), padx=6, pady=1,
        ).pack(side="right", padx=(4, 6))
        ctk.CTkButton(
            self.primary_tile_hdr,
            text="Открыть",
            image=self.icons.get("lock_closed", 12, "#ffffff"),
            compound="left",
            width=78,
            height=24,
            corner_radius=6,
            fg_color=C_DOOR,
            hover_color=C_DOOR_HOVER,
            text_color="#ffffff",
            font=(FONT_FAMILY, 10, "bold"),
            command=self.on_open_door,
        ).pack(side="right", padx=2, pady=5)

        self.video_clip_box = tk.Frame(self.primary_tile, bg="#050608", highlightthickness=0, bd=0)
        self.video_clip_box.pack(side="top", fill="both", expand=True, padx=1, pady=1)

        self.video_canvas = tk.Canvas(
            self.video_clip_box, bg="#050608", highlightthickness=0, bd=0, cursor="arrow"
        )
        self.video_canvas.pack(fill="both", expand=True)
        self.video_canvas.bind("<Configure>", self._on_video_canvas_configure)
        self.video_canvas.bind("<ButtonPress-1>", self._on_video_drag_start)
        self.video_canvas.bind("<B1-Motion>", self._on_video_drag_move)
        self.video_canvas.bind("<ButtonRelease-1>", self._on_video_drag_end)
        self.video_canvas.bind("<Double-Button-1>", lambda _e: self.reset_video_zoom())

        # Embedded live minimap + zoom slider HUD (no floating Toplevel — zero focus/Z-order glitches!)
        self.zoom_panel = ZoomMinimapPanel(
            self.video_clip_box,
            on_zoom_change=lambda z: self.set_video_zoom(z, animate=False),
            on_pan_change=self._set_zoom_pan,
            on_reset=self.reset_video_zoom,
        )

        self.primary_tile.grid(row=0, column=0, sticky="nsew")
        self.video_outer.grid_rowconfigure(0, weight=1)
        self.video_outer.grid_columnconfigure(0, weight=1)

    def _icon_btn(
        self, parent, icon_name: str, tooltip: str, command: Callable, size: int = 32, icon_size: int = 16
    ) -> ctk.CTkButton:
        btn = ctk.CTkButton(
            parent,
            text="",
            image=self.icons.get(icon_name, icon_size, C_TEXT_SUB),
            width=size,
            height=size,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            command=command,
        )
        if tooltip:
            HoverTooltip(btn, tooltip)
        return btn

    def _build_timeline_bar(self) -> None:
        tl_right = ctk.CTkFrame(self.timeline_bar, fg_color="transparent")
        tl_right.pack(side="right", padx=(4, 12), fill="y")

        self.live_return_btn = ctk.CTkButton(
            tl_right, text="● LIVE", width=72, height=28, corner_radius=7,
            fg_color=C_LIVE_BG, hover_color="#451923", border_width=1, border_color=C_LIVE,
            text_color="#fca5a5", font=(FONT_FAMILY, 11, "bold"), command=self.switch_to_live,
        )
        self.live_return_btn.pack(side="right", padx=(8, 0), pady=15)

        self.zoom_buttons = {}
        zoom_wrap = ctk.CTkFrame(tl_right, fg_color=C_CARD, corner_radius=7, border_width=1, border_color=C_BORDER)
        zoom_wrap.pack(side="right", pady=15)

        for hrs, lbl in [(1, "1ч"), (6, "6ч"), (24, "24ч"), (72, "72ч")]:
            b = ctk.CTkButton(
                zoom_wrap, text=lbl, width=34, height=24, corner_radius=5,
                fg_color=C_ARCHIVE if hrs == 6 else "transparent", hover_color=C_CARD_HOVER,
                text_color=C_TEXT if hrs == 6 else C_TEXT_SUB, font=(FONT_FAMILY, 10, "bold"),
                command=lambda h=hrs: self._set_timeline_zoom(h),
            )
            b.pack(side="left", padx=2, pady=2)
            self.zoom_buttons[hrs] = b

        self.timeline = ArchiveTimeline(
            self.timeline_bar,
            on_seek=self._on_timeline_seek,
            on_request_preview=self._fetch_timeline_preview_async,
        )
        self.timeline.pack(side="left", fill="both", expand=True, padx=(10, 6), pady=5)

    def _build_dock(self) -> None:
        self.dock_left = ctk.CTkFrame(self.dock, fg_color="transparent")
        self.dock_left.pack(side="left", padx=(14, 6), fill="y")

        self.play_btn = ctk.CTkButton(
            self.dock_left, text="", image=self.icons.get("pause", 16, C_TEXT),
            width=36, height=36, corner_radius=10, fg_color=C_CARD, hover_color=C_CARD_HOVER,
            border_width=1, border_color=C_BORDER, command=self.toggle_pause,
        )
        self.play_btn.pack(side="left", pady=17, padx=(0, 6))
        HoverTooltip(self.play_btn, "Пауза / Продолжить (Space)")

        for label, delta in [("-1м", -60), ("-15с", -15), ("+15с", 15)]:
            ctk.CTkButton(
                self.dock_left, text=label, width=40, height=32, corner_radius=8,
                fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
                text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11, "bold"),
                command=lambda d=delta: self.jump_relative(d),
            ).pack(side="left", padx=2, pady=19)

        self.speed_btn = ctk.CTkButton(
            self.dock_left, text="1x", width=36, height=32, corner_radius=8,
            fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
            text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11, "bold"), command=self.cycle_speed,
        )
        self.speed_btn.pack(side="left", padx=(5, 4), pady=19)
        HoverTooltip(self.speed_btn, "Скорость архива (1x / 2x / 4x)")

        self.vzoom_btn = ctk.CTkButton(
            self.dock_left, text="1x", image=self.icons.get("zoom", 13, C_TEXT_SUB), compound="left",
            width=52, height=32, corner_radius=8, fg_color=C_CARD, hover_color=C_CARD_HOVER,
            border_width=1, border_color=C_BORDER, text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11, "bold"),
            command=self.cycle_video_zoom,
        )
        self.vzoom_btn.pack(side="left", padx=(0, 8), pady=19)
        HoverTooltip(self.vzoom_btn, "Цифровой зум видео (Z / Ctrl+Колесо): 1x–5x")

        clock_box = ctk.CTkFrame(self.dock_left, fg_color="transparent")
        clock_box.pack(side="left", pady=14)
        self.clock_label = ctk.CTkLabel(
            clock_box, text="--:--:--", font=("Consolas", 14, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.clock_label.pack(anchor="w")
        self.date_label = ctk.CTkLabel(
            clock_box, text="Прямой эфир", font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w"
        )
        self.date_label.pack(anchor="w")

        dock_right = ctk.CTkFrame(self.dock, fg_color="transparent")
        dock_right.pack(side="right", padx=(6, 14), fill="y")

        self.door_btn = ctk.CTkButton(
            dock_right, text="Открыть дверь", image=self.icons.get("lock_closed", 18, "#ffffff"), compound="left",
            width=162, height=42, corner_radius=12, fg_color=C_DOOR, hover_color=C_DOOR_HOVER,
            text_color="#ffffff", font=(FONT_FAMILY, 13, "bold"), command=self.on_open_door,
        )
        self.door_btn.pack(side="right", pady=14)

        self.dock_mid = ctk.CTkFrame(self.dock, fg_color="transparent")
        self.dock_mid.pack(side="left", fill="both", expand=True, padx=6)

        self.folder_btn = self._icon_btn(
            self.dock_mid, "folder", "Открыть папку captures/", self.open_captures_folder, size=36, icon_size=16
        )
        self.folder_btn.pack(side="right", padx=2, pady=17)

        self.rec_btn = ctk.CTkButton(
            self.dock_mid, text="Запись", image=self.icons.get("record", 15, C_LIVE), compound="left",
            width=84, height=36, corner_radius=10, fg_color=C_CARD, hover_color=C_CARD_HOVER,
            border_width=1, border_color=C_BORDER, text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=self.toggle_recording,
        )
        self.rec_btn.pack(side="right", padx=3, pady=17)
        HoverTooltip(self.rec_btn, "Запись видео в MP4 (R)")

        self.shot_btn = self._icon_btn(
            self.dock_mid, "camera", "Скриншот (S)", self.take_screenshot, size=36, icon_size=17
        )
        self.shot_btn.pack(side="right", padx=3, pady=17)

        self.vol_wrap = ctk.CTkFrame(
            self.dock_mid, fg_color=C_CARD, corner_radius=10, border_width=1, border_color=C_BORDER, height=36
        )
        self.vol_wrap.pack(side="left", fill="x", expand=True, padx=(4, 6), pady=17)
        self.vol_wrap.pack_propagate(False)

        self.mute_btn = ctk.CTkButton(
            self.vol_wrap, text="", image=self.icons.get("volume_on", 16, C_TEXT),
            width=32, height=30, corner_radius=7, fg_color="transparent", hover_color=C_CARD_HOVER,
            command=self.toggle_mute,
        )
        self.mute_btn.pack(side="left", padx=(3, 0), pady=2)

        self.vol_pct_label = ctk.CTkLabel(
            self.vol_wrap,
            text=f"{self.volume}%",
            width=38,
            anchor="e",
            font=("Consolas", 11, "bold"),
            text_color=C_TEXT_SUB,
        )
        self.vol_pct_label.pack(side="right", padx=(2, 8), pady=2)

        self.vol_slider = ctk.CTkSlider(
            self.vol_wrap, from_=0, to=100, height=14, button_length=4,
            fg_color="#252d40", progress_color=C_ARCHIVE, button_color=C_TEXT, button_hover_color="#ffffff",
            command=self._on_volume_change,
        )
        self.vol_slider.set(self.volume)
        self.vol_slider.pack(side="left", fill="x", expand=True, padx=(2, 4), pady=2)

    def _build_sidebar(self) -> None:
        sb_top = ctk.CTkFrame(self.sidebar, fg_color="transparent", height=52)
        sb_top.pack(fill="x", padx=14, pady=(10, 4))

        ctk.CTkLabel(sb_top, text="События и медиа", font=(FONT_FAMILY, 14, "bold"), text_color=C_TEXT).pack(
            side="left"
        )

        self.refresh_btn = self._icon_btn(
            sb_top, "refresh", "Обновить список", self.refresh_events_async, size=30, icon_size=14
        )
        self.refresh_btn.pack(side="right")

        self.events_count_label = ctk.CTkLabel(
            sb_top, text="...", font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED
        )
        self.events_count_label.pack(side="right", padx=10)

        tabs_wrap = ctk.CTkFrame(self.sidebar, fg_color=C_CARD, corner_radius=9, border_width=1, border_color=C_BORDER)
        tabs_wrap.pack(fill="x", padx=12, pady=(4, 10))

        self.filter_buttons = {}
        for key, title in [("all", "Звонки"), ("missed", "Пропущ."), ("camera", "Камера"), ("gallery", "Галерея")]:
            b = ctk.CTkButton(
                tabs_wrap, text=title, height=28, corner_radius=7,
                fg_color=C_ARCHIVE if key == "all" else "transparent", hover_color=C_CARD_HOVER,
                text_color=C_TEXT if key == "all" else C_TEXT_SUB, font=(FONT_FAMILY, 10, "bold"),
                command=lambda k=key: self.set_event_filter(k),
            )
            b.pack(side="left", fill="x", expand=True, padx=2, pady=2)
            self.filter_buttons[key] = b

        self.events_scroll = ctk.CTkScrollableFrame(
            self.sidebar, fg_color="transparent", scrollbar_button_color="#232c40", scrollbar_button_hover_color="#33405c"
        )
        self.events_scroll.pack(fill="both", expand=True, padx=8, pady=(0, 6))

        sb_footer = ctk.CTkFrame(self.sidebar, fg_color=C_CARD, corner_radius=0, height=34)
        sb_footer.pack(side="bottom", fill="x")
        sb_footer.pack_propagate(False)
        ctk.CTkFrame(self.sidebar, fg_color=C_BORDER, height=1, corner_radius=0).pack(side="bottom", fill="x")

        self.monitor_status_label = ctk.CTkLabel(
            sb_footer, text="● Мониторинг звонков активен", font=(FONT_FAMILY, 10), text_color=C_SUCCESS
        )
        self.monitor_status_label.pack(side="left", padx=12)

    # ------------------------------------------------------------------ MULTI-CAMERA & ACCOUNTS
    def _refresh_account_switcher_ui(self) -> None:
        ready = get_ready_accounts(self.cfg)
        if len(ready) >= 2:
            labels = [f"{i + 1}. {a.get('label') or 'Камера'}" for i, a in enumerate(ready)]
            self.acc_switcher.configure(values=labels)
            cur_idx = 0
            for i, a in enumerate(ready):
                if a["id"] == self.active_account.get("id"):
                    cur_idx = i
                    break
            self.acc_switcher.set(labels[cur_idx])
            if not self.acc_switcher.winfo_ismapped():
                self.acc_switcher.pack(side="left", padx=(14, 0), before=self.status_pill)
        else:
            if self.acc_switcher.winfo_ismapped():
                self.acc_switcher.pack_forget()

        is_grid = self.view_mode == "grid"
        count_txt = f"Мульти ({len(ready)})" if len(ready) >= 2 else "Мульти"
        self.grid_btn.configure(
            text=count_txt if not is_grid else "1 камера",
            image=self.icons.get("grid", 14, "#93c5fd" if is_grid else C_TEXT_SUB),
            fg_color=C_ARCHIVE_BG if is_grid else C_CARD,
            border_color=C_ARCHIVE if is_grid else C_BORDER,
            text_color=C_ACCENT_TEXT if is_grid else C_TEXT_SUB,
        )

    def _on_header_account_select(self, choice: str) -> None:
        ready = get_ready_accounts(self.cfg)
        try:
            idx = int(choice.split(".")[0]) - 1
            if 0 <= idx < len(ready):
                self.switch_active_account(str(ready[idx]["id"]))
        except Exception:
            pass

    def switch_active_account(self, acc_id: str) -> None:
        if acc_id == self.active_account.get("id"):
            return
        target = None
        for a in self.cfg.get("accounts") or []:
            if a.get("id") == acc_id and is_account_ready(a):
                target = a
                break
        if not target:
            return

        self.active_account = target
        self.cfg["active_account_id"] = acc_id
        try:
            save_config(self.cfg)
        except Exception:
            pass

        self.timeline.clear_preview_cache()
        self._refresh_account_switcher_ui()
        if self.view_mode == "grid":
            self._apply_view_mode_layout()
        threading.Thread(target=self._bootstrap_active_account, daemon=True).start()
        self.switch_to_live()
        self.show_toast(f"Активная камера: {target.get('label')}", accent=C_ARCHIVE)

    def toggle_view_mode(self) -> None:
        if self.is_pip:
            self.toggle_pip()
        self.view_mode = "grid" if self.view_mode == "single" else "single"
        self.cfg["view_mode"] = self.view_mode
        try:
            save_config(self.cfg)
        except Exception:
            pass
        self._refresh_account_switcher_ui()
        self._apply_view_mode_layout()

    def _clear_extra_tiles(self) -> None:
        for tile in self.extra_tiles:
            tile.stop_and_destroy()
        self.extra_tiles.clear()
        if self._add_slot_card and self._add_slot_card.winfo_exists():
            self._add_slot_card.destroy()
        self._add_slot_card = None

    def _apply_view_mode_layout(self) -> None:
        self._clear_extra_tiles()
        self.primary_tile.grid_forget()

        # Reset grid weights AND clear uniform groups so returning to Single fills 100% width!
        for r in range(2):
            self.video_outer.grid_rowconfigure(r, weight=0, uniform="", minsize=0)
        for c in range(2):
            self.video_outer.grid_columnconfigure(c, weight=0, uniform="", minsize=0)

        if self.view_mode == "single" or self.is_pip:
            if self.primary_tile_hdr.winfo_ismapped():
                self.primary_tile_hdr.pack_forget()
            self.primary_tile.configure(border_color="#1a2030", border_width=1)
            self.primary_tile.grid(row=0, column=0, sticky="nsew", padx=0, pady=0)
            self.video_outer.grid_rowconfigure(0, weight=1, uniform="", minsize=0)
            self.video_outer.grid_columnconfigure(0, weight=1, uniform="", minsize=0)
            if hasattr(self, "zoom_panel"):
                if self.video_zoom > 1.01 and not self.is_pip:
                    self.zoom_panel.show_state(self.video_zoom, self.zoom_pan_x, self.zoom_pan_y)
                else:
                    self.zoom_panel.hide()
            return

        # --- GRID / MULTI-CAMERA MODE ---
        if hasattr(self, "zoom_panel"):
            self.zoom_panel.hide()
        ready = get_ready_accounts(self.cfg)
        others = [a for a in ready if a["id"] != self.active_account.get("id")][:3]

        self.primary_tile_title.configure(text=str(self.active_account.get("label") or self.device_info.name))
        if not self.primary_tile_hdr.winfo_ismapped():
            self.primary_tile_hdr.pack(side="top", fill="x", padx=1, pady=(1, 0), before=self.video_clip_box)
        self.primary_tile.configure(border_color=C_ARCHIVE, border_width=2)

        total_slots = max(2, 1 + len(others))
        cols = 2
        rows = 1 if total_slots <= 2 else 2

        for r in range(rows):
            self.video_outer.grid_rowconfigure(r, weight=1, uniform="cam_row")
        for c in range(cols):
            self.video_outer.grid_columnconfigure(c, weight=1, uniform="cam_col")

        self.primary_tile.grid(row=0, column=0, sticky="nsew", padx=(0, 4), pady=(0, 4 if rows > 1 else 0))

        if not others:
            # Show sleek "+ Add 2nd Account" card in slot 2!
            add_card = ctk.CTkFrame(
                self.video_outer, fg_color=C_SURFACE, corner_radius=10, border_width=1, border_color=C_BORDER
            )
            add_card.grid(row=0, column=1, sticky="nsew", padx=(4, 0))
            box = ctk.CTkFrame(add_card, fg_color="transparent")
            box.place(relx=0.5, rely=0.5, anchor="center")
            ctk.CTkLabel(box, text="", image=self.icons.get("grid", 36, C_TEXT_MUTED)).pack(pady=(0, 10))
            ctk.CTkLabel(
                box, text="Вторая камера не добавлена", font=(FONT_FAMILY, 14, "bold"), text_color=C_TEXT
            ).pack()
            ctk.CTkLabel(
                box,
                text="Добавьте второй аккаунт Дом.ру\nпо номеру телефона или токену,\nчтобы смотреть 2+ камеры одновременно",
                font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, justify="center",
            ).pack(pady=(6, 14))
            ctk.CTkButton(
                box,
                text="+ Добавить 2-й аккаунт",
                width=185,
                height=36,
                corner_radius=9,
                fg_color=C_ARCHIVE,
                hover_color="#2563eb",
                text_color="#ffffff",
                font=(FONT_FAMILY, 12, "bold"),
                command=lambda: self.open_settings(add_new_account=True),
            ).pack()
            self._add_slot_card = add_card
            return

        positions = [(0, 1), (1, 0), (1, 1)]
        for idx, acc in enumerate(others):
            r, c = positions[idx]
            api = self.account_apis.get(str(acc["id"])) or DomruAPI(acc)
            self.account_apis[str(acc["id"])] = api
            tile = SecondaryCameraTile(
                self.video_outer,
                account=acc,
                api=api,
                vlc_instance=self.vlc_instance,
                icons=self.icons,
                light_stream=self.light_stream,
                on_focus=self.switch_active_account,
                on_open_door=self.open_door_for_account,
            )
            px = (4, 0) if c == 1 else (0, 4)
            py = (4, 0) if r == 1 else (0, 4 if rows > 1 else 0)
            tile.grid(row=r, column=c, sticky="nsew", padx=px, pady=py)
            self.extra_tiles.append(tile)

    # ------------------------------------------------------------------ HOTKEYS
    def _bind_hotkeys(self) -> None:
        self.root.bind("<space>", lambda e: self.toggle_pause())
        self.root.bind("<o>", lambda e: self.on_open_door())
        self.root.bind("<O>", lambda e: self.on_open_door())
        self.root.bind("<m>", lambda e: self.toggle_mute())
        self.root.bind("<M>", lambda e: self.toggle_mute())
        self.root.bind("<z>", lambda e: self.cycle_video_zoom())
        self.root.bind("<Z>", lambda e: self.cycle_video_zoom())
        self.root.bind("<s>", lambda e: self.take_screenshot())
        self.root.bind("<S>", lambda e: self.take_screenshot())
        self.root.bind("<r>", lambda e: self.toggle_recording())
        self.root.bind("<R>", lambda e: self.toggle_recording())
        self.root.bind("<l>", lambda e: self.switch_to_live())
        self.root.bind("<L>", lambda e: self.switch_to_live())
        self.root.bind("<p>", lambda e: self.toggle_pip())
        self.root.bind("<P>", lambda e: self.toggle_pip())
        self.root.bind("<t>", lambda e: self.toggle_topmost())
        self.root.bind("<T>", lambda e: self.toggle_topmost())
        self.root.bind("<e>", lambda e: self.toggle_sidebar())
        self.root.bind("<E>", lambda e: self.toggle_sidebar())
        self.root.bind("<g>", lambda e: self.toggle_view_mode())
        self.root.bind("<G>", lambda e: self.toggle_view_mode())
        self.root.bind("<f>", lambda e: self.toggle_fullscreen())
        self.root.bind("<F>", lambda e: self.toggle_fullscreen())
        self.root.bind("<Left>", lambda e: self.jump_relative(-15))
        self.root.bind("<Right>", lambda e: self.jump_relative(15))
        self.root.bind("<Escape>", self._on_escape)
        self.root.bind("<question>", lambda e: self.show_shortcuts())
        self.root.bind("<Control-comma>", lambda e: self.open_settings())
        self.root.bind("<Control-q>", lambda e: self.quit_app())
        self.root.bind("<Control-Q>", lambda e: self.quit_app())

    def _on_escape(self, _event=None) -> None:
        if self.is_fullscreen:
            self.toggle_fullscreen()
        elif self.is_pip:
            self.toggle_pip()
        elif self.video_zoom > 1.01:
            self.reset_video_zoom()

    # ------------------------------------------------------------------ DATA & STREAM
    def _bootstrap_active_account(self) -> None:
        acc_id = str(self.active_account.get("id") or "")
        api = self.api
        info = api.get_device_info()
        if str(self.active_account.get("id") or "") != acc_id:
            return
        self.device_info = info
        quota_h = max(1, info.quota_seconds // 3600)
        display_name = str(self.active_account.get("label") or info.name)
        if display_name.startswith(("Основной", "Домофон ")) and info.name and info.name != "Домофон Дом.ру":
            self.active_account["label"] = info.name
            display_name = info.name
            try:
                save_config(self.cfg)
            except Exception:
                pass

        def _apply_info():
            self.title_label.configure(text=display_name)
            self.primary_tile_title.configure(text=display_name)
            self.subtitle_label.configure(
                text=f"Дом.ру • Архив {quota_h}ч • {'HD' if not self.light_stream else 'SD'}"
            )
            self.root.title(f"{display_name} — Дом.ру Интерком Pro")
            self.timeline.max_quota = info.quota_seconds
            self._refresh_account_switcher_ui()

        self.root.after(0, _apply_info)
        self._fetch_and_render_events(initial=True)

    def _fetch_timeline_preview_async(self, bucket_ts: int, callback: Callable[[int, Optional[bytes]], None]) -> None:
        acc_id = str(self.active_account.get("id") or "")
        api = self.api

        def _worker():
            data = self._get_cached_or_fetch_snapshot(bucket_ts, save_disk=False, api_override=api, cache_prefix=acc_id)
            if self.running and str(self.active_account.get("id") or "") == acc_id:
                self.root.after(0, lambda: callback(bucket_ts, data))

        self.preview_executor.submit(_worker)

    def switch_to_live(self) -> None:
        if self.is_sleeping or not is_account_ready(self.active_account):
            return
        self.is_live = True
        self.is_paused = False
        self.archive_speed = 1.0
        self.archive_ts = int(time.time())
        self._update_mode_ui()
        self._start_stream_async(timestamp=None, speed=-1.0)

    def seek_archive(self, ts: int) -> None:
        if not is_account_ready(self.active_account):
            return
        now = int(time.time())
        min_ts = now - self.device_info.quota_seconds + 60
        ts = max(min_ts, min(now - 5, int(ts)))
        self.is_live = False
        self.is_paused = False
        self.archive_ts = ts
        self._update_mode_ui()
        self._start_stream_async(timestamp=ts, speed=self.archive_speed)

    def _on_timeline_seek(self, ts: Optional[int]) -> None:
        if ts is None:
            self.switch_to_live()
        else:
            self.seek_archive(ts)

    def jump_relative(self, delta_seconds: int) -> None:
        base_ts = int(time.time()) if self.is_live else self.archive_ts
        target = base_ts + delta_seconds
        if target >= int(time.time()) - 10:
            self.switch_to_live()
        else:
            self.seek_archive(target)

    def _start_stream_async(self, timestamp: Optional[int], speed: float) -> None:
        self.stream_gen += 1
        my_gen = self.stream_gen
        api = self.api
        self._set_status_pill("connecting", "ПОДКЛЮЧЕНИЕ...")

        def _worker():
            url, err = api.get_stream_url(
                timestamp=timestamp, light_stream=self.light_stream, speed=speed
            )
            if not self.running or self.is_sleeping or my_gen != self.stream_gen:
                return
            if not url:
                self.root.after(0, lambda: self._set_status_pill("error", f"ОШИБКА: {err or 'поток'}"))
                return

            self.current_rtsp_url = url
            with self.stream_lock:
                if not self.running or self.is_sleeping or my_gen != self.stream_gen:
                    return
                media = self.vlc_instance.media_new(url)
                self.player.set_media(media)
                self.player.play()
                self.player.audio_set_mute(self.is_muted)
                self.player.audio_set_volume(self.volume)
                self.last_stream_connected = True

            self.root.after(0, self._update_mode_ui)
            self._vid_dirty = True

        threading.Thread(target=_worker, daemon=True).start()

    def _stream_watchdog_loop(self) -> None:
        while self.running:
            time.sleep(4.5)
            if not self.running or self.is_sleeping:
                continue
            # Primary live stream watchdog
            if not self.is_paused and self.is_live and is_account_ready(self.active_account):
                try:
                    state = self.player.get_state()
                    if state in (vlc.State.Ended, vlc.State.Error, vlc.State.Stopped) and self.last_stream_connected:
                        self.last_stream_connected = False
                        self.root.after(0, lambda: self._start_stream_async(timestamp=None, speed=-1.0))
                except Exception:
                    pass
            # Secondary tiles live watchdog
            for tile in list(self.extra_tiles):
                try:
                    if tile.running and tile.player.get_state() in (vlc.State.Ended, vlc.State.Error):
                        self.root.after(0, tile.start_live)
                except Exception:
                    pass

    # ------------------------------------------------------------------ MULTI-ACCOUNT CALL MONITOR
    def refresh_events_async(self) -> None:
        if self.active_filter == "gallery":
            self._render_events_list()
            return
        if not is_account_ready(self.active_account):
            return
        threading.Thread(target=lambda: self._fetch_and_render_events(initial=False), daemon=True).start()

    def _fetch_and_render_events(self, initial: bool = False) -> None:
        acc_id = str(self.active_account.get("id") or "")
        api = self.api
        calls = api.get_call_events(include_notifications=False)
        cams = api.get_camera_events()
        if str(self.active_account.get("id") or "") != acc_id:
            return
        self.call_events = calls
        self.cam_events = cams
        if calls and acc_id not in self.last_seen_by_account:
            self.last_seen_by_account[acc_id] = calls[0].id
        self.root.after(0, self._render_events_list)
        self.root.after(0, lambda: self.timeline.set_events(calls, cams))

    def _is_dnd_now(self) -> bool:
        if not self.cfg.get("dnd_enabled", False):
            return False
        hour = datetime.datetime.now().hour
        start = int(self.cfg.get("dnd_start_hour", 23))
        end = int(self.cfg.get("dnd_end_hour", 8))
        if start <= end:
            return start <= hour < end
        return hour >= start or hour < end

    def _cancel_sip_retry_timer(self) -> None:
        aid = self._sip_retry_after_id
        self._sip_retry_after_id = None
        if aid:
            try:
                self.root.after_cancel(aid)
            except Exception:
                pass

    def _stop_sip_listeners(self) -> None:
        self.root.after(0, self._cancel_sip_retry_timer)
        with self._sip_lock:
            listeners = list(self.sip_listeners.values())
            self.sip_listeners.clear()
            self.sip_online.clear()
            self._sip_reprovisioning.clear()
        for listener in listeners:
            try:
                listener.stop()
            except Exception:
                pass

    def _start_sip_listeners(self, only_missing: bool = False) -> None:
        """Start persistent TCP SIP listeners for ready accounts (~100ms instant call alerts)."""
        if not only_missing:
            self._stop_sip_listeners()
            self._sip_retry_backoff = 15000

        cfg_dirty = False
        any_failed = False
        for acc in list(get_ready_accounts(self.cfg)):
            if not self.running:
                return
            acc_id = str(acc["id"])
            if only_missing:
                with self._sip_lock:
                    if acc_id in self.sip_listeners:
                        continue
            api = self.account_apis.get(acc_id)
            if not api or not acc.get("door_id"):
                continue
            inst_id = str(acc.get("sip_installation_id") or "").strip()
            if not inst_id:
                inst_id = str(uuid.uuid4())
                acc["sip_installation_id"] = inst_id
                cfg_dirty = True
            creds = api.provision_sip_device(inst_id)
            if not creds or not self.running:
                any_failed = True
                continue
            listener = DomruSipListener(
                acc_id=acc_id,
                realm=creds["realm"],
                login=creds["login"],
                password=creds["password"],
                on_ring_start=lambda aid, cid: self.root.after(0, lambda: self._on_sip_ring_start(aid, cid)),
                on_ring_end=lambda aid, cid: self.root.after(0, lambda: self._on_sip_ring_end(aid, cid)),
                on_status_change=lambda aid, ok: self._on_sip_status(aid, ok),
                on_auth_failed=lambda aid: self._schedule_sip_reprovision(aid),
            )
            old = None
            with self._sip_lock:
                old = self.sip_listeners.get(acc_id)
                self.sip_listeners[acc_id] = listener
            if old:
                try:
                    old.stop()
                except Exception:
                    pass
            listener.start()
        if cfg_dirty:
            try:
                save_config(self.cfg)
            except Exception:
                pass
        if any_failed and self.running:
            delay = self._sip_retry_backoff
            self._sip_retry_backoff = min(self._sip_retry_backoff * 2, 120000)

            def _sched():
                self._cancel_sip_retry_timer()
                if self.running:
                    self._sip_retry_after_id = self.root.after(
                        delay,
                        lambda: threading.Thread(
                            target=self._start_sip_listeners, kwargs={"only_missing": True}, daemon=True
                        ).start(),
                    )

            try:
                self.root.after(0, _sched)
            except Exception:
                pass
        else:
            self._sip_retry_backoff = 15000

    def _schedule_sip_reprovision(self, acc_id: str) -> None:
        if not self.running:
            return
        with self._sip_lock:
            if acc_id in self._sip_reprovisioning:
                return
            self._sip_reprovisioning.add(acc_id)
        threading.Thread(target=self._reprovision_single_sip, args=(acc_id,), daemon=True).start()

    def _reprovision_single_sip(self, acc_id: str) -> None:
        try:
            time.sleep(5.0)
            if not self.running:
                return
            acc = next((a for a in get_ready_accounts(self.cfg) if str(a.get("id")) == acc_id), None)
            api = self.account_apis.get(acc_id)
            if not acc or not api or not acc.get("door_id"):
                return
            inst_id = str(acc.get("sip_installation_id") or str(uuid.uuid4())).strip()
            creds = api.provision_sip_device(inst_id)
            if not creds or not self.running:
                return
            listener = DomruSipListener(
                acc_id=acc_id,
                realm=creds["realm"],
                login=creds["login"],
                password=creds["password"],
                on_ring_start=lambda aid, cid: self.root.after(0, lambda: self._on_sip_ring_start(aid, cid)),
                on_ring_end=lambda aid, cid: self.root.after(0, lambda: self._on_sip_ring_end(aid, cid)),
                on_status_change=lambda aid, ok: self._on_sip_status(aid, ok),
                on_auth_failed=lambda aid: self._schedule_sip_reprovision(aid),
            )
            with self._sip_lock:
                old = self.sip_listeners.pop(acc_id, None)
                self.sip_listeners[acc_id] = listener
            if old:
                try:
                    old.stop()
                except Exception:
                    pass
            listener.start()
        finally:
            with self._sip_lock:
                self._sip_reprovisioning.discard(acc_id)

    def _on_sip_status(self, acc_id: str, ok: bool) -> None:
        self.sip_online[acc_id] = ok

    def _on_sip_ring_start(self, acc_id: str, _call_id: str) -> None:
        self._last_sip_ring_ts[acc_id] = time.time()
        acc = next((a for a in (self.cfg.get("accounts") or []) if str(a.get("id")) == acc_id), None)
        if not acc:
            return
        now_ts = int(time.time())
        synthetic_ev = CallEvent(
            id=f"sip_{now_ts}",
            event_type="accessControlCallIncoming",
            timestamp=now_ts,
            message="Входящий SIP-вызов",
            is_missed=False,
            is_call=True,
        )
        self._on_new_incoming_call(acc, synthetic_ev, from_sip=True)

    def _on_sip_ring_end(self, acc_id: str, _call_id: str) -> None:
        if self.ringing_account_id == acc_id:
            self._hide_call_banner(hangup=False)
        for tile in self.extra_tiles:
            if tile.acc_id == acc_id:
                tile.set_ringing(False)

    def _event_monitor_loop(self) -> None:
        """Background sync for event history & fast fallback call monitor when any account's SIP is offline."""
        while self.running:
            ready_accs = list(get_ready_accounts(self.cfg))
            all_sip = bool(ready_accs) and all(self.sip_online.get(str(a["id"]), False) for a in ready_accs)
            interval = 18 if all_sip else max(2, min(4, int(self.cfg.get("poll_interval_sec", 4))))
            time.sleep(interval)
            if not self.running:
                continue
            for acc in ready_accs:
                if not self.running:
                    break
                acc_id = str(acc["id"])
                api = self.account_apis.get(acc_id)
                if not api:
                    continue
                try:
                    calls = api.get_call_events(include_notifications=False)
                    if not calls:
                        if acc_id not in self.last_seen_by_account:
                            self.last_seen_by_account[acc_id] = ""
                        continue
                    newest = calls[0]
                    if acc_id not in self.last_seen_by_account:
                        self.last_seen_by_account[acc_id] = newest.id
                        continue
                    if newest.id != self.last_seen_by_account[acc_id]:
                        self.last_seen_by_account[acc_id] = newest.id
                        if acc_id == str(self.active_account.get("id")):
                            self.call_events = calls
                            self.root.after(0, self._render_events_list)
                        # Only fire alert from REST polling if:
                        #  1) SIP didn't already alert in last 45s
                        #  2) The call is actually FRESH (<= 22s old)
                        #  3) It wasn't already answered/accepted (avoids double Courier open!)
                        call_age = abs(time.time() - float(newest.timestamp or 0))
                        already_answered = (newest.event_type == "accessControlCallAccepted")
                        if (
                            (time.time() - self._last_sip_ring_ts.get(acc_id, 0) > 45)
                            and call_age <= 22.0
                            and not already_answered
                        ):
                            self.root.after(0, lambda a=acc, ev=newest: self._on_new_incoming_call(a, ev, from_sip=False))
                except Exception:
                    pass

    def _on_new_incoming_call(self, acc: Dict[str, Any], ev: CallEvent, from_sip: bool = False) -> None:
        acc_id = str(acc["id"])
        acc_label = str(acc.get("label") or self.device_info.name)
        self.ringing_account_id = acc_id

        # Immediately capture & cache the LIVE caller photo at the exact moment of the ring!
        ring_api = self.account_apis.get(acc_id)
        if ring_api:
            def _snap_caller():
                data = ring_api.get_snapshot(timestamp=None)
                if data:
                    p = os.path.join(self.thumb_cache_dir, f"{acc_id}_{ev.timestamp}.jpg")
                    try:
                        with open(p, "wb") as f:
                            f.write(data)
                    except Exception:
                        pass
                    if self.running and acc_id == str(self.active_account.get("id")):
                        self.root.after(0, self._render_events_list)

            threading.Thread(target=_snap_caller, daemon=True).start()

        if acc_id == str(self.active_account.get("id")):
            self._render_events_list()
            self.timeline.set_events(self.call_events, self.cam_events)
        else:
            # Highlight ringing tile in Grid mode, or switch to it in Single mode
            for tile in self.extra_tiles:
                if tile.acc_id == acc_id:
                    tile.set_ringing(True)
                    self.root.after(15000, lambda t=tile: t.set_ringing(False))

        dnd = self._is_dnd_now()
        if not dnd:
            if self.cfg.get("sound_on_call", True) and winsound:
                try:
                    winsound.MessageBeep(winsound.MB_ICONEXCLAMATION)
                except Exception:
                    pass
            if self.cfg.get("toast_on_call", True):
                send_windows_toast(
                    f"Звонок в домофон • {acc_label}",
                    f"{fmt_human_time(ev.timestamp)} — открываю видео",
                )
            if self.is_sleeping:
                self.restore_from_tray()
            else:
                try:
                    self.root.deiconify()
                    self.root.lift()
                except Exception:
                    pass
            if self.view_mode == "single" and acc_id != str(self.active_account.get("id")):
                self.switch_active_account(acc_id)

        self.call_banner_text.configure(text=f"Звонок: {acc_label} ({fmt_short_time(ev.timestamp)})")
        if not self.call_banner.winfo_ismapped() and not self.is_pip:
            self.call_banner.pack(side="top", fill="x", padx=12, pady=(10, 0), before=self.video_outer)

        if self.courier_until and time.time() < self.courier_until:
            self.courier_until = None
            self._update_courier_ui()
            self.show_toast(f"Режим курьера: открываю {acc_label}!", accent=C_AMBER)
            self.open_door_for_account(acc_id)

    def _open_ringing_door(self) -> None:
        target_id = self.ringing_account_id or str(self.active_account.get("id") or "")
        sip = self.sip_listeners.get(target_id)
        if sip:
            sip.answer_and_hangup_active_call()
        self._hide_call_banner(hangup=False)
        if target_id == str(self.active_account.get("id")):
            self._execute_open_door()
        else:
            self.open_door_for_account(target_id)

    def _hide_call_banner(self, hangup: bool = True) -> None:
        if hangup and self.ringing_account_id:
            sip = self.sip_listeners.get(self.ringing_account_id)
            if sip:
                sip.answer_and_hangup_active_call()
        self.ringing_account_id = None
        if self.call_banner.winfo_ismapped():
            self.call_banner.pack_forget()

    def _open_gallery_tab(self) -> None:
        if not self.sidebar_visible and not self.is_pip:
            self.toggle_sidebar()
        self.set_event_filter("gallery")

    def set_event_filter(self, key: str) -> None:
        self.active_filter = key
        self.visible_limit = 20
        for k, btn in self.filter_buttons.items():
            btn.configure(
                fg_color=C_ARCHIVE if k == key else "transparent",
                text_color=C_TEXT if k == key else C_TEXT_SUB,
            )
        self._render_events_list()

    def _render_events_list(self) -> None:
        for child in self.events_scroll.winfo_children():
            child.destroy()
        self._thumb_refs.clear()

        if self.active_filter == "gallery":
            self._render_gallery_list()
            return

        if self.active_filter == "camera":
            items = self.cam_events
            self.events_count_label.configure(text=f"{len(items)} интерв.")
            shown = items[: self.visible_limit]
            if not shown:
                ctk.CTkLabel(
                    self.events_scroll, text="Нет событий камеры", text_color=C_TEXT_MUTED, font=(FONT_FAMILY, 12)
                ).pack(pady=24)
                return
            for ce in shown:
                self._create_cam_event_card(ce)
        else:
            items = [e for e in self.call_events if e.is_missed] if self.active_filter == "missed" else self.call_events
            missed_total = sum(1 for e in self.call_events if e.is_missed)
            self.events_count_label.configure(text=f"{len(self.call_events)} • проп: {missed_total}")
            shown = items[: self.visible_limit]
            if not shown:
                ctk.CTkLabel(
                    self.events_scroll, text="Событий пока нет", text_color=C_TEXT_MUTED, font=(FONT_FAMILY, 12)
                ).pack(pady=24)
                return
            for ev in shown:
                self._create_call_event_card(ev)

        if len(items) > self.visible_limit:
            ctk.CTkButton(
                self.events_scroll,
                text=f"Показать ещё ({len(items) - self.visible_limit})",
                height=32, corner_radius=8, fg_color=C_CARD, hover_color=C_CARD_HOVER,
                border_width=1, border_color=C_BORDER, text_color=C_TEXT_SUB,
                font=(FONT_FAMILY, 11, "bold"), command=self._load_more_events,
            ).pack(fill="x", padx=6, pady=8)

    def _load_more_events(self) -> None:
        self.visible_limit += 20
        self._render_events_list()

    def _fast_btn(
        self,
        parent,
        text: str,
        command: Optional[Callable],
        bg: str = C_CARD_HOVER,
        fg: str = C_TEXT,
        hover_bg: str = "#2a344d",
        border_col: str = C_BORDER,
        disabled: bool = False,
    ) -> tk.Label:
        """Ultra-fast native flat button (~20x faster than CTkButton inside scroll lists)."""
        lbl = tk.Label(
            parent,
            text=f" {text} ",
            bg=bg,
            fg=fg,
            font=(FONT_FAMILY, 9, "bold" if not disabled else "normal"),
            padx=6,
            pady=3,
            highlightthickness=1,
            highlightbackground=border_col,
            cursor="arrow" if disabled else "hand2",
        )
        if not disabled and command:
            lbl.bind("<Button-1>", lambda _e: command())
            lbl.bind("<Enter>", lambda _e: lbl.configure(bg=hover_bg))
            lbl.bind("<Leave>", lambda _e: lbl.configure(bg=bg))
        return lbl

    def _create_call_event_card(self, ev: CallEvent) -> None:
        in_archive = (int(time.time()) - ev.timestamp) <= self.device_info.quota_seconds
        acc_id = str(self.active_account.get("id") or "")
        api = self.api
        cache_path = os.path.join(self.thumb_cache_dir, f"{acc_id}_{ev.timestamp}.jpg")
        has_cached_photo = os.path.exists(cache_path) and os.path.getsize(cache_path) > 500
        photo_available = in_archive or has_cached_photo

        card = tk.Frame(
            self.events_scroll, bg=C_CARD, highlightthickness=1, highlightbackground=C_BORDER, padx=8, pady=7
        )
        card.pack(fill="x", padx=3, pady=3)

        if photo_available:
            thumb_lbl = tk.Label(card, image=self._placeholder_tk, bg=C_CARD, bd=0, cursor="hand2")
            thumb_lbl.pack(side="left", padx=(0, 8))
            thumb_lbl.bind("<Button-1>", lambda _e: self._open_event_snapshot_modal(ev))
        else:
            thumb_lbl = tk.Label(
                card, text=">72ч", bg=C_TRACK, fg=C_TEXT_MUTED, font=(FONT_FAMILY, 9, "bold"),
                width=11, height=3, bd=0,
            )
            thumb_lbl.pack(side="left", padx=(0, 8))

        info = tk.Frame(card, bg=C_CARD)
        info.pack(side="left", fill="both", expand=True)

        top_row = tk.Frame(info, bg=C_CARD)
        top_row.pack(fill="x")

        badge_bg = "#35131f" if ev.is_missed else C_SUCCESS_BG
        badge_fg = "#fb7185" if ev.is_missed else "#34d399"
        badge_txt = "Пропущен" if ev.is_missed else "Принят"
        tk.Label(
            top_row, text=f" {badge_txt} ", bg=badge_bg, fg=badge_fg, font=(FONT_FAMILY, 8, "bold"), pady=1
        ).pack(side="left")

        tk.Label(
            info, text=fmt_human_time(ev.timestamp), bg=C_CARD, fg=C_TEXT,
            font=(FONT_FAMILY, 10, "bold"), anchor="w",
        ).pack(fill="x", pady=(3, 5))

        actions_row = tk.Frame(info, bg=C_CARD)
        actions_row.pack(fill="x")

        if photo_available:
            self._fast_btn(
                actions_row, "Фото", lambda: self._open_event_snapshot_modal(ev)
            ).pack(side="left", padx=(0, 4))

        if in_archive:
            def _play_video():
                self.seek_archive(ev.timestamp - 5)
                self.show_toast(f"Видео звонка ({fmt_human_time(ev.timestamp)})", accent=C_ARCHIVE)

            self._fast_btn(
                actions_row, "▶ Видео", _play_video,
                bg=C_ARCHIVE_BG, fg=C_ACCENT_TEXT, hover_bg="#1b3566", border_col=C_ARCHIVE,
            ).pack(side="left", padx=(0, 4))

            is_exp = (ev.timestamp - 10) in self._exporting_clips
            dl_lbl = self._fast_btn(
                actions_row, "..." if is_exp else "⬇ MP4", None,
                bg=C_CARD_HOVER, fg=C_TEXT_SUB,
            )
            dl_lbl.bind("<Button-1>", lambda _e, ts=ev.timestamp, b=dl_lbl, a=api: self._export_event_clip(ts - 10, 60, b, a))
            dl_lbl.configure(cursor="hand2")
            dl_lbl.pack(side="left")
        elif not photo_available:
            self._fast_btn(
                actions_row, "Архив истёк (>72ч)", None,
                bg=C_TRACK, fg=C_TEXT_MUTED, border_col="#1d2333", disabled=True,
            ).pack(side="left")
        else:
            self._fast_btn(
                actions_row, "Нет видео", None,
                bg=C_TRACK, fg=C_TEXT_MUTED, border_col="#1d2333", disabled=True,
            ).pack(side="left")

        if photo_available:
            self.thumb_executor.submit(self._load_thumbnail_worker, ev.timestamp, thumb_lbl, (90, 56), api, acc_id)

    def _create_cam_event_card(self, ce: CameraEvent) -> None:
        in_archive = (int(time.time()) - ce.timestamp) <= self.device_info.quota_seconds
        api = self.api
        card = tk.Frame(
            self.events_scroll, bg=C_CARD, highlightthickness=1, highlightbackground=C_BORDER, padx=10, pady=7
        )
        card.pack(fill="x", padx=3, pady=3)

        top = tk.Frame(card, bg=C_CARD)
        top.pack(fill="x", pady=(0, 5))

        mins = max(1, ce.duration // 60)
        tk.Label(
            top, text=fmt_human_time(ce.timestamp), bg=C_CARD, fg=C_TEXT, font=(FONT_FAMILY, 10, "bold"), anchor="w"
        ).pack(side="left")
        tk.Label(
            top, text=f" {mins} мин " if ce.duration >= 60 else f" {ce.duration} сек ",
            bg=C_TRACK, fg=C_TEXT_SUB, font=(FONT_FAMILY, 8, "bold"), pady=1,
        ).pack(side="right")

        actions_row = tk.Frame(card, bg=C_CARD)
        actions_row.pack(fill="x")

        if in_archive:
            self._fast_btn(
                actions_row, "Фото", lambda: self._open_timestamp_snapshot_modal(ce.timestamp, "Событие камеры")
            ).pack(side="left", padx=(0, 5))
            self._fast_btn(
                actions_row, "▶ Видео", lambda: self.seek_archive(ce.timestamp),
                bg=C_ARCHIVE_BG, fg=C_ACCENT_TEXT, hover_bg="#1b3566", border_col=C_ARCHIVE,
            ).pack(side="left", padx=(0, 5))
            dl_lbl = self._fast_btn(actions_row, "⬇ MP4", None, bg=C_CARD_HOVER, fg=C_TEXT_SUB)
            dl_lbl.bind("<Button-1>", lambda _e, ts=ce.timestamp, b=dl_lbl, a=api: self._export_event_clip(ts, 60, b, a))
            dl_lbl.configure(cursor="hand2")
            dl_lbl.pack(side="left")
        else:
            self._fast_btn(
                actions_row, "Архив истёк (>72ч)", None,
                bg=C_TRACK, fg=C_TEXT_MUTED, border_col="#1d2333", disabled=True,
            ).pack(side="left")

    def _export_event_clip(
        self, start_ts: int, duration_sec: int, btn_widget: ctk.CTkButton, api_override: Optional[DomruAPI] = None
    ) -> None:
        if start_ts in self._exporting_clips:
            return
        self._exporting_clips.add(start_ts)
        api = api_override or self.api
        try:
            btn_widget.configure(text="⏳...", state="disabled")
        except Exception:
            pass
        self.show_toast(f"Скачиваю {duration_sec}с клип из архива в фоне...", accent=C_ARCHIVE)

        def _worker():
            ok = False
            out_path = ""
            try:
                url, err = api.get_stream_url(timestamp=start_ts, light_stream=False, speed=1.0)
                if not url:
                    self.root.after(0, lambda: self.show_toast(f"Ошибка потока: {err}", accent=C_DOOR))
                    return
                dt = datetime.datetime.fromtimestamp(start_ts)
                fname = f"clip_{dt.strftime('%Y%m%d_%H%M%S')}.mp4"
                out_path = os.path.join(self.videos_dir, fname)
                cmd = ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error"]
                if url.lower().startswith("rtsp://"):
                    cmd += ["-rtsp_transport", "tcp"]
                cmd += ["-i", url, "-t", str(duration_sec), "-c", "copy", "-movflags", "+faststart", out_path]
                creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
                proc = subprocess.run(
                    cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    timeout=duration_sec + 35, creationflags=creationflags,
                )
                ok = proc.returncode == 0 and os.path.exists(out_path) and os.path.getsize(out_path) > 2048
            except Exception as e:
                self.root.after(0, lambda err=e: self.show_toast(f"Ошибка ffmpeg: {err}", accent=C_DOOR))
            finally:
                self._exporting_clips.discard(start_ts)

            def _done():
                try:
                    if btn_widget.winfo_exists():
                        if isinstance(btn_widget, tk.Label):
                            btn_widget.configure(
                                text=" ✓ MP4 " if ok else " ⬇ MP4 ",
                                fg=C_SUCCESS if ok else C_TEXT_SUB,
                                state="normal",
                            )
                        else:
                            btn_widget.configure(text="✓ MP4" if ok else "MP4", state="normal")
                except Exception:
                    pass
                if ok:
                    self.show_toast(f"Клип сохранён: {os.path.basename(out_path)}", accent=C_SUCCESS, show_folder=True)
                    if self.active_filter == "gallery":
                        self._render_events_list()
                else:
                    self.show_toast("Не удалось скачать клип из архива", accent=C_DOOR)

            if self.running:
                self.root.after(0, _done)

        threading.Thread(target=_worker, daemon=True).start()

    # ------------------------------------------------------------------ BUILT-IN GALLERY
    def _render_gallery_list(self) -> None:
        files: List[Tuple[float, str, str]] = []
        for kind, folder, exts in [
            ("photo", self.shots_dir, (".jpg", ".jpeg", ".png")),
            ("video", self.videos_dir, (".mp4", ".mkv", ".avi")),
        ]:
            if not os.path.isdir(folder):
                continue
            for name in os.listdir(folder):
                if name.lower().endswith(exts):
                    fp = os.path.join(folder, name)
                    try:
                        files.append((os.path.getmtime(fp), kind, fp))
                    except OSError:
                        pass

        files.sort(key=lambda x: x[0], reverse=True)
        self.events_count_label.configure(text=f"{len(files)} файл.")

        if not files:
            ctk.CTkLabel(
                self.events_scroll,
                text="Галерея пуста.\nДелайте скриншоты (S), записывайте (R)\nили скачивайте клипы из событий!",
                text_color=C_TEXT_MUTED, font=(FONT_FAMILY, 11), justify="center",
            ).pack(pady=32)
            return

        for mtime, kind, fp in files[: self.visible_limit]:
            self._create_gallery_card(mtime, kind, fp)

        if len(files) > self.visible_limit:
            ctk.CTkButton(
                self.events_scroll,
                text=f"Показать ещё ({len(files) - self.visible_limit})",
                height=30, corner_radius=8, fg_color=C_CARD, hover_color=C_CARD_HOVER,
                border_width=1, border_color=C_BORDER, text_color=C_TEXT_SUB,
                font=(FONT_FAMILY, 11, "bold"), command=self._load_more_events,
            ).pack(fill="x", padx=6, pady=8)

    def _create_gallery_card(self, mtime: float, kind: str, full_path: str) -> None:
        card = ctk.CTkFrame(
            self.events_scroll, fg_color=C_CARD, corner_radius=12, border_width=1, border_color=C_BORDER
        )
        card.pack(fill="x", padx=3, pady=4)

        inner = ctk.CTkFrame(card, fg_color="transparent")
        inner.pack(fill="x", padx=8, pady=8)

        if kind == "photo":
            thumb = self._placeholder_thumb
            try:
                with open(full_path, "rb") as f:
                    thumb = make_rounded_thumbnail(f.read(), size=(84, 54), radius=8)
                    self._thumb_refs.append(thumb)
            except Exception:
                pass
            lbl = ctk.CTkLabel(inner, text="", image=thumb, width=84, height=54, cursor="hand2")
            lbl.pack(side="left", padx=(0, 8))
            lbl.bind("<Button-1>", lambda _e, p=full_path: self._open_gallery_file(kind, p))
        else:
            badge = ctk.CTkFrame(
                inner, fg_color=C_ARCHIVE_BG, corner_radius=8, border_width=1, border_color=C_ARCHIVE,
                width=84, height=54, cursor="hand2",
            )
            badge.pack(side="left", padx=(0, 8))
            badge.pack_propagate(False)
            fl = ctk.CTkLabel(
                badge, text=" MP4", image=self.icons.get("film", 16, "#93c5fd"), compound="left",
                font=(FONT_FAMILY, 11, "bold"), text_color=C_ACCENT_TEXT,
            )
            fl.pack(expand=True)
            badge.bind("<Button-1>", lambda _e, p=full_path: self._open_gallery_file(kind, p))
            fl.bind("<Button-1>", lambda _e, p=full_path: self._open_gallery_file(kind, p))

        info = ctk.CTkFrame(inner, fg_color="transparent")
        info.pack(side="left", fill="both", expand=True)

        fsize = fmt_file_size(os.path.getsize(full_path)) if os.path.exists(full_path) else ""
        ctk.CTkLabel(
            info, text=fmt_human_time(int(mtime)), font=(FONT_FAMILY, 11, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x")
        ctk.CTkLabel(
            info, text=f"{'Фото' if kind == 'photo' else 'Видео MP4'} • {fsize}",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w",
        ).pack(fill="x", pady=(1, 5))

        row = ctk.CTkFrame(info, fg_color="transparent")
        row.pack(fill="x")

        ctk.CTkButton(
            row, text="Открыть", width=76, height=24, corner_radius=6,
            fg_color=C_ARCHIVE_BG if kind == "video" else C_CARD_HOVER,
            hover_color="#1b3566" if kind == "video" else "#2a344d",
            border_width=1, border_color=C_ARCHIVE if kind == "video" else C_BORDER,
            text_color=C_ACCENT_TEXT if kind == "video" else C_TEXT,
            font=(FONT_FAMILY, 10, "bold"),
            command=lambda k=kind, p=full_path: self._open_gallery_file(k, p),
        ).pack(side="left", padx=(0, 4))

        ctk.CTkButton(
            row, text="", image=self.icons.get("folder", 12, C_TEXT_SUB), width=28, height=24, corner_radius=6,
            fg_color=C_CARD_HOVER, hover_color="#2a344d", border_width=1, border_color=C_BORDER,
            command=lambda p=full_path: self._reveal_in_explorer(p),
        ).pack(side="left", padx=(0, 4))

        ctk.CTkButton(
            row, text="", image=self.icons.get("trash", 12, "#fb7185"), width=28, height=24, corner_radius=6,
            fg_color="#2a141c", hover_color="#451926", border_width=1, border_color="#4c1d2d",
            command=lambda p=full_path: self._delete_gallery_file(p),
        ).pack(side="left")

    def _open_gallery_file(self, kind: str, full_path: str) -> None:
        if not os.path.exists(full_path):
            self._render_events_list()
            return
        if kind == "photo":
            try:
                with open(full_path, "rb") as f:
                    data = f.read()
                SnapshotModal(
                    self.root, jpeg_bytes=data, title_text=os.path.basename(full_path),
                    subtitle_text=fmt_human_time(int(os.path.getmtime(full_path))),
                    on_save=None, on_jump_archive=None,
                )
            except Exception as e:
                self.show_toast(f"Не удалось открыть фото: {e}", accent=C_DOOR)
        else:
            try:
                os.startfile(full_path)
            except Exception as e:
                self.show_toast(f"Не удалось открыть видео: {e}", accent=C_DOOR)

    def _reveal_in_explorer(self, full_path: str) -> None:
        try:
            subprocess.Popen(["explorer", "/select,", os.path.normpath(full_path)])
        except Exception:
            self.open_captures_folder()

    def _delete_gallery_file(self, full_path: str) -> None:
        try:
            os.remove(full_path)
            self.show_toast(f"Удалено: {os.path.basename(full_path)}", accent=C_TEXT_SUB)
        except Exception as e:
            self.show_toast(f"Ошибка удаления: {e}", accent=C_DOOR)
        self._render_events_list()

    # ------------------------------------------------------------------ SNAPSHOTS
    def _get_cached_or_fetch_snapshot(
        self,
        ts: int,
        save_disk: bool = True,
        api_override: Optional[DomruAPI] = None,
        cache_prefix: Optional[str] = None,
    ) -> Optional[bytes]:
        prefix = cache_prefix or str(self.active_account.get("id") or "acc_1")
        cache_path = os.path.join(self.thumb_cache_dir, f"{prefix}_{ts}.jpg")
        if os.path.exists(cache_path):
            try:
                with open(cache_path, "rb") as f:
                    data = f.read()
                if len(data) > 500:
                    return data
            except Exception:
                pass
        api = api_override or self.api
        data = api.get_snapshot(timestamp=ts, quota_seconds=self.device_info.quota_seconds)
        if data and save_disk:
            try:
                with open(cache_path, "wb") as f:
                    f.write(data)
            except Exception:
                pass
        return data

    def _load_thumbnail_worker(
        self,
        ts: int,
        label_widget: Any,
        size: Tuple[int, int] = (90, 56),
        api_override: Optional[DomruAPI] = None,
        cache_prefix: Optional[str] = None,
    ) -> None:
        data = self._get_cached_or_fetch_snapshot(ts, api_override=api_override, cache_prefix=cache_prefix)
        if not data or not self.running:
            return
        try:
            # PIL-only work on worker thread; NEVER construct ImageTk.PhotoImage off Tk main thread!
            ctk_thumb = make_rounded_thumbnail(data, size=size, radius=8)
            pil_img = ctk_thumb._light_image
        except Exception:
            return

        def _apply():
            try:
                if label_widget.winfo_exists():
                    if isinstance(label_widget, tk.Label):
                        tk_thumb = ImageTk.PhotoImage(pil_img)
                        self._thumb_refs.append(tk_thumb)
                        label_widget.configure(image=tk_thumb)
                    else:
                        self._thumb_refs.append(ctk_thumb)
                        label_widget.configure(image=ctk_thumb)
            except Exception:
                pass

        self.root.after(0, _apply)

    def _open_event_snapshot_modal(self, ev: CallEvent) -> None:
        title = "Пропущенный звонок" if ev.is_missed else "Принятый звонок"
        self._open_timestamp_snapshot_modal(ev.timestamp, title, jump_offset=-5)

    def _open_timestamp_snapshot_modal(self, ts: int, title: str, jump_offset: int = 0) -> None:
        self.show_toast("Загружаю снимок...", accent=C_ARCHIVE)
        api = self.api
        acc_id = str(self.active_account.get("id") or "")

        def _worker():
            data = self._get_cached_or_fetch_snapshot(ts, api_override=api, cache_prefix=acc_id)
            if not data:
                self.root.after(0, lambda: self.show_toast("Снимок недоступен для этого события", accent=C_AMBER))
                return
            in_archive = (int(time.time()) - ts) <= self.device_info.quota_seconds
            jump_cb = (lambda: self.seek_archive(ts + jump_offset)) if in_archive else None

            def _open():
                SnapshotModal(
                    self.root, jpeg_bytes=data, title_text=title, subtitle_text=fmt_human_time(ts),
                    on_save=lambda b: self._save_jpeg_bytes(b, prefix=f"snap_{ts}"), on_jump_archive=jump_cb,
                )

            self.root.after(0, _open)

        threading.Thread(target=_worker, daemon=True).start()

    # ------------------------------------------------------------------ CONTROLS & DOOR
    def open_door_for_account(self, acc_id: str) -> None:
        sip = self.sip_listeners.get(acc_id)
        if sip:
            sip.answer_and_hangup_active_call()
        if self.ringing_account_id == acc_id:
            self._hide_call_banner(hangup=False)
        api = self.account_apis.get(acc_id)
        if not api:
            return
        label = acc_id
        for a in self.cfg.get("accounts") or []:
            if a.get("id") == acc_id:
                label = str(a.get("label") or label)
                break

        def _worker():
            ok, msg = api.open_door()
            if ok:
                self.root.after(0, lambda: self.show_toast(f"Дверь открыта: {label}", accent=C_SUCCESS))
            else:
                self.root.after(0, lambda: self.show_toast(f"{label}: {msg}", accent=C_DOOR))

        threading.Thread(target=_worker, daemon=True).start()

    def on_open_door(self) -> None:
        if self.door_busy or not is_account_ready(self.active_account):
            return

        if self.cfg.get("confirm_open", False):
            now = time.time()
            if self._confirm_until is None or now > self._confirm_until:
                self._confirm_until = now + 3.0
                self.door_btn.configure(
                    text="Точно открыть?", fg_color=C_AMBER, hover_color="#d97706", text_color="#090b10"
                )
                self.root.after(3100, self._expire_confirm_door)
                return
            self._confirm_until = None

        self._execute_open_door()

    def _expire_confirm_door(self) -> None:
        if self._confirm_until and time.time() >= self._confirm_until and not self.door_busy:
            self._confirm_until = None
            self.door_btn.configure(
                text="Открыть" if self.is_pip else "Открыть дверь",
                fg_color=C_DOOR, hover_color=C_DOOR_HOVER, text_color="#ffffff",
            )

    def _execute_open_door(self) -> None:
        self.door_busy = True
        active_id = str(self.active_account.get("id") or "")
        sip = self.sip_listeners.get(active_id)
        if sip:
            sip.answer_and_hangup_active_call()
        self._hide_call_banner(hangup=True)
        api = self.api
        label = str(self.active_account.get("label") or self.device_info.name)
        self.door_btn.configure(
            text="Открываю...", image=self.icons.get("lock_open", 18, "#ffffff"),
            fg_color=C_SUCCESS, hover_color=C_SUCCESS_HOVER, text_color="#ffffff",
        )

        def _worker():
            ok, msg = api.open_door()
            if ok:
                self.root.after(0, lambda: self.show_toast(f"Дверь открыта: {label}", accent=C_SUCCESS))
                for sec in (3, 2, 1):
                    if not self.running:
                        return
                    self.root.after(0, lambda s=sec: self.door_btn.configure(text=f"Открыта ({s}с)"))
                    time.sleep(1.0)
            else:
                self.root.after(0, lambda: self.show_toast(msg, accent=C_DOOR))
                time.sleep(1.8)

            def _reset():
                self.door_busy = False
                self.door_btn.configure(
                    text="Открыть" if self.is_pip else "Открыть дверь",
                    image=self.icons.get("lock_closed", 18, "#ffffff"),
                    fg_color=C_DOOR, hover_color=C_DOOR_HOVER, text_color="#ffffff",
                )

            if self.running:
                self.root.after(0, _reset)

        threading.Thread(target=_worker, daemon=True).start()

    def toggle_mute(self) -> None:
        self.is_muted = not self.is_muted
        self.player.audio_set_mute(self.is_muted)
        self.mute_btn.configure(
            image=self.icons.get("volume_off" if self.is_muted else "volume_on", 16, C_DOOR if self.is_muted else C_TEXT)
        )
        if hasattr(self, "vol_pct_label"):
            self.vol_pct_label.configure(
                text="0%" if self.is_muted else f"{self.volume}%",
                text_color=C_DOOR if self.is_muted else C_TEXT_SUB,
            )

    def _on_volume_change(self, val: float) -> None:
        self.volume = int(round(val))
        if self.is_muted and self.volume > 0:
            self.is_muted = False
            self.player.audio_set_mute(False)
            self.mute_btn.configure(image=self.icons.get("volume_on", 16, C_TEXT))
        self.player.audio_set_volume(self.volume)
        if hasattr(self, "vol_pct_label"):
            self.vol_pct_label.configure(
                text="0%" if self.is_muted else f"{self.volume}%",
                text_color=C_DOOR if self.is_muted else C_TEXT_SUB,
            )

    def toggle_pause(self) -> None:
        self.is_paused = not self.is_paused
        self.player.set_pause(1 if self.is_paused else 0)
        self.play_btn.configure(image=self.icons.get("play" if self.is_paused else "pause", 16, C_TEXT))

    def cycle_speed(self) -> None:
        speeds = [1.0, 2.0, 4.0]
        idx = (speeds.index(self.archive_speed) + 1) % len(speeds) if self.archive_speed in speeds else 0
        self.archive_speed = speeds[idx]
        lbl = f"{int(self.archive_speed)}x"
        self.speed_btn.configure(
            text=lbl,
            text_color=C_ACCENT_TEXT if self.archive_speed > 1.0 else C_TEXT_SUB,
            border_color=C_ARCHIVE if self.archive_speed > 1.0 else C_BORDER,
        )
        if not self.is_live:
            self._start_stream_async(timestamp=self.archive_ts, speed=self.archive_speed)
        else:
            self.show_toast(f"Скорость {lbl} применится при просмотре архива", accent=C_ARCHIVE)

    def _on_root_configure(self, event) -> None:
        """Detect active window drag/move so Tkinter pauses Canvas pastes for 200fps OS dragging!"""
        if event.widget is not self.root:
            return
        pos = (event.x, event.y)
        if self._win_last_pos != (-9999, -9999) and pos != self._win_last_pos:
            self._win_dragging_until = time.monotonic() + 0.14
        self._win_last_pos = pos

    def _on_video_canvas_configure(self, event=None) -> None:
        if event is not None:
            sz = (event.width, event.height)
            if sz == self._vid_canvas_size:
                return
            self._vid_canvas_size = sz
        self._vid_dirty = True
        self.video_renderer.frame_event.set()

    def _video_composer_worker(self) -> None:
        """Background thread: runs 1080p PIL crop+resize completely OFF the Tkinter UI thread!"""
        last_composed_seq = -1
        last_composed_key: Optional[Tuple[int, int, float, float, float]] = None
        ev = self.video_renderer.frame_event
        while self.running:
            ev.wait(timeout=0.04)
            ev.clear()

            if not self.running or self.is_sleeping:
                time.sleep(0.06)
                continue

            # Skip composing during active OS window drag so CPU & GIL stay 100% free for WM_MOVE!
            if time.monotonic() < self._win_dragging_until:
                time.sleep(0.03)
                continue

            cw, ch = self._vid_canvas_size
            if cw < 24 or ch < 24:
                continue

            zoom = self.video_zoom
            pan_x = self.zoom_pan_x
            pan_y = self.zoom_pan_y
            seq = self.video_renderer.get_frame_seq()
            key = (cw, ch, round(zoom, 4), round(pan_x, 5), round(pan_y, 5))
            if seq == last_composed_seq and key == last_composed_key and not self._vid_dirty:
                continue

            frame = self.video_renderer.acquire_latest_frame()
            if frame is None:
                continue

            try:
                fseq, bw, bh, vw, vh, buf_ref = frame
                if bw <= 0 or bh <= 0 or vw <= 0 or vh <= 0:
                    continue

                aspect = vw / float(vh)
                if cw / float(ch) > aspect:
                    disp_h = ch
                    disp_w = max(2, int(round(ch * aspect)))
                else:
                    disp_w = cw
                    disp_h = max(2, int(round(cw / aspect)))
                ox = (cw - disp_w) // 2
                oy = (ch - disp_h) // 2
                self._vid_disp_rect = (ox, oy, disp_w, disp_h)

                if zoom <= 1.01:
                    crop_box = (0.0, 0.0, float(vw), float(vh))
                else:
                    crop_w = vw / zoom
                    crop_h = vh / zoom
                    half_x = 0.5 / zoom
                    half_y = 0.5 / zoom
                    px = max(half_x, min(1.0 - half_x, pan_x))
                    py = max(half_y, min(1.0 - half_y, pan_y))
                    x0 = max(0.0, min(vw - crop_w, px * vw - crop_w * 0.5))
                    y0 = max(0.0, min(vh - crop_h, py * vh - crop_h * 0.5))
                    crop_box = (x0, y0, x0 + crop_w, y0 + crop_h)

                src = Image.frombuffer("RGB", (bw, bh), buf_ref, "raw", "BGRX", 0, 1)
                rendered = src.resize((disp_w, disp_h), resample=Image.Resampling.BILINEAR, box=crop_box)

                mini_img: Optional[Image.Image] = None
                now = time.monotonic()
                if zoom > 1.01 and (now - self._last_minimap_frame_ts >= 0.14):
                    self._last_minimap_frame_ts = now
                    mini_img = src.resize(
                        (ZoomMinimapPanel.MAP_W, ZoomMinimapPanel.MAP_H),
                        resample=Image.Resampling.BILINEAR,
                        box=(0.0, 0.0, float(vw), float(vh)),
                    )

                with self._ready_frame_lock:
                    self._ready_frame = (fseq, cw, ch, disp_w, disp_h, rendered, mini_img)
                last_composed_seq = fseq
                last_composed_key = key
                self._vid_dirty = False
            except Exception:
                pass
            finally:
                self.video_renderer.release_read()

    def _video_render_loop(self) -> None:
        """Ultra-lightweight main-thread blitter: PhotoImage.paste (~1ms) + 0ms during window drag!"""
        if not self.running:
            return
        if self.is_sleeping:
            self.root.after(120, self._video_render_loop)
            return

        now = time.monotonic()
        dt = min(0.05, max(0.008, now - self._last_anim_ts))
        self._last_anim_ts = now

        # Ensure canvas size is known on first tick
        if self._vid_canvas_size == (0, 0):
            cw = self.video_canvas.winfo_width()
            ch = self.video_canvas.winfo_height()
            if cw >= 24 and ch >= 24:
                self._vid_canvas_size = (cw, ch)
                self.video_renderer.frame_event.set()

        # Smooth exponential easing toward target zoom & pan (silky 60fps glide!)
        animating = False
        dz = self._target_zoom - self.video_zoom
        dx = self._target_pan_x - self.zoom_pan_x
        dy = self._target_pan_y - self.zoom_pan_y
        if abs(dz) > 0.0025 or abs(dx) > 0.0004 or abs(dy) > 0.0004:
            animating = True
            alpha = 1.0 - (0.0004 ** dt)
            self.video_zoom += dz * alpha
            self.zoom_pan_x += dx * alpha
            self.zoom_pan_y += dy * alpha
            if abs(self._target_zoom - self.video_zoom) <= 0.0025:
                self.video_zoom = self._target_zoom
            if abs(self._target_pan_x - self.zoom_pan_x) <= 0.0004:
                self.zoom_pan_x = self._target_pan_x
            if abs(self._target_pan_y - self.zoom_pan_y) <= 0.0004:
                self.zoom_pan_y = self._target_pan_y
            half_x = 0.5 / max(1.0, self.video_zoom)
            half_y = 0.5 / max(1.0, self.video_zoom)
            self.zoom_pan_x = max(half_x, min(1.0 - half_x, self.zoom_pan_x))
            self.zoom_pan_y = max(half_y, min(1.0 - half_y, self.zoom_pan_y))
            self._sync_zoom_ui()
            self._vid_dirty = True
            self.video_renderer.frame_event.set()

        # Zero main-thread Canvas work while user is actively dragging the window!
        if now >= self._win_dragging_until:
            ready = None
            with self._ready_frame_lock:
                if self._ready_frame is not None:
                    ready = self._ready_frame
                    self._ready_frame = None
            if ready is not None:
                self._blit_ready_frame(ready)
        else:
            # Keep event armed so the moment dragging stops, latest frame pops in immediately
            self.video_renderer.frame_event.set()

        self.root.after(16 if animating else 24, self._video_render_loop)

    def _blit_ready_frame(
        self, ready: Tuple[int, int, int, int, int, Image.Image, Optional[Image.Image]]
    ) -> None:
        try:
            fseq, cw, ch, disp_w, disp_h, rendered, mini_img = ready
            cx = cw // 2
            cy = ch // 2
            if self._vid_photo_ref is None or self._vid_photo_size != (disp_w, disp_h):
                self._vid_photo_ref = ImageTk.PhotoImage(rendered)
                self._vid_photo_size = (disp_w, disp_h)
                if self._vid_canvas_item is None:
                    self._vid_canvas_item = self.video_canvas.create_image(
                        cx, cy, anchor="center", image=self._vid_photo_ref
                    )
                else:
                    self.video_canvas.itemconfigure(self._vid_canvas_item, image=self._vid_photo_ref)
                    self.video_canvas.coords(self._vid_canvas_item, cx, cy)
                self._vid_canvas_center = (cx, cy)
            else:
                # Fast in-place pixel blit (~1.1ms, zero Tcl allocation/GC churn!)
                self._vid_photo_ref.paste(rendered)
                if self._vid_canvas_center != (cx, cy) and self._vid_canvas_item is not None:
                    self.video_canvas.coords(self._vid_canvas_item, cx, cy)
                    self._vid_canvas_center = (cx, cy)

            if mini_img is not None and hasattr(self, "zoom_panel") and self.zoom_panel._visible:
                self.zoom_panel.update_live_frame(mini_img)

            self._vid_last_seq = fseq
            self._last_render_ts = time.monotonic()
        except Exception:
            pass

    def _on_video_drag_start(self, event) -> None:
        if self.video_zoom <= 1.01:
            self._vid_drag_origin = None
            return
        self._vid_drag_origin = (event.x_root, event.y_root, self.zoom_pan_x, self.zoom_pan_y)

    def _on_video_drag_move(self, event) -> None:
        if not self._vid_drag_origin or self.video_zoom <= 1.01:
            return
        ox, oy, px0, py0 = self._vid_drag_origin
        _, _, disp_w, disp_h = self._vid_disp_rect
        dx = (event.x_root - ox) / max(1.0, disp_w * self.video_zoom)
        dy = (event.y_root - oy) / max(1.0, disp_h * self.video_zoom)
        self._set_zoom_pan(px0 - dx, py0 - dy)

    def _on_video_drag_end(self, _event) -> None:
        self._vid_drag_origin = None

    def _on_ctrl_wheel_zoom(self, event) -> None:
        if self.is_sleeping or self.view_mode == "grid":
            return
        try:
            if event.widget.winfo_toplevel() is not self.root:
                return
        except Exception:
            pass
        # Finer multiplicative step + smooth 60fps easing toward cursor
        factor = 1.12 if getattr(event, "delta", 0) > 0 else (1.0 / 1.12)
        old_zoom = self._target_zoom
        new_zoom = max(1.0, min(5.0, old_zoom * factor))
        if new_zoom < 1.03 and factor < 1.0:
            new_zoom = 1.0

        # Anchor zoom smoothly toward mouse cursor position over the video (center if hovering zoom HUD)
        anchor_mx, anchor_my = 0.5, 0.5
        try:
            on_hud = hasattr(self, "zoom_panel") and str(event.widget).startswith(str(self.zoom_panel))
            if not on_hud:
                ox, oy, disp_w, disp_h = self._vid_disp_rect
                rel_x = event.x_root - self.video_canvas.winfo_rootx() - ox
                rel_y = event.y_root - self.video_canvas.winfo_rooty() - oy
                if 0 <= rel_x <= disp_w and 0 <= rel_y <= disp_h and disp_w > 10 and disp_h > 10:
                    anchor_mx = rel_x / float(disp_w)
                    anchor_my = rel_y / float(disp_h)
        except Exception:
            pass

        if new_zoom > 1.01:
            src_x = self._target_pan_x + (anchor_mx - 0.5) / max(1.0, old_zoom)
            src_y = self._target_pan_y + (anchor_my - 0.5) / max(1.0, old_zoom)
            half_x = 0.5 / new_zoom
            half_y = 0.5 / new_zoom
            self._target_pan_x = max(half_x, min(1.0 - half_x, src_x - (anchor_mx - 0.5) / new_zoom))
            self._target_pan_y = max(half_y, min(1.0 - half_y, src_y - (anchor_my - 0.5) / new_zoom))

        self.set_video_zoom(new_zoom, animate=True)

    def set_video_zoom(self, level: float, animate: bool = True) -> None:
        was_zoomed = self.video_zoom > 1.01 or self._target_zoom > 1.01
        target = max(1.0, min(5.0, float(level)))
        if target <= 1.01:
            target = 1.0
            self._target_pan_x = 0.5
            self._target_pan_y = 0.5
        else:
            half_x = 0.5 / target
            half_y = 0.5 / target
            self._target_pan_x = max(half_x, min(1.0 - half_x, self._target_pan_x))
            self._target_pan_y = max(half_y, min(1.0 - half_y, self._target_pan_y))
            if not was_zoomed:
                self._last_minimap_frame_ts = 0.0  # Refresh live minimap immediately!

        self._target_zoom = target
        if not animate:
            self.video_zoom = target
            self.zoom_pan_x = self._target_pan_x
            self.zoom_pan_y = self._target_pan_y
            self._sync_zoom_ui()
            self._vid_dirty = True
            self.video_renderer.frame_event.set()
        else:
            self._last_anim_ts = time.monotonic()
            self._sync_zoom_ui()
            self._vid_dirty = True
            self.video_renderer.frame_event.set()

    def _set_zoom_pan(self, px: float, py: float) -> None:
        if self.video_zoom <= 1.01 and self._target_zoom <= 1.01:
            return
        z = max(self.video_zoom, self._target_zoom)
        half_x = 0.5 / z
        half_y = 0.5 / z
        clamped_x = max(half_x, min(1.0 - half_x, px))
        clamped_y = max(half_y, min(1.0 - half_y, py))
        self.zoom_pan_x = clamped_x
        self.zoom_pan_y = clamped_y
        self._target_pan_x = clamped_x
        self._target_pan_y = clamped_y
        if hasattr(self, "zoom_panel"):
            self.zoom_panel.show_state(self.video_zoom, self.zoom_pan_x, self.zoom_pan_y)
        self._vid_dirty = True
        self.video_renderer.frame_event.set()

    def reset_video_zoom(self) -> None:
        self.set_video_zoom(1.0, animate=True)

    def cycle_video_zoom(self) -> None:
        levels = [1.0, 1.5, 2.5, 4.0]
        next_lvl = 1.0
        for lv in levels:
            if lv > self._target_zoom + 0.05:
                next_lvl = lv
                break
        self.set_video_zoom(next_lvl, animate=True)

    def _sync_zoom_ui(self) -> None:
        show_z = max(self.video_zoom, self._target_zoom) if self._target_zoom > 1.01 else self.video_zoom
        active = show_z > 1.01
        lbl = f"{self.video_zoom:.1f}x" if self.video_zoom > 1.01 else "1x"
        if lbl != self._last_vzoom_lbl:
            self._last_vzoom_lbl = lbl
            self.vzoom_btn.configure(
                text=lbl,
                fg_color=C_ARCHIVE_BG if active else C_CARD,
                border_color=C_ARCHIVE if active else C_BORDER,
                text_color=C_ACCENT_TEXT if active else C_TEXT_SUB,
                image=self.icons.get("zoom", 13, "#93c5fd" if active else C_TEXT_SUB),
            )
            try:
                self.video_canvas.configure(cursor="fleur" if active else "arrow")
            except Exception:
                pass
        if hasattr(self, "zoom_panel"):
            if active and not self.is_pip and self.view_mode != "grid":
                self.zoom_panel.show_state(self.video_zoom, self.zoom_pan_x, self.zoom_pan_y)
            else:
                self.zoom_panel.hide()

    def toggle_quality(self) -> None:
        self.light_stream = not self.light_stream
        self.cfg["light_stream"] = self.light_stream
        try:
            save_config(self.cfg)
        except Exception:
            pass
        is_hd = not self.light_stream
        self.quality_btn.configure(
            text="HD" if is_hd else "SD",
            fg_color=C_ARCHIVE_BG if is_hd else C_CARD,
            border_color=C_ARCHIVE if is_hd else C_BORDER,
            text_color=C_ACCENT_TEXT if is_hd else C_TEXT_SUB,
        )
        quota_h = max(1, self.device_info.quota_seconds // 3600)
        self.subtitle_label.configure(text=f"Дом.ру • Архив {quota_h}ч • {'HD' if is_hd else 'SD'}")
        self.show_toast(f"Переключение на {'HD (высокое)' if is_hd else 'SD (быстрый поток)'}...", accent=C_ARCHIVE)
        if self.is_live:
            self._start_stream_async(timestamp=None, speed=-1.0)
        else:
            self._start_stream_async(timestamp=self.archive_ts, speed=self.archive_speed)
        for tile in self.extra_tiles:
            tile.light_stream = self.light_stream
            tile.start_live()

    def toggle_courier_mode(self) -> None:
        if self.courier_until and time.time() < self.courier_until:
            self.courier_until = None
            self.show_toast("Режим курьера выключен", accent=C_TEXT_SUB)
        else:
            mins = int(self.cfg.get("courier_mode_minutes", 15))
            self.courier_until = time.time() + mins * 60
            self.show_toast(
                f"Режим курьера включён на {mins} мин: следующий звонок откроет дверь автоматически",
                accent=C_AMBER,
            )
        self._update_courier_ui()

    def _update_courier_ui(self) -> None:
        active = self.courier_until is not None and time.time() < self.courier_until
        if active:
            rem = int(self.courier_until - time.time())
            mm, ss = divmod(max(0, rem), 60)
            self.courier_btn.configure(
                text=f"{mm:02d}:{ss:02d}",
                image=self.icons.get("courier", 15, C_AMBER),
                fg_color=C_AMBER_BG, border_color=C_AMBER, text_color=C_AMBER,
            )
        else:
            self.courier_until = None
            self.courier_btn.configure(
                text="Курьер",
                image=self.icons.get("courier", 15, C_TEXT_SUB),
                fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT_SUB,
            )

    def _set_timeline_zoom(self, hours: int) -> None:
        self.timeline.set_window_hours(hours)
        for h, btn in self.zoom_buttons.items():
            btn.configure(
                fg_color=C_ARCHIVE if h == hours else "transparent",
                text_color=C_TEXT if h == hours else C_TEXT_SUB,
            )

    # ------------------------------------------------------------------ CAPTURE (SHOT & MP4)
    def take_screenshot(self) -> None:
        stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        mode_tag = "live" if self.is_live else f"arch_{self.archive_ts}"
        out_path = os.path.join(self.shots_dir, f"domru_{mode_tag}_{stamp}.png")

        # Grab exact full-resolution frame directly from vmem renderer (instant, lossless, zero OSD!)
        frame_img = self.video_renderer.get_latest_pil_image()
        if frame_img is not None:
            try:
                frame_img.save(out_path, format="PNG")
                self.show_toast(f"Скриншот сохранён: {os.path.basename(out_path)}", accent=C_SUCCESS, show_folder=True)
                if self.active_filter == "gallery":
                    self.root.after(150, self._render_events_list)
                return
            except Exception:
                pass

        api = self.api

        def _worker():
            ts = None if self.is_live else self.archive_ts
            data = api.get_snapshot(timestamp=ts, quota_seconds=self.device_info.quota_seconds)
            if data:
                self.root.after(0, lambda: self._save_jpeg_bytes(data, prefix=mode_tag))
            else:
                self.root.after(0, lambda: self.show_toast("Не удалось сделать скриншот", accent=C_DOOR))

        threading.Thread(target=_worker, daemon=True).start()

    def _save_jpeg_bytes(self, data: bytes, prefix: str = "snap") -> None:
        stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        out_path = os.path.join(self.shots_dir, f"domru_{prefix}_{stamp}.jpg")
        try:
            with open(out_path, "wb") as f:
                f.write(data)
            self.show_toast(f"Фото сохранено: {os.path.basename(out_path)}", accent=C_SUCCESS, show_folder=True)
            if self.active_filter == "gallery":
                self._render_events_list()
        except Exception as e:
            self.show_toast(f"Ошибка сохранения: {e}", accent=C_DOOR)

    def toggle_recording(self) -> None:
        if self.rec_process is not None:
            self._stop_recording()
        elif not self._rec_starting:
            self._start_recording()

    def _start_recording(self) -> None:
        self._rec_starting = True
        self.show_toast("Запуск записи MP4...", accent=C_ARCHIVE)
        api = self.api

        def _worker():
            try:
                ts = None if self.is_live else self.archive_ts
                spd = -1.0 if self.is_live else self.archive_speed
                url, err = api.get_stream_url(timestamp=ts, light_stream=False, speed=spd)
                if not url:
                    url = self.current_rtsp_url
                if not url:
                    self.root.after(0, lambda e_msg=err: self.show_toast(f"Не удалось начать запись: {e_msg}", accent=C_DOOR))
                    return

                stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
                out_path = os.path.join(self.videos_dir, f"domru_{stamp}.mp4")
                cmd = ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error"]
                if url.lower().startswith("rtsp://"):
                    cmd += ["-rtsp_transport", "tcp"]
                cmd += ["-i", url, "-c", "copy", "-movflags", "+faststart", out_path]
                try:
                    creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
                    proc = subprocess.Popen(
                        cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                        creationflags=creationflags,
                    )
                    self.rec_process = proc
                    self.rec_start_time = time.time()
                    self.rec_output_path = out_path
                    self.root.after(0, self._update_rec_ui)
                    self.root.after(0, lambda: self.show_toast("Идёт запись HD-видео (без потери качества)", accent=C_LIVE))
                except FileNotFoundError:
                    self.root.after(0, lambda: self.show_toast("ffmpeg не найден в PATH", accent=C_DOOR))
                except Exception as e:
                    self.root.after(0, lambda err_msg=str(e): self.show_toast(f"Ошибка ffmpeg: {err_msg}", accent=C_DOOR))
            finally:
                self._rec_starting = False

        threading.Thread(target=_worker, daemon=True).start()

    def _stop_recording(self) -> None:
        proc = self.rec_process
        out_path = self.rec_output_path
        self.rec_process = None
        self.rec_start_time = None
        self._update_rec_ui()

        def _finalize():
            if proc and proc.poll() is None:
                try:
                    if proc.stdin:
                        proc.stdin.write(b"q\n")
                        proc.stdin.flush()
                    proc.wait(timeout=4.0)
                except Exception:
                    try:
                        proc.terminate()
                    except Exception:
                        pass
            if out_path and os.path.exists(out_path) and os.path.getsize(out_path) > 1024:
                self.root.after(
                    0,
                    lambda: (
                        self.show_toast(f"Видео сохранено: {os.path.basename(out_path)}", accent=C_SUCCESS, show_folder=True),
                        self._render_events_list() if self.active_filter == "gallery" else None,
                    ),
                )
            else:
                self.root.after(0, lambda: self.show_toast("Запись остановлена (файл пуст)", accent=C_AMBER))

        threading.Thread(target=_finalize, daemon=True).start()

    def _update_rec_ui(self) -> None:
        if self.rec_process is not None and self.rec_start_time is not None:
            elapsed = int(time.time() - self.rec_start_time)
            mm, ss = divmod(elapsed, 60)
            self.rec_btn.configure(
                text=f"{mm:02d}:{ss:02d}",
                image=self.icons.get("stop_rec", 15, "#ffffff"),
                fg_color=C_LIVE, hover_color="#dc2626", border_color=C_LIVE, text_color="#ffffff",
            )
        else:
            self.rec_btn.configure(
                text="Запись",
                image=self.icons.get("record", 15, C_LIVE),
                fg_color=C_CARD, hover_color=C_CARD_HOVER, border_color=C_BORDER, text_color=C_TEXT,
            )

    def open_captures_folder(self) -> None:
        try:
            os.startfile(self.captures_dir)
        except Exception:
            pass

    # ------------------------------------------------------------------ SETTINGS, UPDATES, TRAY & MODES
    def _check_updates_silent_async(self) -> None:
        if not self.running:
            return

        def _worker():
            info = check_for_updates(self.base_dir, self.cfg)
            if not self.running or not info.ok:
                return
            if info.has_update:
                msg = f"Доступно обновление с GitHub ({info.remote_ref}): {info.summary[:50]}"
                self.root.after(
                    0,
                    lambda: self.show_toast(
                        msg, accent=C_ARCHIVE, action_text="Обновления",
                        action_cmd=lambda: self.open_settings(initial_section="updates"),
                        duration_ms=8000,
                    ),
                )

        threading.Thread(target=_worker, daemon=True).start()

    def open_settings(self, add_new_account: bool = False, initial_section: Optional[str] = None) -> None:
        SettingsModal(
            self.root, self.cfg, self.script_path,
            on_save=self._apply_settings,
            add_new_account=add_new_account,
            initial_section=initial_section,
            on_restart=self.restart_app,
        )

    def _schedule_feedback_prompt_if_needed(self) -> None:
        if getattr(self, "_feedback_prompt_scheduled", False):
            return
        if not is_config_ready(self.cfg):
            return
        if str(self.cfg.get("feedback_survey_seen_version") or "") == FEEDBACK_SURVEY_VERSION:
            return
        self._feedback_prompt_scheduled = True
        self.root.after(2800, self._maybe_show_feedback_survey)

    def _maybe_show_feedback_survey(self) -> None:
        if not self.running or self.is_sleeping or not is_config_ready(self.cfg):
            self._feedback_prompt_scheduled = False
            return
        if str(self.cfg.get("feedback_survey_seen_version") or "") == FEEDBACK_SURVEY_VERSION:
            return
        self.open_feedback_survey(is_auto_prompt=True)

    def open_feedback_survey(self, is_auto_prompt: bool = False) -> None:
        existing = getattr(self, "_feedback_modal", None)
        if existing is not None:
            try:
                if existing.winfo_exists():
                    existing.lift()
                    existing.focus_force()
                    return
            except Exception:
                pass

        def _on_done(submitted: bool) -> None:
            self._feedback_modal = None
            if str(self.cfg.get("feedback_survey_seen_version") or "") != FEEDBACK_SURVEY_VERSION:
                self.cfg["feedback_survey_seen_version"] = FEEDBACK_SURVEY_VERSION
                save_config(self.cfg)
            if submitted:
                self.show_toast("Спасибо за отзыв!", accent=C_SUCCESS)

        self._feedback_modal = FeedbackModal(self.root, is_auto_prompt=is_auto_prompt, on_done=_on_done)

    def restart_app(self, relaunch_self: bool = True) -> None:
        """Cleanly release single-instance mutex, optionally relaunch, and force-exit cleanly."""
        exe_path = os.path.join(self.base_dir, "DomruIntercomPro-Windows.exe")
        if not os.path.exists(exe_path):
            exe_path = os.path.join(self.base_dir, "DomruIntercom.exe")
        if getattr(sys, "frozen", False):
            cmd = [sys.executable]
        elif os.path.exists(exe_path):
            cmd = [exe_path]
        else:
            pyw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
            runner = pyw if os.path.exists(pyw) else sys.executable
            cmd = [runner, self.script_path]

        # Release mutex BEFORE spawning child so SingleInstanceGuard won't block relaunch!
        try:
            if self.instance_guard:
                self.instance_guard.release()
                self.instance_guard = None
        except Exception:
            pass
        if relaunch_self:
            try:
                creationflags = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NO_WINDOW", 0)
                subprocess.Popen(cmd, cwd=self.base_dir, creationflags=creationflags)
            except Exception:
                pass
        self.quit_app()

    def _apply_settings(self, new_cfg: Dict[str, Any], creds_changed: bool = False, silent: bool = False) -> None:
        prev_light = self.light_stream
        self.cfg = new_cfg
        save_config(self.cfg)
        self._rebuild_api_registry()
        self._refresh_account_switcher_ui()
        new_light = bool(self.cfg.get("light_stream", False))
        if new_light != prev_light:
            self.light_stream = new_light
            self.quality_btn.configure(
                text="SD" if self.light_stream else "HD",
                text_color=C_TEXT_SUB if self.light_stream else C_ACCENT_TEXT,
            )
            for tile in self.extra_tiles:
                tile.light_stream = self.light_stream
                if not self.is_sleeping:
                    tile.start_live()
            if not creds_changed and not self.is_sleeping and is_config_ready(self.cfg):
                if self.is_live:
                    self.switch_to_live()
                else:
                    self._start_stream_async(timestamp=self.archive_ts, speed=self.archive_speed)
        if not silent:
            self.show_toast("Настройки и аккаунты сохранены", accent=C_SUCCESS)
        if creds_changed:
            if is_config_ready(self.cfg):
                self.timeline.clear_preview_cache()
                self._apply_view_mode_layout()
                threading.Thread(target=self._bootstrap_active_account, daemon=True).start()
                threading.Thread(target=self._start_sip_listeners, daemon=True).start()
                self.switch_to_live()
            else:
                self._stop_sip_listeners()
                try:
                    self.player.stop()
                except Exception:
                    pass
                self._clear_extra_tiles()
                self._set_status_pill("error", "ТРЕБУЕТСЯ НАСТРОЙКА")

    def minimize_to_tray(self, silent: bool = False) -> None:
        self.timeline.hide_preview()
        if hasattr(self, "zoom_panel"):
            self.zoom_panel.hide()
        self.is_sleeping = True
        try:
            self.player.stop()
        except Exception:
            pass
        if hasattr(self, "video_renderer"):
            self.video_renderer.reset_frame_state()
        for tile in self.extra_tiles:
            try:
                tile.player.stop()
            except Exception:
                pass
        self.root.withdraw()
        if not silent and not self._tray_toast_shown:
            self._tray_toast_shown = True
            send_windows_toast(
                "Дом.ру Интерком свернут в трей",
                "Видео на паузе (0% CPU). Мониторинг звонков по всем аккаунтам активен.",
            )

    def restore_from_tray(self) -> None:
        was_sleeping = self.is_sleeping
        self.is_sleeping = False
        if not self._initial_layout_applied:
            self._initial_layout_applied = True
            self._apply_view_mode_layout()
        self.root.deiconify()
        try:
            self.root.state("normal")
        except Exception:
            pass
        self.root.lift()
        try:
            self.root.focus_force()
        except Exception:
            pass
        if was_sleeping and is_config_ready(self.cfg):
            if self.is_live:
                self.switch_to_live()
            else:
                self._start_stream_async(timestamp=self.archive_ts, speed=self.archive_speed)
            for tile in self.extra_tiles:
                tile.start_live()
        if self.video_zoom > 1.01 and hasattr(self, "zoom_panel") and self.view_mode != "grid":
            self._sync_zoom_ui()
        self._schedule_feedback_prompt_if_needed()

    def toggle_sidebar(self) -> None:
        if self.is_pip:
            self.toggle_pip()
            return
        self.sidebar_visible = not self.sidebar_visible
        if self.sidebar_visible:
            self.sidebar.pack(side="right", fill="y", before=self.stage)
            self.sidebar_divider.pack(side="right", fill="y", before=self.stage)
            self.sidebar_btn.configure(fg_color=C_CARD_HOVER, border_color=C_ARCHIVE)
        else:
            self.sidebar.pack_forget()
            self.sidebar_divider.pack_forget()
            self.sidebar_btn.configure(fg_color=C_CARD, border_color=C_BORDER)

    def toggle_topmost(self) -> None:
        self.is_topmost = not self.is_topmost
        self.root.attributes("-topmost", self.is_topmost)
        self.pin_btn.configure(
            fg_color=C_ARCHIVE_BG if self.is_topmost else C_CARD,
            border_color=C_ARCHIVE if self.is_topmost else C_BORDER,
            image=self.icons.get("pin", 16, "#93c5fd" if self.is_topmost else C_TEXT_SUB),
        )
        self.show_toast("Закреплено поверх всех окон" if self.is_topmost else "Закрепление снято", accent=C_ARCHIVE)

    def toggle_pip(self) -> None:
        self.timeline.hide_preview()
        self.is_pip = not self.is_pip
        if self.is_pip:
            if self.is_fullscreen:
                self.toggle_fullscreen()
            self._hide_toast()
            self._apply_view_mode_layout()  # Collapses grid to single active tile during PiP
            self.saved_geometry = self.root.geometry()
            self.header.pack_forget()
            self.header_divider.pack_forget()
            self.timeline_bar.pack_forget()
            self.timeline_divider.pack_forget()
            self.sidebar.pack_forget()
            self.sidebar_divider.pack_forget()
            self.dock_left.pack_forget()
            self.folder_btn.pack_forget()
            self.rec_btn.pack_forget()
            self.vol_slider.pack_forget()
            self.vol_pct_label.pack_forget()
            self.vol_wrap.pack_forget()
            self.vol_wrap.configure(width=38)
            self.vol_wrap.pack(side="right", padx=(0, 4), pady=9)
            self.dock.configure(height=54)
            self.door_btn.configure(width=118, height=34, text="Открыть")

            self._pip_exit_btn = ctk.CTkButton(
                self.dock, text="Развернуть", width=96, height=32, corner_radius=8,
                fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
                text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11, "bold"), command=self.toggle_pip,
            )
            self._pip_exit_btn.pack(side="left", padx=10, pady=11)

            self.root.minsize(360, 240)
            self.root.geometry("460x310")
            self.root.attributes("-topmost", True)
        else:
            if hasattr(self, "_pip_exit_btn") and self._pip_exit_btn.winfo_exists():
                self._pip_exit_btn.destroy()
            self.root.minsize(700, 470)
            self.root.geometry(self.saved_geometry)
            self.root.attributes("-topmost", self.is_topmost)

            self.header.pack(side="top", fill="x", before=self.workspace)
            self.header_divider.pack(side="top", fill="x", before=self.workspace)
            self.dock.configure(height=70)
            self.door_btn.configure(width=162, height=42, text="Открыть дверь")
            self.dock_left.pack(side="left", padx=(14, 6), fill="y", before=self.dock_mid)
            self.vol_wrap.pack_forget()
            self.shot_btn.pack_forget()
            self.folder_btn.pack(side="right", padx=2, pady=17)
            self.rec_btn.pack(side="right", padx=3, pady=17)
            self.shot_btn.pack(side="right", padx=3, pady=17)
            self.vol_wrap.pack(side="left", fill="x", expand=True, padx=(4, 6), pady=17)
            self.vol_pct_label.pack(side="right", padx=(2, 8), pady=2)
            self.vol_slider.pack(side="left", fill="x", expand=True, padx=(2, 4), pady=2)
            self.timeline_bar.pack(side="bottom", fill="x", before=self.video_outer)
            self.timeline_divider.pack(side="bottom", fill="x", before=self.video_outer)
            if self.sidebar_visible:
                self.sidebar.pack(side="right", fill="y", before=self.stage)
                self.sidebar_divider.pack(side="right", fill="y", before=self.stage)
            self._apply_view_mode_layout()

    def toggle_fullscreen(self) -> None:
        if self.is_pip:
            self.toggle_pip()
        self.is_fullscreen = not self.is_fullscreen
        self.root.attributes("-fullscreen", self.is_fullscreen)
        self.fs_btn.configure(
            fg_color=C_ARCHIVE_BG if self.is_fullscreen else C_CARD,
            border_color=C_ARCHIVE if self.is_fullscreen else C_BORDER,
        )

    def show_shortcuts(self) -> None:
        ShortcutsModal(self.root)

    # ------------------------------------------------------------------ STATUS & TICK
    def _set_status_pill(self, mode: str, text: str) -> None:
        if mode == "live":
            self.status_pill.configure(fg_color=C_LIVE_BG, border_color="#5c1d28")
            self.status_dot.configure(text_color=C_LIVE)
            self.status_pill_text.configure(text=text, text_color="#fca5a5")
        elif mode == "archive":
            self.status_pill.configure(fg_color=C_ARCHIVE_BG, border_color="#1d4ed8")
            self.status_dot.configure(text_color=C_ARCHIVE)
            self.status_pill_text.configure(text=text, text_color=C_ACCENT_TEXT)
        elif mode == "error":
            self.status_pill.configure(fg_color="#35131f", border_color=C_DOOR)
            self.status_dot.configure(text_color=C_DOOR)
            self.status_pill_text.configure(text=text, text_color="#fda4af")
        else:
            self.status_pill.configure(fg_color=C_AMBER_BG, border_color="#5c4214")
            self.status_dot.configure(text_color=C_AMBER)
            self.status_pill_text.configure(text=text, text_color="#fcd34d")

    def _update_mode_ui(self) -> None:
        if self.is_live:
            self._set_status_pill("live", "LIVE")
            self.live_return_btn.configure(fg_color=C_LIVE_BG, border_color=C_LIVE, text_color="#fca5a5")
            self.speed_btn.configure(text="1x", text_color=C_TEXT_MUTED, border_color=C_BORDER)
        else:
            dt = datetime.datetime.fromtimestamp(self.archive_ts)
            spd_txt = f" • {int(self.archive_speed)}x" if self.archive_speed > 1.0 else ""
            self._set_status_pill(
                "archive", f"АРХИВ • {dt.day} {RU_MONTHS[dt.month]}, {dt.strftime('%H:%M:%S')}{spd_txt}"
            )
            self.live_return_btn.configure(fg_color=C_LIVE, border_color=C_LIVE, text_color="#ffffff")
            self.speed_btn.configure(
                text=f"{int(self.archive_speed)}x",
                text_color=C_ACCENT_TEXT if self.archive_speed > 1.0 else C_TEXT,
                border_color=C_ARCHIVE if self.archive_speed > 1.0 else C_BORDER,
            )

    def show_toast(
        self,
        message: str,
        accent: str = C_ARCHIVE,
        show_folder: bool = False,
        duration_ms: int = 3800,
        action_text: Optional[str] = None,
        action_cmd: Optional[Callable[[], None]] = None,
    ) -> None:
        self.toast_label.configure(text=message)
        self.toast_bar.configure(border_color=accent)
        if action_text and action_cmd:
            self.toast_action_btn.configure(text=action_text, command=action_cmd)
            self.toast_action_btn.pack(side="right", padx=8, pady=4)
        elif show_folder:
            self.toast_action_btn.configure(text="Открыть Галерею", command=self._open_gallery_tab)
            self.toast_action_btn.pack(side="right", padx=8, pady=4)
        else:
            self.toast_action_btn.pack_forget()

        if not self.toast_bar.winfo_ismapped() and not self.is_pip:
            self.toast_bar.pack(side="bottom", fill="x", padx=12, pady=(0, 6), before=self.timeline_divider)

        if self._toast_after_id:
            try:
                self.root.after_cancel(self._toast_after_id)
            except Exception:
                pass
        self._toast_after_id = self.root.after(duration_ms, self._hide_toast)

    def _hide_toast(self) -> None:
        self._toast_after_id = None
        if self.toast_bar.winfo_ismapped():
            self.toast_bar.pack_forget()

    def _tick_ui(self) -> None:
        if not self.running:
            return

        now_ts = int(time.time())
        self._pulse_phase = not self._pulse_phase

        if not self.is_sleeping:
            if self.is_live:
                self.archive_ts = now_ts
                dt = datetime.datetime.fromtimestamp(now_ts)
                self.clock_label.configure(text=dt.strftime("%H:%M:%S"))
                self.date_label.configure(text=f"Прямой эфир • {dt.day} {RU_MONTHS[dt.month]}")
                if is_account_ready(self.active_account):
                    self.status_dot.configure(text_color=C_LIVE if self._pulse_phase else "#7f1d1d")
            else:
                if not self.is_paused:
                    self.archive_ts += int(self.archive_speed)
                    if self.archive_ts >= now_ts - 2:
                        self.switch_to_live()
                dt = datetime.datetime.fromtimestamp(self.archive_ts)
                self.clock_label.configure(text=dt.strftime("%H:%M:%S"))
                self.date_label.configure(
                    text=f"Архив • {dt.day} {RU_MONTHS[dt.month]} ({int(self.archive_speed)}x)"
                )
                self._set_status_pill(
                    "archive",
                    f"АРХИВ • {dt.day} {RU_MONTHS[dt.month]}, {dt.strftime('%H:%M:%S')}"
                    + (f" • {int(self.archive_speed)}x" if self.archive_speed > 1.0 else ""),
                )
            self.timeline.set_state(self.is_live, self.archive_ts)

        if self.rec_process is not None:
            if self.rec_process.poll() is not None:
                self._stop_recording()
            else:
                self._update_rec_ui()

        if self.courier_until is not None:
            self._update_courier_ui()

        n_ready = len(get_ready_accounts(self.cfg))
        n_sip = sum(1 for v in self.sip_online.values() if v)
        if self._is_dnd_now():
            self.monitor_status_label.configure(text="☾ Тихий режим (Не беспокоить)", text_color=C_AMBER)
        elif n_sip > 0:
            suffix = f" ({n_sip}/{n_ready})" if n_ready > 1 else ""
            self.monitor_status_label.configure(text=f"● SIP онлайн{suffix} • мгновенный вызов", text_color=C_SUCCESS)
        else:
            suffix = f" ({n_ready} кам.)" if n_ready > 1 else ""
            self.monitor_status_label.configure(text=f"● Мониторинг звонков активен{suffix}", text_color=C_AMBER)

        self.root.after(1000, self._tick_ui)

    # ------------------------------------------------------------------ SHUTDOWN
    def on_window_close(self) -> None:
        if self.cfg.get("minimize_to_tray", True):
            self.minimize_to_tray()
        else:
            self.quit_app()

    def quit_app(self) -> None:
        self.running = False
        self._stop_sip_listeners()
        self.timeline.hide_preview()
        if hasattr(self, "zoom_panel"):
            self.zoom_panel.hide()
        # Stop VLC BEFORE detaching vmem renderer so libVLC decoder never writes into detached buffers!
        try:
            t_stop = threading.Thread(target=self.player.stop, daemon=True)
            t_stop.start()
            t_stop.join(timeout=0.45)
        except Exception:
            pass
        if hasattr(self, "video_renderer"):
            self.video_renderer.detach()
        self._clear_extra_tiles()
        try:
            if self.instance_guard:
                self.instance_guard.release()
        except Exception:
            pass
        try:
            self.tray.stop()
        except Exception:
            pass
        if self.rec_process is not None:
            try:
                if self.rec_process.stdin:
                    self.rec_process.stdin.write(b"q\n")
                    self.rec_process.stdin.flush()
                self.rec_process.wait(timeout=2.0)
            except Exception:
                try:
                    self.rec_process.terminate()
                except Exception:
                    pass
        try:
            self.cfg["default_volume"] = self.volume
            save_config(self.cfg)
        except Exception:
            pass
        try:
            self.thumb_executor.shutdown(wait=False, cancel_futures=True)
            self.preview_executor.shutdown(wait=False, cancel_futures=True)
        except Exception:
            pass
        try:
            self.root.quit()
            self.root.destroy()
        except Exception:
            pass
        os._exit(0)


def main() -> None:
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(APP_USER_MODEL_ID)
        except Exception:
            pass

    wake_target = {"app": None}

    def _on_wake():
        app_ref = wake_target["app"]
        if app_ref is not None:
            app_ref.root.after(0, app_ref.restore_from_tray)

    guard = SingleInstanceGuard(on_wake=_on_wake)
    if not guard.acquire_or_wake_existing():
        return

    pre_cfg = load_config()
    ui_scale = max(0.80, min(1.30, float(pre_cfg.get("ui_scale", 1.0))))
    start_in_tray = bool(pre_cfg.get("start_in_tray", False)) or ("--tray" in sys.argv)

    ctk.set_appearance_mode(THEME_MODE)
    ctk.set_default_color_theme("dark-blue")
    ctk.set_widget_scaling(ui_scale)
    root = ctk.CTk()
    root.withdraw()  # Build entire UI off-screen for instant 1-frame reveal!
    app = IntercomProApp(root, start_in_tray=start_in_tray)
    app.instance_guard = guard
    wake_target["app"] = app
    root.protocol("WM_DELETE_WINDOW", app.on_window_close)
    root.mainloop()


if __name__ == "__main__":
    main()
