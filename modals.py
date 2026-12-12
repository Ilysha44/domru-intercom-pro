import ctypes
import io
import sys
import threading
import tkinter as tk
from typing import Any, Callable, Dict, Optional

import customtkinter as ctk
from PIL import Image, ImageTk

from api import DomruAPI
from tray import is_windows_autostart_enabled, set_windows_autostart

C_VOID = "#090b10"
C_SURFACE = "#0f121a"
C_CARD = "#161b26"
C_CARD_HOVER = "#1e2536"
C_BORDER = "#232a3b"
C_TRACK = "#131824"

C_TEXT = "#f1f5f9"
C_TEXT_SUB = "#94a3b8"
C_TEXT_MUTED = "#5d6a82"

C_ARCHIVE = "#3b82f6"
C_ARCHIVE_BG = "#112240"
C_SUCCESS = "#10b981"
C_SUCCESS_BG = "#0d2b22"
C_DOOR = "#e11d48"
C_AMBER = "#f59e0b"

FONT_FAMILY = "Segoe UI"


def apply_windows_dark_chrome(window: tk.Misc) -> None:
    """Apply seamless dark Windows 11 titlebar and border matching C_VOID."""
    if sys.platform != "win32":
        return
    try:
        window.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(window.winfo_id())
        if not hwnd:
            hwnd = window.winfo_id()
        dwmapi = ctypes.windll.dwmapi
        val_dark = ctypes.c_int(1)
        dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(val_dark), ctypes.sizeof(val_dark))
        caption_color = ctypes.c_int(0x00100B09)
        dwmapi.DwmSetWindowAttribute(hwnd, 35, ctypes.byref(caption_color), ctypes.sizeof(caption_color))
        text_color = ctypes.c_int(0x00F9F5F1)
        dwmapi.DwmSetWindowAttribute(hwnd, 36, ctypes.byref(text_color), ctypes.sizeof(text_color))
        border_color = ctypes.c_int(0x003B2A23)
        dwmapi.DwmSetWindowAttribute(hwnd, 34, ctypes.byref(border_color), ctypes.sizeof(border_color))
    except Exception:
        pass


class HoverTooltip:
    """Crisp dark floating tooltip for icon buttons."""

    def __init__(self, widget, text: str, delay_ms: int = 420):
        self.widget = widget
        self.text = text
        self.delay_ms = delay_ms
        self._after_id: Optional[str] = None
        self._tip: Optional[tk.Toplevel] = None
        widget.bind("<Enter>", self._schedule, add="+")
        widget.bind("<Leave>", self._hide, add="+")
        widget.bind("<ButtonPress>", self._hide, add="+")

    def _schedule(self, _e=None) -> None:
        self._cancel()
        self._after_id = self.widget.after(self.delay_ms, self._show)

    def _cancel(self) -> None:
        if self._after_id:
            try:
                self.widget.after_cancel(self._after_id)
            except Exception:
                pass
            self._after_id = None

    def _show(self) -> None:
        if self._tip or not self.widget.winfo_exists():
            return
        x = self.widget.winfo_rootx() + self.widget.winfo_width() // 2
        y = self.widget.winfo_rooty() + self.widget.winfo_height() + 6
        tip = tk.Toplevel(self.widget)
        tip.wm_overrideredirect(True)
        tip.attributes("-topmost", True)
        tip.configure(bg=C_BORDER)
        lbl = tk.Label(
            tip,
            text=f"  {self.text}  ",
            bg="#1e293b",
            fg=C_TEXT,
            font=(FONT_FAMILY, 9),
            pady=4,
        )
        lbl.pack(padx=1, pady=1)
        tip.update_idletasks()
        tw = tip.winfo_reqwidth()
        sw = tip.winfo_screenwidth()
        x = max(8, min(sw - tw - 8, x - tw // 2))
        tip.wm_geometry(f"+{x}+{y}")
        self._tip = tip

    def _hide(self, _e=None) -> None:
        self._cancel()
        if self._tip:
            try:
                self._tip.destroy()
            except Exception:
                pass
            self._tip = None


class SnapshotModal(ctk.CTkToplevel):
    """Interactive zoomable & pannable modal viewer for full-resolution snapshots."""

    def __init__(
        self,
        master,
        jpeg_bytes: bytes,
        title_text: str,
        subtitle_text: str,
        on_save: Optional[Callable[[bytes], None]] = None,
        on_jump_archive: Optional[Callable[[], None]] = None,
    ):
        super().__init__(master)
        self.title(title_text)
        self.configure(fg_color=C_VOID)
        self.geometry("860x580")
        self.minsize(600, 420)
        self.after(20, lambda: apply_windows_dark_chrome(self))
        self.grab_set()
        self.focus_force()

        self._raw_bytes = jpeg_bytes
        self._orig_img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB")
        self._zoom = 1.0
        self._pan_x = 0.0
        self._pan_y = 0.0
        self._drag_last: Optional[tuple] = None
        self._photo_ref: Optional[ImageTk.PhotoImage] = None

        # Header
        top = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=52)
        top.pack(fill="x", side="top")
        top.pack_propagate(False)

        ctk.CTkLabel(
            top, text=title_text, font=(FONT_FAMILY, 14, "bold"), text_color=C_TEXT
        ).pack(side="left", padx=16)
        ctk.CTkLabel(
            top, text=subtitle_text, font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB
        ).pack(side="left", padx=4)

        # Zoom controls in header right
        z_wrap = ctk.CTkFrame(top, fg_color=C_CARD, corner_radius=8, border_width=1, border_color=C_BORDER)
        z_wrap.pack(side="right", padx=14, pady=10)

        ctk.CTkButton(
            z_wrap, text="−", width=28, height=26, corner_radius=6, fg_color="transparent",
            hover_color=C_CARD_HOVER, text_color=C_TEXT, font=(FONT_FAMILY, 14, "bold"),
            command=lambda: self._step_zoom(-0.25),
        ).pack(side="left", padx=2, pady=2)

        self.zoom_lbl = ctk.CTkButton(
            z_wrap, text="100%", width=54, height=26, corner_radius=6, fg_color="transparent",
            hover_color=C_CARD_HOVER, text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11, "bold"),
            command=self._reset_zoom,
        )
        self.zoom_lbl.pack(side="left", pady=2)

        ctk.CTkButton(
            z_wrap, text="+", width=28, height=26, corner_radius=6, fg_color="transparent",
            hover_color=C_CARD_HOVER, text_color=C_TEXT, font=(FONT_FAMILY, 14, "bold"),
            command=lambda: self._step_zoom(0.25),
        ).pack(side="left", padx=2, pady=2)

        # Bottom actions
        bar = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=56)
        bar.pack(fill="x", side="bottom")
        bar.pack_propagate(False)

        ctk.CTkButton(
            bar,
            text="Закрыть",
            width=96,
            height=34,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            text_color=C_TEXT,
            font=(FONT_FAMILY, 12),
            command=self.destroy,
        ).pack(side="right", padx=14, pady=11)

        if on_save is not None:
            ctk.CTkButton(
                bar,
                text="Сохранить фото",
                width=136,
                height=34,
                corner_radius=8,
                fg_color=C_CARD,
                hover_color=C_CARD_HOVER,
                border_width=1,
                border_color=C_BORDER,
                text_color=C_TEXT,
                font=(FONT_FAMILY, 12, "bold"),
                command=lambda: on_save(self._raw_bytes),
            ).pack(side="right", padx=6, pady=11)

        if on_jump_archive is not None:
            def _jump():
                self.destroy()
                on_jump_archive()

            ctk.CTkButton(
                bar,
                text="▶ Смотреть видео в архиве",
                width=192,
                height=34,
                corner_radius=8,
                fg_color=C_ARCHIVE,
                hover_color="#2563eb",
                text_color=C_TEXT,
                font=(FONT_FAMILY, 12, "bold"),
                command=_jump,
            ).pack(side="left", padx=14, pady=11)

        ctk.CTkLabel(
            bar,
            text="Колёсико — зум • Зажать ЛКМ — двигать • Двойной клик — сброс",
            font=(FONT_FAMILY, 10),
            text_color=C_TEXT_MUTED,
        ).pack(side="left", padx=14)

        # Zoomable Canvas viewport
        wrap = ctk.CTkFrame(self, fg_color="#050608", corner_radius=12, border_width=1, border_color=C_BORDER)
        wrap.pack(fill="both", expand=True, padx=14, pady=12)

        self.canvas = tk.Canvas(wrap, bg="#050608", highlightthickness=0, bd=0, cursor="fleur")
        self.canvas.pack(fill="both", expand=True, padx=2, pady=2)

        self.canvas.bind("<Configure>", lambda e: self._render_image())
        self.canvas.bind("<MouseWheel>", self._on_wheel)
        self.canvas.bind("<ButtonPress-1>", self._on_press)
        self.canvas.bind("<B1-Motion>", self._on_drag)
        self.canvas.bind("<Double-Button-1>", lambda e: self._reset_zoom())
        self.bind("<Escape>", lambda e: self.destroy())
        self.after(30, self._render_image)

    def _step_zoom(self, delta: float) -> None:
        self._zoom = max(1.0, min(4.5, round(self._zoom + delta, 2)))
        if self._zoom <= 1.0:
            self._pan_x = 0.0
            self._pan_y = 0.0
        self.zoom_lbl.configure(text=f"{int(self._zoom * 100)}%")
        self._render_image()

    def _reset_zoom(self) -> None:
        self._zoom = 1.0
        self._pan_x = 0.0
        self._pan_y = 0.0
        self.zoom_lbl.configure(text="100%")
        self._render_image()

    def _on_wheel(self, event) -> None:
        delta = 0.25 if event.delta > 0 else -0.25
        self._step_zoom(delta)

    def _on_press(self, event) -> None:
        self._drag_last = (event.x, event.y)

    def _on_drag(self, event) -> None:
        if not self._drag_last or self._zoom <= 1.0:
            return
        dx = event.x - self._drag_last[0]
        dy = event.y - self._drag_last[1]
        self._drag_last = (event.x, event.y)
        self._pan_x += dx
        self._pan_y += dy
        self._render_image()

    def _render_image(self) -> None:
        cw = self.canvas.winfo_width()
        ch = self.canvas.winfo_height()
        if cw < 40 or ch < 40:
            return

        ow, oh = self._orig_img.size
        base_scale = min(cw / ow, ch / oh)
        scale = base_scale * self._zoom
        nw = max(1, int(ow * scale))
        nh = max(1, int(oh * scale))

        # Clamp pan to image bounds
        max_px = max(0.0, (nw - cw) / 2.0)
        max_py = max(0.0, (nh - ch) / 2.0)
        self._pan_x = max(-max_px, min(max_px, self._pan_x))
        self._pan_y = max(-max_py, min(max_py, self._pan_y))

        resized = self._orig_img.resize((nw, nh), Image.Resampling.BILINEAR if self._zoom > 1.2 else Image.Resampling.LANCZOS)
        self._photo_ref = ImageTk.PhotoImage(resized)
        self.canvas.delete("all")
        self.canvas.create_image(cw / 2 + self._pan_x, ch / 2 + self._pan_y, image=self._photo_ref, anchor="center")


class SettingsModal(ctk.CTkToplevel):
    """Full in-app settings & connection wizard (no manual JSON editing needed)."""

    def __init__(
        self,
        master,
        cfg: Dict[str, Any],
        script_path: str,
        on_save: Callable[[Dict[str, Any], bool], None],
    ):
        super().__init__(master)
        self.title("Настройки — Дом.ру Интерком Pro")
        self.configure(fg_color=C_VOID)
        self.geometry("560x660")
        self.minsize(500, 560)
        self.after(20, lambda: apply_windows_dark_chrome(self))
        self.grab_set()
        self.focus_force()

        self._orig_cfg = dict(cfg)
        self._script_path = script_path
        self._on_save = on_save
        self._token_visible = False
        self._found_contracts: list = []

        # Header
        top = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=54)
        top.pack(fill="x", side="top")
        top.pack_propagate(False)
        ctk.CTkLabel(
            top, text="Настройки приложения", font=(FONT_FAMILY, 15, "bold"), text_color=C_TEXT
        ).pack(side="left", padx=18)

        # Bottom Save/Cancel bar
        bar = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=58)
        bar.pack(fill="x", side="bottom")
        bar.pack_propagate(False)

        ctk.CTkButton(
            bar, text="Сохранить", width=128, height=34, corner_radius=8,
            fg_color=C_ARCHIVE, hover_color="#2563eb", text_color="#ffffff",
            font=(FONT_FAMILY, 12, "bold"), command=self._handle_save,
        ).pack(side="right", padx=16, pady=12)

        ctk.CTkButton(
            bar, text="Отмена", width=92, height=34, corner_radius=8,
            fg_color=C_CARD, hover_color=C_CARD_HOVER, text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 12), command=self.destroy,
        ).pack(side="right", padx=4, pady=12)

        # Scrollable form body
        body = ctk.CTkScrollableFrame(
            self, fg_color="transparent", scrollbar_button_color="#232c40"
        )
        body.pack(fill="both", expand=True, padx=14, pady=10)

        # --- SECTION 0: QUICK SMS LOGIN (AUTO-GET BEARER TOKEN + ALL IDS) ---
        self._section_label(body, "Быстрый вход по SMS (автополучение токена и всех ID)")
        sms_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        sms_card.pack(fill="x", pady=(4, 14))

        r1 = ctk.CTkFrame(sms_card, fg_color="transparent")
        r1.pack(fill="x", padx=14, pady=(12, 6))
        ctk.CTkLabel(r1, text="Телефон", width=74, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_phone = ctk.CTkEntry(
            r1, placeholder_text="+7 900 123-45-67", fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=32
        )
        self.e_phone.pack(side="left", fill="x", expand=True, padx=(4, 8))
        ctk.CTkButton(
            r1, text="Найти аккаунт", width=124, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color="#93c5fd", font=(FONT_FAMILY, 11, "bold"), command=self._sms_lookup,
        ).pack(side="right")

        r2 = ctk.CTkFrame(sms_card, fg_color="transparent")
        r2.pack(fill="x", padx=14, pady=4)
        ctk.CTkLabel(r2, text="Адрес", width=74, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.addr_menu = ctk.CTkOptionMenu(
            r2, values=["Сначала найдите аккаунт"], height=30, fg_color=C_CARD,
            button_color=C_CARD_HOVER, button_hover_color="#2a344c", dropdown_fg_color=C_SURFACE,
            state="disabled",
        )
        self.addr_menu.pack(side="left", fill="x", expand=True, padx=(4, 8))
        self.sms_send_btn = ctk.CTkButton(
            r2, text="Получить SMS", width=124, height=30, corner_radius=8,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"), state="disabled", command=self._sms_send,
        )
        self.sms_send_btn.pack(side="right")

        r3 = ctk.CTkFrame(sms_card, fg_color="transparent")
        r3.pack(fill="x", padx=14, pady=(4, 6))
        ctk.CTkLabel(r3, text="Код SMS", width=74, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_sms = ctk.CTkEntry(
            r3, placeholder_text="Код из SMS", fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=30
        )
        self.e_sms.pack(side="left", fill="x", expand=True, padx=(4, 8))
        self.sms_confirm_btn = ctk.CTkButton(
            r3, text="Войти", width=124, height=30, corner_radius=8,
            fg_color=C_SUCCESS, hover_color="#059669", text_color="#ffffff",
            font=(FONT_FAMILY, 11, "bold"), state="disabled", command=self._sms_confirm,
        )
        self.sms_confirm_btn.pack(side="right")

        self.sms_status = ctk.CTkLabel(
            sms_card,
            text="Получите Bearer Token и все ID автоматически без снифферов трафика",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w", wraplength=480, justify="left",
        )
        self.sms_status.pack(fill="x", padx=14, pady=(2, 10))

        # --- SECTION 1: API CONNECTION ---
        self._section_label(body, "Подключение Дом.ру (myhome.proptech.ru)")
        conn_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        conn_card.pack(fill="x", pady=(4, 14))

        # Token with show/hide
        tk_row = ctk.CTkFrame(conn_card, fg_color="transparent")
        tk_row.pack(fill="x", padx=14, pady=(12, 6))
        ctk.CTkLabel(tk_row, text="Bearer Token", width=110, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_token = ctk.CTkEntry(
            tk_row, show="•", fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=32
        )
        self.e_token.insert(0, str(cfg.get("token") or ""))
        self.e_token.pack(side="left", fill="x", expand=True, padx=(4, 6))
        self.eye_btn = ctk.CTkButton(
            tk_row, text="Показать", width=76, height=32, corner_radius=7,
            fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
            text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11), command=self._toggle_token_vis,
        )
        self.eye_btn.pack(side="right")

        # IDs grid (2x2)
        grid = ctk.CTkFrame(conn_card, fg_color="transparent")
        grid.pack(fill="x", padx=14, pady=4)
        grid.grid_columnconfigure(1, weight=1)
        grid.grid_columnconfigure(3, weight=1)

        self.e_place = self._grid_field(grid, 0, 0, "Place ID", str(cfg.get("place_id") or ""))
        self.e_door = self._grid_field(grid, 0, 2, "Door ID", str(cfg.get("door_id") or ""))
        self.e_camera = self._grid_field(grid, 1, 0, "Camera ID", str(cfg.get("camera_id") or ""))
        self.e_operator = self._grid_field(grid, 1, 2, "Operator", str(cfg.get("operator") or "2"))

        # Auto-discover & Test connection buttons + status
        test_row = ctk.CTkFrame(conn_card, fg_color="transparent")
        test_row.pack(fill="x", padx=14, pady=(8, 4))

        self.discover_btn = ctk.CTkButton(
            test_row, text="Автоопределить ID", width=152, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color="#93c5fd", font=(FONT_FAMILY, 11, "bold"), command=self._run_auto_discover,
        )
        self.discover_btn.pack(side="left", padx=(0, 8))

        self.test_btn = ctk.CTkButton(
            test_row, text="Проверить", width=110, height=32, corner_radius=8,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"), command=self._run_test,
        )
        self.test_btn.pack(side="left")

        self.test_status = ctk.CTkLabel(
            conn_card, text="Вставьте Bearer Token и нажмите «Автоопределить ID»",
            font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w", wraplength=480, justify="left",
        )
        self.test_status.pack(fill="x", padx=14, pady=(2, 12))

        # --- SECTION 2: BEHAVIOR & SAFETY ---
        self._section_label(body, "Поведение и безопасность")
        beh_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        beh_card.pack(fill="x", pady=(4, 14))

        self.sw_tray = self._switch_row(
            beh_card, "Сворачивать в трей при закрытии (умный сон)",
            "Останавливает видеопоток в фоне (0% CPU), но ловит звонки и открывается при вызове",
            bool(cfg.get("minimize_to_tray", True)),
        )
        self.sw_autostart = self._switch_row(
            beh_card, "Автозапуск с Windows (в трее)",
            "Запускает мониторинг звонков при старте системы без лишних окон",
            is_windows_autostart_enabled(),
        )
        self.sw_confirm = self._switch_row(
            beh_card, "Подтверждать открытие двери",
            "Защита от случайного клика: кнопка потребует повторного нажатия в течение 3 сек",
            bool(cfg.get("confirm_open", False)),
        )
        self.sw_sound = self._switch_row(
            beh_card, "Звук при входящем звонке",
            "Проигрывать системный сигнал при новом вызове",
            bool(cfg.get("sound_on_call", True)),
        )
        self.sw_toast = self._switch_row(
            beh_card, "Уведомления Windows при звонке",
            "Показывать всплывающее системное уведомление справа снизу",
            bool(cfg.get("toast_on_call", True)),
        )

        # Courier duration selector
        cour_row = ctk.CTkFrame(beh_card, fg_color="transparent")
        cour_row.pack(fill="x", padx=14, pady=(8, 12))
        ctk.CTkLabel(
            cour_row, text="Длительность «Режима курьера»", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT
        ).pack(side="left")
        self.courier_seg = ctk.CTkSegmentedButton(
            cour_row, values=["5 мин", "15 мин", "30 мин", "60 мин"],
            fg_color=C_CARD, selected_color=C_ARCHIVE, selected_hover_color="#2563eb",
            unselected_color=C_CARD, unselected_hover_color=C_CARD_HOVER,
            font=(FONT_FAMILY, 11, "bold"),
        )
        cur_min = int(cfg.get("courier_mode_minutes", 15))
        default_seg = f"{cur_min} мин" if cur_min in (5, 15, 30, 60) else "15 мин"
        self.courier_seg.set(default_seg)
        self.courier_seg.pack(side="right")

        # --- SECTION 3: QUIET HOURS (DND) ---
        self._section_label(body, "Ночной режим «Не беспокоить»")
        dnd_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        dnd_card.pack(fill="x", pady=(4, 8))

        self.sw_dnd = self._switch_row(
            dnd_card, "Включить тихие часы",
            "Не пищать и не разворачивать окно из трея ночью (звонки всё равно запишутся в журнал)",
            bool(cfg.get("dnd_enabled", False)),
        )
        hours_row = ctk.CTkFrame(dnd_card, fg_color="transparent")
        hours_row.pack(fill="x", padx=14, pady=(4, 12))
        ctk.CTkLabel(hours_row, text="Тихо с", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        hours_list = [f"{h:02d}:00" for h in range(24)]
        self.dnd_start = ctk.CTkOptionMenu(
            hours_row, values=hours_list, width=86, height=28, fg_color=C_CARD,
            button_color=C_CARD_HOVER, button_hover_color="#2a344c", dropdown_fg_color=C_SURFACE,
        )
        self.dnd_start.set(f"{int(cfg.get('dnd_start_hour', 23)):02d}:00")
        self.dnd_start.pack(side="left", padx=8)
        ctk.CTkLabel(hours_row, text="до", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.dnd_end = ctk.CTkOptionMenu(
            hours_row, values=hours_list, width=86, height=28, fg_color=C_CARD,
            button_color=C_CARD_HOVER, button_hover_color="#2a344c", dropdown_fg_color=C_SURFACE,
        )
        self.dnd_end.set(f"{int(cfg.get('dnd_end_hour', 8)):02d}:00")
        self.dnd_end.pack(side="left", padx=8)

        self.bind("<Escape>", lambda e: self.destroy())

    def _section_label(self, parent, text: str) -> None:
        ctk.CTkLabel(
            parent, text=text, font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT_SUB, anchor="w"
        ).pack(fill="x", padx=4, pady=(4, 2))

    def _grid_field(self, parent, row: int, col: int, label: str, value: str) -> ctk.CTkEntry:
        ctk.CTkLabel(
            parent, text=label, font=(FONT_FAMILY, 11), text_color=C_TEXT_SUB, anchor="w"
        ).grid(row=row, column=col, sticky="w", padx=(0 if col == 0 else 12, 6), pady=4)
        entry = ctk.CTkEntry(parent, fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=30)
        entry.insert(0, value)
        entry.grid(row=row, column=col + 1, sticky="ew", pady=4)
        return entry

    def _switch_row(self, parent, title: str, subtitle: str, initial: bool) -> ctk.CTkSwitch:
        row = ctk.CTkFrame(parent, fg_color="transparent")
        row.pack(fill="x", padx=14, pady=7)
        txt = ctk.CTkFrame(row, fg_color="transparent")
        txt.pack(side="left", fill="x", expand=True, padx=(0, 12))
        ctk.CTkLabel(txt, text=title, font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w").pack(fill="x")
        ctk.CTkLabel(txt, text=subtitle, font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w").pack(fill="x")
        sw = ctk.CTkSwitch(
            row, text="", width=42, onvalue=True, offvalue=False,
            fg_color=C_CARD_HOVER, progress_color=C_ARCHIVE,
        )
        if initial:
            sw.select()
        sw.pack(side="right")
        return sw

    def _toggle_token_vis(self) -> None:
        self._token_visible = not self._token_visible
        self.e_token.configure(show="" if self._token_visible else "•")
        self.eye_btn.configure(text="Скрыть" if self._token_visible else "Показать")

    def _build_candidate_cfg(self) -> Dict[str, Any]:
        cfg = dict(self._orig_cfg)
        cfg["token"] = self.e_token.get().strip()
        cfg["place_id"] = self.e_place.get().strip()
        cfg["door_id"] = self.e_door.get().strip()
        cfg["camera_id"] = self.e_camera.get().strip()
        cfg["operator"] = self.e_operator.get().strip() or "2"
        cfg["minimize_to_tray"] = bool(self.sw_tray.get())
        cfg["confirm_open"] = bool(self.sw_confirm.get())
        cfg["sound_on_call"] = bool(self.sw_sound.get())
        cfg["toast_on_call"] = bool(self.sw_toast.get())
        cfg["courier_mode_minutes"] = int(self.courier_seg.get().split()[0])
        cfg["dnd_enabled"] = bool(self.sw_dnd.get())
        cfg["dnd_start_hour"] = int(self.dnd_start.get().split(":")[0])
        cfg["dnd_end_hour"] = int(self.dnd_end.get().split(":")[0])
        return cfg

    def _get_selected_contract(self) -> Optional[Dict[str, Any]]:
        if not self._found_contracts:
            return None
        sel = self.addr_menu.get()
        for idx, c in enumerate(self._found_contracts):
            lbl = f"{idx + 1}. {c.get('address') or c.get('accountId')}"
            if lbl == sel:
                return c
        return self._found_contracts[0]

    def _sms_lookup(self) -> None:
        phone = self.e_phone.get().strip()
        self.sms_status.configure(text="Ищу аккаунт Дом.ру...", text_color=C_AMBER)

        def _worker():
            ok, msg, items = DomruAPI(self._orig_cfg).auth_lookup_phone(phone)

            def _apply():
                if ok and items:
                    self._found_contracts = items
                    labels = [f"{i + 1}. {c.get('address') or c.get('accountId')}" for i, c in enumerate(items)]
                    self.addr_menu.configure(values=labels, state="normal")
                    self.addr_menu.set(labels[0])
                    self.sms_send_btn.configure(state="normal")
                    self.sms_status.configure(text="✓ " + msg + " — выберите адрес и нажмите «Получить SMS»", text_color=C_SUCCESS)
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            self.after(0, _apply)

        threading.Thread(target=_worker, daemon=True).start()

    def _sms_send(self) -> None:
        contract = self._get_selected_contract()
        if not contract:
            self.sms_status.configure(text="✕ Сначала найдите аккаунт", text_color=C_DOOR)
            return
        phone = self.e_phone.get().strip()
        self.sms_status.configure(text="Отправляю SMS...", text_color=C_AMBER)

        def _worker():
            ok, msg = DomruAPI(self._orig_cfg).auth_send_sms(phone, contract)

            def _apply():
                if ok:
                    self.sms_confirm_btn.configure(state="normal")
                    self.e_sms.focus_set()
                    self.sms_status.configure(text="✓ " + msg + " — введите код и нажмите «Войти»", text_color=C_SUCCESS)
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            self.after(0, _apply)

        threading.Thread(target=_worker, daemon=True).start()

    def _sms_confirm(self) -> None:
        contract = self._get_selected_contract()
        if not contract:
            return
        phone = self.e_phone.get().strip()
        code = self.e_sms.get().strip()
        self.sms_status.configure(text="Подтверждаю код и получаю токен...", text_color=C_AMBER)

        def _worker():
            ok, msg, auth = DomruAPI(self._orig_cfg).auth_confirm_sms(phone, contract, code)

            def _apply():
                if ok and auth:
                    self.e_token.delete(0, "end")
                    self.e_token.insert(0, auth["token"])
                    self._orig_cfg["refresh_token"] = auth.get("refresh_token", "")
                    if auth.get("operator"):
                        self.e_operator.delete(0, "end")
                        self.e_operator.insert(0, auth["operator"])
                    self.sms_status.configure(text="✓ Токен получен! Определяю ID домофона...", text_color=C_SUCCESS)
                    self._run_auto_discover()
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            self.after(0, _apply)

        threading.Thread(target=_worker, daemon=True).start()

    def _run_auto_discover(self) -> None:
        cand = self._build_candidate_cfg()
        self.test_status.configure(text="Ищу адреса, двери и камеры по токену...", text_color=C_AMBER)

        def _worker():
            ok, msg, found = DomruAPI(cand).auto_discover()

            def _apply():
                if ok and found:
                    for entry, key in [
                        (self.e_place, "place_id"),
                        (self.e_door, "door_id"),
                        (self.e_camera, "camera_id"),
                        (self.e_operator, "operator"),
                    ]:
                        entry.delete(0, "end")
                        entry.insert(0, str(found.get(key) or ""))
                    if "timezone_offset" in found:
                        self._orig_cfg["timezone_offset"] = found["timezone_offset"]
                    self.test_status.configure(text="✓ " + msg, text_color=C_SUCCESS)
                else:
                    self.test_status.configure(text="✕ " + msg, text_color=C_DOOR)

            self.after(0, _apply)

        threading.Thread(target=_worker, daemon=True).start()

    def _run_test(self) -> None:
        cand = self._build_candidate_cfg()
        self.test_status.configure(text="Проверяю...", text_color=C_AMBER)

        def _worker():
            ok, msg, _ = DomruAPI(cand).test_connection()
            color = C_SUCCESS if ok else C_DOOR
            prefix = "✓ " if ok else "✕ "
            self.after(0, lambda: self.test_status.configure(text=prefix + msg, text_color=color))

        threading.Thread(target=_worker, daemon=True).start()

    def _handle_save(self) -> None:
        new_cfg = self._build_candidate_cfg()
        set_windows_autostart(bool(self.sw_autostart.get()), self._script_path)
        creds_changed = any(
            new_cfg.get(k) != self._orig_cfg.get(k)
            for k in ("token", "place_id", "door_id", "camera_id", "operator")
        )
        self.destroy()
        self._on_save(new_cfg, creds_changed)


class ShortcutsModal(ctk.CTkToplevel):
    """Clean keyboard shortcuts cheat sheet."""

    def __init__(self, master):
        super().__init__(master)
        self.title("Горячие клавиши")
        self.configure(fg_color=C_VOID)
        self.geometry("470x520")
        self.resizable(False, False)
        self.after(20, lambda: apply_windows_dark_chrome(self))
        self.grab_set()

        ctk.CTkLabel(
            self, text="Управление с клавиатуры", font=(FONT_FAMILY, 16, "bold"), text_color=C_TEXT
        ).pack(anchor="w", padx=20, pady=(16, 10))

        shortcuts = [
            ("O", "Открыть дверь подъезда"),
            ("Space", "Пауза / Продолжить видео"),
            ("M", "Включить / Выключить звук"),
            ("Z", "Цифровой зум видео (1x / 1.5x / 2x)"),
            ("S", "Сделать скриншот (сохраняется в Галерею)"),
            ("R", "Начать / Остановить запись MP4 (ffmpeg)"),
            ("L", "Вернуться в прямой эфир (LIVE)"),
            ("← / →", "Перемотка архива на -15с / +15с"),
            ("P", "Мини-режим (PiP) в углу экрана"),
            ("T", "Закрепить поверх всех окон"),
            ("E", "Показать / Скрыть боковую панель"),
            ("F / Esc", "Полноэкранный режим / Выход"),
            ("Ctrl+,", "Открыть настройки"),
            ("Ctrl+Q", "Полный выход из приложения и трея"),
        ]

        card = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        card.pack(fill="both", expand=True, padx=18, pady=(0, 14))

        for key, desc in shortcuts:
            row = ctk.CTkFrame(card, fg_color="transparent")
            row.pack(fill="x", padx=14, pady=4)
            ctk.CTkLabel(
                row,
                text=key,
                width=72,
                height=22,
                corner_radius=6,
                fg_color=C_CARD,
                text_color=C_TEXT,
                font=(FONT_FAMILY, 10, "bold"),
            ).pack(side="left")
            ctk.CTkLabel(
                row, text=desc, font=(FONT_FAMILY, 11), text_color=C_TEXT_SUB, anchor="w"
            ).pack(side="left", padx=12)

        ctk.CTkButton(
            self,
            text="Понятно",
            height=34,
            corner_radius=8,
            fg_color=C_ARCHIVE,
            hover_color="#2563eb",
            font=(FONT_FAMILY, 12, "bold"),
            command=self.destroy,
        ).pack(pady=(0, 14))
        self.bind("<Escape>", lambda e: self.destroy())
