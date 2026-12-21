import copy
import ctypes
import io
import os
import sys
import threading
import tkinter as tk
import webbrowser
from typing import Any, Callable, Dict, List, Optional

import customtkinter as ctk
from PIL import Image, ImageTk

from api import DomruAPI, get_active_account, load_config, make_account, save_config
from themes import THEMES, get_theme
from tray import is_windows_autostart_enabled, set_windows_autostart
from updater import (
    APP_VERSION,
    FEEDBACK_FORM_VIEW_URL,
    GITHUB_REPO_URL,
    UpdateInfo,
    check_for_updates,
    download_and_apply_update,
    get_local_commit,
    get_platform_summary,
    submit_feedback,
)

_ACTIVE_THEME = get_theme(load_config().get("theme", "obsidian"))
C_VOID = _ACTIVE_THEME["void"]
C_SURFACE = _ACTIVE_THEME["surface"]
C_CARD = _ACTIVE_THEME["card"]
C_CARD_HOVER = _ACTIVE_THEME["card_hover"]
C_BORDER = _ACTIVE_THEME["border"]
C_TRACK = _ACTIVE_THEME["track"]

C_TEXT = _ACTIVE_THEME["text"]
C_TEXT_SUB = _ACTIVE_THEME["text_sub"]
C_TEXT_MUTED = _ACTIVE_THEME["text_muted"]

C_ARCHIVE = _ACTIVE_THEME["accent"]
C_ARCHIVE_BG = _ACTIVE_THEME["accent_bg"]
C_ACCENT_TEXT = _ACTIVE_THEME.get("accent_text", "#93c5fd")
C_TOOLTIP_BG = _ACTIVE_THEME.get("tooltip_bg", "#1e293b")
C_TOOLTIP_FG = _ACTIVE_THEME.get("tooltip_fg", "#f1f5f9")
C_SUCCESS = _ACTIVE_THEME["success"]
C_SUCCESS_BG = _ACTIVE_THEME["success_bg"]
C_DOOR = _ACTIVE_THEME["door"]
C_AMBER = _ACTIVE_THEME["amber"]
THEME_MODE = _ACTIVE_THEME["mode"]

FONT_FAMILY = "Segoe UI"


def _hex_to_colorref(h: str) -> int:
    s = h.lstrip("#")
    r, g, b = int(s[0:2], 16), int(s[2:4], 16), int(s[4:6], 16)
    return (b << 16) | (g << 8) | r


def apply_windows_dark_chrome(window: tk.Misc) -> None:
    """Apply seamless Windows 11 titlebar and border matching active theme."""
    if sys.platform != "win32":
        return
    try:
        window.update_idletasks()
        hwnd = ctypes.windll.user32.GetParent(window.winfo_id())
        if not hwnd:
            hwnd = window.winfo_id()
        dwmapi = ctypes.windll.dwmapi
        val_dark = ctypes.c_int(1 if THEME_MODE == "dark" else 0)
        dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(val_dark), ctypes.sizeof(val_dark))
        caption_color = ctypes.c_int(_hex_to_colorref(C_VOID))
        dwmapi.DwmSetWindowAttribute(hwnd, 35, ctypes.byref(caption_color), ctypes.sizeof(caption_color))
        text_color = ctypes.c_int(_hex_to_colorref(C_TEXT))
        dwmapi.DwmSetWindowAttribute(hwnd, 36, ctypes.byref(text_color), ctypes.sizeof(text_color))
        border_color = ctypes.c_int(_hex_to_colorref(C_BORDER))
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
            bg=C_TOOLTIP_BG,
            fg=C_TOOLTIP_FG,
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
    """Categorized two-column settings & account manager with instant live search."""

    SECTIONS = [
        ("accounts", "Домофоны"),
        ("appearance", "Вид и масштаб"),
        ("sms", "Вход по SMS"),
        ("connection", "Подключение"),
        ("system", "Система и трей"),
        ("notifications", "Уведомления"),
        ("updates", "Обновления"),
    ]

    def __init__(
        self,
        master,
        cfg: Dict[str, Any],
        script_path: str,
        on_save: Callable[[Dict[str, Any], bool], None],
        add_new_account: bool = False,
        initial_section: Optional[str] = None,
        on_restart: Optional[Callable[[], None]] = None,
    ):
        super().__init__(master)
        self.title("Настройки — Дом.ру Интерком Pro")
        self.configure(fg_color=C_VOID)
        self.geometry("780x590")
        self.minsize(680, 500)
        self.after(20, lambda: apply_windows_dark_chrome(self))
        self.grab_set()
        self.focus_force()

        self._orig_cfg = copy.deepcopy(cfg)
        self._accounts: List[Dict[str, Any]] = copy.deepcopy(
            cfg.get("accounts") or [make_account("Основной домофон", acc_id="acc_1")]
        )
        self._script_path = script_path
        self._app_dir = os.path.dirname(os.path.abspath(script_path))
        self._on_save = on_save
        self._on_restart = on_restart
        self._token_visible = False
        self._found_contracts: list = []
        self._last_update_info: Optional[UpdateInfo] = None
        self._active_section = initial_section or ("sms" if add_new_account else "accounts")
        self._items: List[Dict[str, Any]] = []
        self._nav_buttons: Dict[str, ctk.CTkButton] = {}
        self._initial_scale = max(0.80, min(1.30, float(cfg.get("ui_scale", 1.0))))
        self._initial_theme = str(cfg.get("theme") or "obsidian").lower()
        self._pending_theme = self._initial_theme
        self._theme_buttons: Dict[str, ctk.CTkButton] = {}
        self._autosave_after_id: Optional[str] = None
        self._has_unsaved = False
        self._suppress_autosave = True

        # Pick initial account index
        active_id = cfg.get("active_account_id")
        self._cur_idx = 0
        for idx, a in enumerate(self._accounts):
            if a.get("id") == active_id:
                self._cur_idx = idx
                break

        if add_new_account:
            new_acc = make_account(f"Домофон {len(self._accounts) + 1}")
            self._accounts.append(new_acc)
            self._cur_idx = len(self._accounts) - 1

        # --- TOP HEADER WITH LIVE SEARCH ---
        top = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=58)
        top.pack(fill="x", side="top")
        top.pack_propagate(False)

        ctk.CTkLabel(
            top, text="Настройки", font=(FONT_FAMILY, 16, "bold"), text_color=C_TEXT
        ).pack(side="left", padx=(18, 10))

        self.active_acc_pill = ctk.CTkLabel(
            top,
            text="",
            fg_color=C_ARCHIVE_BG,
            text_color=C_ACCENT_TEXT,
            corner_radius=999,
            font=(FONT_FAMILY, 11, "bold"),
            padx=10,
            pady=3,
        )
        self.active_acc_pill.pack(side="left")

        self.autosave_pill = ctk.CTkLabel(
            top,
            text="✓ Автосохранение",
            fg_color="transparent",
            text_color=C_TEXT_MUTED,
            font=(FONT_FAMILY, 11, "bold"),
            padx=8,
        )
        self.autosave_pill.pack(side="left", padx=(6, 0))

        # Search input right side
        search_wrap = ctk.CTkFrame(
            top, fg_color=C_CARD, corner_radius=9, border_width=1, border_color=C_BORDER, height=34
        )
        search_wrap.pack(side="right", padx=16, pady=12)

        self.search_entry = ctk.CTkEntry(
            search_wrap,
            placeholder_text="Поиск настроек...",
            width=220,
            height=28,
            fg_color="transparent",
            border_width=0,
            text_color=C_TEXT,
            placeholder_text_color=C_TEXT_MUTED,
            font=(FONT_FAMILY, 12),
        )
        self.search_entry.pack(side="left", padx=(10, 2), pady=2)
        self.search_entry.bind("<KeyRelease>", lambda _e: self._refresh_visible_items())

        self.search_clear_btn = ctk.CTkButton(
            search_wrap,
            text="✕",
            width=24,
            height=24,
            corner_radius=6,
            fg_color="transparent",
            hover_color=C_CARD_HOVER,
            text_color=C_TEXT_MUTED,
            font=(FONT_FAMILY, 11, "bold"),
            command=self._clear_search,
        )

        ctk.CTkFrame(self, fg_color=C_BORDER, height=1, corner_radius=0).pack(fill="x", side="top")

        # --- CONDITIONAL BOTTOM RESTART BAR (hidden unless restart is required, e.g. UI scale changed) ---
        self.restart_bar_div = ctk.CTkFrame(self, fg_color=C_BORDER, height=1, corner_radius=0)
        self.restart_bar = ctk.CTkFrame(self, fg_color="#101d34", corner_radius=0, height=54)
        self.restart_bar.pack_propagate(False)

        self.restart_bar_lbl = ctk.CTkLabel(
            self.restart_bar,
            text="Для применения нового масштаба нужен перезапуск",
            font=(FONT_FAMILY, 12, "bold"),
            text_color=C_ACCENT_TEXT,
            anchor="w",
        )
        self.restart_bar_lbl.pack(side="left", padx=16, pady=12)

        ctk.CTkButton(
            self.restart_bar,
            text="↻ Применить и перезапустить",
            width=210,
            height=34,
            corner_radius=8,
            fg_color=C_ARCHIVE,
            hover_color="#2563eb",
            text_color="#ffffff",
            font=(FONT_FAMILY, 12, "bold"),
            command=self._apply_and_restart_now,
        ).pack(side="right", padx=16, pady=10)

        # --- MAIN TWO-COLUMN BODY ---
        self.main_body = ctk.CTkFrame(self, fg_color=C_VOID, corner_radius=0)
        self.main_body.pack(fill="both", expand=True)
        main_body = self.main_body

        # Left navigation rail
        nav = ctk.CTkFrame(main_body, fg_color=C_SURFACE, corner_radius=0, width=192)
        nav.pack(side="left", fill="y")
        nav.pack_propagate(False)
        ctk.CTkFrame(main_body, fg_color=C_BORDER, width=1, corner_radius=0).pack(side="left", fill="y")

        ctk.CTkLabel(
            nav, text="РАЗДЕЛЫ", font=(FONT_FAMILY, 10, "bold"), text_color=C_TEXT_MUTED, anchor="w"
        ).pack(fill="x", padx=16, pady=(14, 6))

        for sec_key, sec_title in self.SECTIONS:
            btn = ctk.CTkButton(
                nav,
                text=sec_title,
                height=36,
                corner_radius=8,
                anchor="w",
                fg_color="transparent",
                hover_color=C_CARD_HOVER,
                text_color=C_TEXT_SUB,
                font=(FONT_FAMILY, 12, "bold"),
                command=lambda k=sec_key: self._select_section(k),
            )
            btn.pack(fill="x", padx=10, pady=2)
            self._nav_buttons[sec_key] = btn

        # Right scrollable content panel
        self.content = ctk.CTkScrollableFrame(
            main_body, fg_color="transparent", scrollbar_button_color="#232c40", scrollbar_button_hover_color="#33405c"
        )
        self.content.pack(side="left", fill="both", expand=True, padx=14, pady=10)

        self.section_heading = ctk.CTkLabel(
            self.content, text="", font=(FONT_FAMILY, 15, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.section_heading.pack(fill="x", padx=4, pady=(2, 10))

        self.empty_search_lbl = ctk.CTkLabel(
            self.content,
            text="Ничего не найдено",
            font=(FONT_FAMILY, 12),
            text_color=C_TEXT_MUTED,
        )

        # Build all section widgets once (registered for category switching & live search!)
        self._build_accounts_section()
        self._build_appearance_section(cfg)
        self._build_sms_section()
        self._build_connection_section()
        self._build_system_section(cfg)
        self._build_notifications_section(cfg)
        self._build_updates_section(cfg)

        # Load selected account & show initial section
        self._load_account_into_form(self._cur_idx)
        self._suppress_autosave = False
        self._select_section(self._active_section)
        if self._active_section == "updates":
            self.after(150, self._check_updates_now)
        self.protocol("WM_DELETE_WINDOW", self._close_modal)
        self.bind("<Escape>", lambda e: self._close_modal())
        self.bind("<Control-f>", lambda e: self.search_entry.focus_set())

    # ------------------------------------------------------------------ SECTION BUILDERS
    def _register_item(self, section: str, keywords: str, widget: ctk.CTkFrame) -> None:
        self._items.append({"section": section, "keywords": keywords.lower(), "widget": widget})

    def _card(self, border_color: str = C_BORDER) -> ctk.CTkFrame:
        return ctk.CTkFrame(
            self.content, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=border_color
        )

    def _build_accounts_section(self) -> None:
        # Card 1: Account selector + Add / Delete + Rename
        acc_card = self._card(border_color=C_ARCHIVE)
        ctk.CTkLabel(
            acc_card, text="Выбранный аккаунт (камера)", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x", padx=14, pady=(12, 6))

        acc_row1 = ctk.CTkFrame(acc_card, fg_color="transparent")
        acc_row1.pack(fill="x", padx=14, pady=(0, 8))

        self.acc_menu = ctk.CTkOptionMenu(
            acc_row1,
            values=self._account_menu_labels(),
            height=32,
            fg_color=C_CARD,
            button_color=C_ARCHIVE,
            button_hover_color="#2563eb",
            dropdown_fg_color=C_SURFACE,
            font=(FONT_FAMILY, 12, "bold"),
            command=self._on_select_account,
        )
        self.acc_menu.pack(side="left", fill="x", expand=True, padx=(0, 8))

        ctk.CTkButton(
            acc_row1, text="+ Добавить", width=98, height=32, corner_radius=8,
            fg_color=C_SUCCESS_BG, hover_color="#124234", border_width=1, border_color=C_SUCCESS,
            text_color="#34d399", font=(FONT_FAMILY, 11, "bold"), command=self._add_account,
        ).pack(side="left", padx=(0, 6))

        self.del_acc_btn = ctk.CTkButton(
            acc_row1, text="Удалить", width=76, height=32, corner_radius=8,
            fg_color="#2a141c", hover_color="#451926", border_width=1, border_color="#5c1d2d",
            text_color="#fb7185", font=(FONT_FAMILY, 11, "bold"), command=self._delete_account,
        )
        self.del_acc_btn.pack(side="left")

        acc_row2 = ctk.CTkFrame(acc_card, fg_color="transparent")
        acc_row2.pack(fill="x", padx=14, pady=(0, 12))
        ctk.CTkLabel(acc_row2, text="Название", width=76, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_label = ctk.CTkEntry(
            acc_row2, placeholder_text="Например: Дом / Офис / Родители",
            fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=30,
        )
        self.e_label.pack(side="left", fill="x", expand=True, padx=(4, 0))
        self.e_label.bind("<KeyRelease>", lambda _e: (self._sync_active_pill(), self._schedule_autosave()))

        self._register_item(
            "accounts",
            "аккаунты камера добавить удалить переименовать название вторая мультикамера accounts multi camera",
            acc_card,
        )

        # Card 2: Quick action buttons to configure selected account
        hint_card = self._card()
        ctk.CTkLabel(
            hint_card,
            text="Настройка выбранного аккаунта",
            font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w",
        ).pack(fill="x", padx=14, pady=(12, 4))
        ctk.CTkLabel(
            hint_card,
            text="Чтобы подключить новый домофон, выберите слот выше и перейдите во «Вход по SMS» или вставьте готовый токен в разделе «Подключение».",
            font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w", wraplength=500, justify="left",
        ).pack(fill="x", padx=14, pady=(0, 10))
        q_row = ctk.CTkFrame(hint_card, fg_color="transparent")
        q_row.pack(fill="x", padx=14, pady=(0, 12))
        ctk.CTkButton(
            q_row, text="Войти по SMS →", width=142, height=30, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color=C_ACCENT_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=lambda: self._select_section("sms"),
        ).pack(side="left", padx=(0, 8))
        ctk.CTkButton(
            q_row, text="Токен и ID вручную →", width=165, height=30, corner_radius=8,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=lambda: self._select_section("connection"),
        ).pack(side="left")
        self._register_item("accounts", "аккаунт настроить подключить второй домофон", hint_card)

    def _build_appearance_section(self, cfg: Dict[str, Any]) -> None:
        self._pending_scale = max(0.80, min(1.30, float(cfg.get("ui_scale", 1.0))))
        self._pending_light = bool(cfg.get("light_stream", False))

        sc_card = self._card(border_color=C_ARCHIVE)
        hdr = ctk.CTkFrame(sc_card, fg_color="transparent")
        hdr.pack(fill="x", padx=14, pady=(12, 6))
        ctk.CTkLabel(
            hdr, text="Масштаб интерфейса", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(side="left")
        self.scale_badge = ctk.CTkLabel(
            hdr,
            text=f"{int(round(self._pending_scale * 100))}%",
            fg_color=C_ARCHIVE_BG,
            text_color=C_ACCENT_TEXT,
            corner_radius=8,
            font=("Consolas", 12, "bold"),
            padx=10,
            pady=3,
        )
        self.scale_badge.pack(side="right")

        self.scale_slider = ctk.CTkSlider(
            sc_card,
            from_=80,
            to=130,
            number_of_steps=10,
            height=16,
            fg_color="#252d40",
            progress_color=C_ARCHIVE,
            button_color=C_ARCHIVE,
            button_hover_color="#ffffff",
            command=self._on_scale_slider,
        )
        self.scale_slider.set(round(self._pending_scale * 100))
        self.scale_slider.pack(fill="x", padx=14, pady=(6, 4))

        bounds = ctk.CTkFrame(sc_card, fg_color="transparent")
        bounds.pack(fill="x", padx=14, pady=(0, 8))
        ctk.CTkLabel(bounds, text="80%", font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED).pack(side="left")
        ctk.CTkLabel(bounds, text="100%", font=(FONT_FAMILY, 10), text_color=C_TEXT_SUB).pack(side="left", expand=True)
        ctk.CTkLabel(bounds, text="130%", font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED).pack(side="right")

        self.scale_presets = ctk.CTkSegmentedButton(
            sc_card,
            values=["Мелкий 85%", "Обычный 100%", "Крупный 115%"],
            fg_color=C_CARD,
            selected_color=C_ARCHIVE,
            selected_hover_color="#2563eb",
            unselected_color=C_CARD,
            unselected_hover_color=C_CARD_HOVER,
            font=(FONT_FAMILY, 11, "bold"),
            command=self._on_scale_preset,
        )
        self.scale_presets.pack(fill="x", padx=14, pady=(0, 10))

        # Live visual preview card
        prev = ctk.CTkFrame(sc_card, fg_color=C_VOID, corner_radius=10, border_width=1, border_color=C_BORDER)
        prev.pack(fill="x", padx=14, pady=(0, 12))
        self.prev_title = ctk.CTkLabel(
            prev, text="Подъезд 1 • Предпросмотр масштаба", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT, anchor="w"
        )
        self.prev_title.pack(fill="x", padx=12, pady=(10, 6))
        self.prev_btn = ctk.CTkButton(
            prev, text="Открыть дверь", height=36, corner_radius=10,
            fg_color=C_DOOR, hover_color=C_DOOR, text_color="#ffffff",
            font=(FONT_FAMILY, 12, "bold"),
        )
        self.prev_btn.pack(fill="x", padx=12, pady=(0, 10))

        self._refresh_scale_preview()
        self._register_item(
            "appearance",
            "масштаб интерфейс размер шрифт кнопки ползунок крупнее мельче вид ui scale zoom",
            sc_card,
        )

        # Default stream quality card
        q_card = self._card()
        q_row = ctk.CTkFrame(q_card, fg_color="transparent")
        q_row.pack(fill="x", padx=14, pady=12)
        q_txt = ctk.CTkFrame(q_row, fg_color="transparent")
        q_txt.pack(side="left", fill="x", expand=True, padx=(0, 10))
        ctk.CTkLabel(
            q_txt, text="Качество видеопотока по умолчанию", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x")
        ctk.CTkLabel(
            q_txt, text="HD — 1080p чётко; SD — быстрее старт и меньше нагрузка",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w",
        ).pack(fill="x")
        self.quality_seg = ctk.CTkSegmentedButton(
            q_row,
            values=["HD", "SD"],
            fg_color=C_CARD,
            selected_color=C_ARCHIVE,
            selected_hover_color="#2563eb",
            unselected_color=C_CARD,
            unselected_hover_color=C_CARD_HOVER,
            font=(FONT_FAMILY, 11, "bold"),
            command=lambda _v: self._schedule_autosave(),
        )
        self.quality_seg.set("SD" if self._pending_light else "HD")
        self.quality_seg.pack(side="right")
        self._register_item("appearance", "видео качество поток hd sd lightstream чёткость", q_card)

        # Color Theme picker card (5 themes)
        t_card = self._card()
        ctk.CTkLabel(
            t_card, text="Тема оформления", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x", padx=14, pady=(12, 4))
        ctk.CTkLabel(
            t_card, text="Выберите цветовую палитру интерфейса (применяется после перезапуска окна)",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w",
        ).pack(fill="x", padx=14, pady=(0, 8))

        t_grid = ctk.CTkFrame(t_card, fg_color="transparent")
        t_grid.pack(fill="x", padx=14, pady=(0, 12))
        t_grid.grid_columnconfigure((0, 1, 2), weight=1)
        for idx, (tid, tinfo) in enumerate(THEMES.items()):
            r_i, c_i = divmod(idx, 3)
            btn = ctk.CTkButton(
                t_grid,
                text=f"●  {tinfo['name']}",
                height=36,
                corner_radius=9,
                anchor="w",
                fg_color=tinfo["surface"],
                hover_color=tinfo["card_hover"],
                border_width=2 if tid == self._pending_theme else 1,
                border_color=tinfo["accent"] if tid == self._pending_theme else tinfo["border"],
                text_color=tinfo["text"],
                font=(FONT_FAMILY, 11, "bold"),
                command=lambda k=tid: self._select_theme(k),
            )
            btn.grid(row=r_i, column=c_i, sticky="ew", padx=4, pady=4)
            self._theme_buttons[tid] = btn
        self._register_item("appearance", "тема цвет палитра тёмная светлая dark light emerald violet amber obsidian theme", t_card)

    def _select_theme(self, theme_id: str) -> None:
        self._pending_theme = theme_id
        for tid, btn in self._theme_buttons.items():
            tinfo = THEMES[tid]
            sel = (tid == theme_id)
            btn.configure(
                border_width=2 if sel else 1,
                border_color=tinfo["accent"] if sel else tinfo["border"],
            )
        self._update_restart_bar_visibility()
        self._schedule_autosave()

    def _on_scale_slider(self, val: float) -> None:
        pct = int(round(val / 5.0) * 5)
        self._pending_scale = max(0.80, min(1.30, pct / 100.0))
        self._refresh_scale_preview()
        self._schedule_autosave()

    def _on_scale_preset(self, label: str) -> None:
        if "85%" in label:
            self._pending_scale = 0.85
        elif "115%" in label:
            self._pending_scale = 1.15
        else:
            self._pending_scale = 1.00
        self.scale_slider.set(round(self._pending_scale * 100))
        self._refresh_scale_preview()
        self._schedule_autosave()

    def _refresh_scale_preview(self) -> None:
        pct = int(round(self._pending_scale * 100))
        self.scale_badge.configure(text=f"{pct}%")
        if pct == 85:
            self.scale_presets.set("Мелкий 85%")
        elif pct == 100:
            self.scale_presets.set("Обычный 100%")
        elif pct == 115:
            self.scale_presets.set("Крупный 115%")
        else:
            self.scale_presets.set("")
        ts = max(10, int(round(13 * self._pending_scale)))
        bs = max(10, int(round(12 * self._pending_scale)))
        bh = max(28, int(round(36 * self._pending_scale)))
        self.prev_title.configure(font=(FONT_FAMILY, ts, "bold"))
        self.prev_btn.configure(font=(FONT_FAMILY, bs, "bold"), height=bh)
        self._update_restart_bar_visibility()

    def _build_sms_section(self) -> None:
        sms_card = self._card()
        ctk.CTkLabel(
            sms_card, text="Быстрый вход по номеру телефона и SMS", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x", padx=14, pady=(12, 8))

        r1 = ctk.CTkFrame(sms_card, fg_color="transparent")
        r1.pack(fill="x", padx=14, pady=(0, 6))
        ctk.CTkLabel(r1, text="Телефон", width=74, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_phone = ctk.CTkEntry(
            r1, placeholder_text="+7 900 123-45-67", fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=32
        )
        self.e_phone.pack(side="left", fill="x", expand=True, padx=(4, 8))
        ctk.CTkButton(
            r1, text="Найти аккаунт", width=124, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color=C_ACCENT_TEXT, font=(FONT_FAMILY, 11, "bold"), command=self._sms_lookup,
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
            text="Автоматически получит Bearer Token и все ID домофона без снифферов трафика",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w", wraplength=500, justify="left",
        )
        self.sms_status.pack(fill="x", padx=14, pady=(4, 12))

        self._register_item(
            "sms",
            "вход смс sms телефон номер авторизация логин получить токен код адрес login phone",
            sms_card,
        )

    def _build_connection_section(self) -> None:
        conn_card = self._card()
        ctk.CTkLabel(
            conn_card, text="Bearer Token и идентификаторы Дом.ру", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x", padx=14, pady=(12, 8))

        tk_row = ctk.CTkFrame(conn_card, fg_color="transparent")
        tk_row.pack(fill="x", padx=14, pady=(0, 6))
        ctk.CTkLabel(tk_row, text="Bearer Token", width=102, anchor="w", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.e_token = ctk.CTkEntry(
            tk_row, show="•", fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=32
        )
        self.e_token.pack(side="left", fill="x", expand=True, padx=(4, 6))
        self.e_token.bind("<KeyRelease>", lambda _e: self._schedule_autosave())
        self.eye_btn = ctk.CTkButton(
            tk_row, text="Показать", width=76, height=32, corner_radius=7,
            fg_color=C_CARD, hover_color=C_CARD_HOVER, border_width=1, border_color=C_BORDER,
            text_color=C_TEXT_SUB, font=(FONT_FAMILY, 11), command=self._toggle_token_vis,
        )
        self.eye_btn.pack(side="right")

        grid = ctk.CTkFrame(conn_card, fg_color="transparent")
        grid.pack(fill="x", padx=14, pady=4)
        grid.grid_columnconfigure(1, weight=1)
        grid.grid_columnconfigure(3, weight=1)

        self.e_place = self._grid_field(grid, 0, 0, "Place ID", "")
        self.e_door = self._grid_field(grid, 0, 2, "Door ID", "")
        self.e_camera = self._grid_field(grid, 1, 0, "Camera ID", "")
        self.e_operator = self._grid_field(grid, 1, 2, "Operator", "2")

        test_row = ctk.CTkFrame(conn_card, fg_color="transparent")
        test_row.pack(fill="x", padx=14, pady=(8, 4))

        self.discover_btn = ctk.CTkButton(
            test_row, text="Автоопределить ID", width=152, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color=C_ACCENT_TEXT, font=(FONT_FAMILY, 11, "bold"), command=self._run_auto_discover,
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
            font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w", wraplength=500, justify="left",
        )
        self.test_status.pack(fill="x", padx=14, pady=(2, 12))

        self._register_item(
            "connection",
            "подключение токен bearer token place_id door_id camera_id operator api автоопределить проверить",
            conn_card,
        )

    def _build_system_section(self, cfg: Dict[str, Any]) -> None:
        # Individual searchable cards for crisp filtering!
        c1 = self._card()
        self.sw_tray = self._switch_row(
            c1, "Сворачивать в трей при закрытии (умный сон)",
            "Останавливает видеопоток в фоне (0% CPU), но ловит звонки и открывается при вызове",
            bool(cfg.get("minimize_to_tray", True)),
        )
        self._register_item("system", "трей сворачивать закрытие умный сон фон cpu tray minimize", c1)

        c1b = self._card()
        self.sw_start_tray = self._switch_row(
            c1b, "Запускать свёрнутым в трей (при старте)",
            "Если выключено — при каждом запуске окно сразу открывается на экране",
            bool(cfg.get("start_in_tray", False)),
        )
        self._register_item("system", "запуск трей старт свёрнутым тихий старт start tray hidden", c1b)

        c2 = self._card()
        self.sw_autostart = self._switch_row(
            c2, "Автозапуск с Windows",
            "Запускает приложение автоматически при входе в систему",
            is_windows_autostart_enabled(),
        )
        self._register_item("system", "автозапуск windows старт загрузка системы autostart startup", c2)

        c3 = self._card()
        self.sw_confirm = self._switch_row(
            c3, "Подтверждать открытие двери (2 клика)",
            "Защита от случайного нажатия: кнопка потребует повторного клика в течение 3 сек",
            bool(cfg.get("confirm_open", False)),
        )
        self._register_item("system", "подтверждать дверь открытие защита клик безопасность confirm door", c3)

        c4 = self._card()
        cour_row = ctk.CTkFrame(c4, fg_color="transparent")
        cour_row.pack(fill="x", padx=14, pady=12)
        txt = ctk.CTkFrame(cour_row, fg_color="transparent")
        txt.pack(side="left", fill="x", expand=True, padx=(0, 10))
        ctk.CTkLabel(
            txt, text="Длительность «Режима курьера»", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w"
        ).pack(fill="x")
        ctk.CTkLabel(
            txt, text="На сколько минут включается авто-открытие при следующем звонке",
            font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w",
        ).pack(fill="x")
        self.courier_seg = ctk.CTkSegmentedButton(
            cour_row, values=["5 мин", "15 мин", "30 мин", "60 мин"],
            fg_color=C_CARD, selected_color=C_ARCHIVE, selected_hover_color="#2563eb",
            unselected_color=C_CARD, unselected_hover_color=C_CARD_HOVER,
            font=(FONT_FAMILY, 11, "bold"),
            command=lambda _v: self._schedule_autosave(),
        )
        cur_min = int(cfg.get("courier_mode_minutes", 15))
        self.courier_seg.set(f"{cur_min} мин" if cur_min in (5, 15, 30, 60) else "15 мин")
        self.courier_seg.pack(side="right")
        self._register_item("system", "курьер автооткрытие авто-открытие таймер минуты доставка courier", c4)

    def _build_notifications_section(self, cfg: Dict[str, Any]) -> None:
        c1 = self._card()
        self.sw_sound = self._switch_row(
            c1, "Звук при входящем звонке",
            "Проигрывать системный сигнал при новом вызове в домофон",
            bool(cfg.get("sound_on_call", True)),
        )
        self._register_item("notifications", "звук сигнал звонок пищать аудио sound ring bell", c1)

        c2 = self._card()
        self.sw_toast = self._switch_row(
            c2, "Системные уведомления Windows",
            "Показывать всплывающее уведомление справа снизу при звонке",
            bool(cfg.get("toast_on_call", True)),
        )
        self._register_item("notifications", "уведомления windows тост всплывающее оповещения toast notification", c2)

        c3 = self._card()
        self.sw_dnd = self._switch_row(
            c3, "Ночной режим «Не беспокоить»",
            "Не пищать и не разворачивать окно из трея ночью (звонки всё равно запишутся)",
            bool(cfg.get("dnd_enabled", False)),
        )
        hours_row = ctk.CTkFrame(c3, fg_color="transparent")
        hours_row.pack(fill="x", padx=14, pady=(2, 12))
        ctk.CTkLabel(hours_row, text="Тихо с", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        hours_list = [f"{h:02d}:00" for h in range(24)]
        self.dnd_start = ctk.CTkOptionMenu(
            hours_row, values=hours_list, width=86, height=28, fg_color=C_CARD,
            button_color=C_CARD_HOVER, button_hover_color="#2a344c", dropdown_fg_color=C_SURFACE,
            command=lambda _v: self._schedule_autosave(),
        )
        self.dnd_start.set(f"{int(cfg.get('dnd_start_hour', 23)):02d}:00")
        self.dnd_start.pack(side="left", padx=8)
        ctk.CTkLabel(hours_row, text="до", font=(FONT_FAMILY, 12), text_color=C_TEXT_SUB).pack(side="left")
        self.dnd_end = ctk.CTkOptionMenu(
            hours_row, values=hours_list, width=86, height=28, fg_color=C_CARD,
            button_color=C_CARD_HOVER, button_hover_color="#2a344c", dropdown_fg_color=C_SURFACE,
            command=lambda _v: self._schedule_autosave(),
        )
        self.dnd_end.set(f"{int(cfg.get('dnd_end_hour', 8)):02d}:00")
        self.dnd_end.pack(side="left", padx=8)
        self._register_item("notifications", "ночной тихие часы не беспокоить ночь dnd quiet sleep", c3)

    def _build_updates_section(self, cfg: Dict[str, Any]) -> None:
        c1 = self._card(border_color=C_ARCHIVE)
        local_sha = get_local_commit(self._app_dir, cfg)
        ver_str = f"v{APP_VERSION}" + (f" ({local_sha})" if local_sha else "")

        hdr = ctk.CTkFrame(c1, fg_color="transparent")
        hdr.pack(fill="x", padx=14, pady=(12, 4))
        ctk.CTkLabel(
            hdr, text="Дом.ру Интерком Pro", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT
        ).pack(side="left")
        ctk.CTkLabel(
            hdr, text=ver_str, fg_color=C_ARCHIVE_BG, text_color=C_ACCENT_TEXT,
            corner_radius=6, font=("Consolas", 11, "bold"), padx=8, pady=2,
        ).pack(side="right")

        ctk.CTkLabel(
            c1,
            text=f"Репозиторий: {GITHUB_REPO_URL}",
            font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w",
        ).pack(fill="x", padx=14, pady=(0, 10))

        btn_row = ctk.CTkFrame(c1, fg_color="transparent")
        btn_row.pack(fill="x", padx=14, pady=(0, 8))

        self.check_upd_btn = ctk.CTkButton(
            btn_row, text="Проверить обновления", width=174, height=32, corner_radius=8,
            fg_color=C_ARCHIVE, hover_color="#2563eb", text_color="#ffffff",
            font=(FONT_FAMILY, 11, "bold"), command=self._check_updates_now,
        )
        self.check_upd_btn.pack(side="left", padx=(0, 8))

        self.apply_upd_btn = ctk.CTkButton(
            btn_row, text="⬇ Обновить сейчас", width=152, height=32, corner_radius=8,
            fg_color=C_SUCCESS, hover_color="#059669", text_color="#ffffff",
            font=(FONT_FAMILY, 11, "bold"), command=self._apply_update_now,
        )

        self.restart_upd_btn = ctk.CTkButton(
            btn_row, text="Перезапустить", width=130, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color=C_ACCENT_TEXT, font=(FONT_FAMILY, 11, "bold"), command=self._restart_after_update,
        )

        ctk.CTkButton(
            btn_row, text="Открыть GitHub", width=124, height=32, corner_radius=8,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=lambda: webbrowser.open(GITHUB_REPO_URL),
        ).pack(side="right")

        self.upd_status = ctk.CTkLabel(
            c1,
            text="Нажмите «Проверить обновления», чтобы сверить версию с GitHub",
            font=(FONT_FAMILY, 11), text_color=C_TEXT_SUB, anchor="w", wraplength=510, justify="left",
        )
        self.upd_status.pack(fill="x", padx=14, pady=(2, 12))

        self._register_item(
            "updates",
            "обновления апдейт гитхаб github версия проверить скачать update release commit",
            c1,
        )

        c2 = self._card()
        self.sw_auto_update = self._switch_row(
            c2, "Проверять обновления при запуске",
            "Тихо проверяет GitHub при старте и показывает уведомление, если вышла новая версия",
            bool(cfg.get("check_updates_on_start", True)),
        )
        self._register_item("updates", "автопроверка обновлений при запуске старт github update", c2)

        c3 = self._card()
        fb_hdr = ctk.CTkFrame(c3, fg_color="transparent")
        fb_hdr.pack(fill="x", padx=14, pady=(12, 4))
        ctk.CTkLabel(
            fb_hdr, text="💬 Обратная связь и опрос", font=(FONT_FAMILY, 13, "bold"), text_color=C_TEXT
        ).pack(side="left")
        ctk.CTkLabel(
            fb_hdr, text="Анонимно", fg_color=C_SUCCESS_BG, text_color=C_SUCCESS,
            corner_radius=6, font=(FONT_FAMILY, 10, "bold"), padx=8, pady=2,
        ).pack(side="right")
        ctk.CTkLabel(
            c3,
            text="Поделитесь впечатлениями, идеями или багами — отправляется только то, что вы укажете в форме (без токенов и адресов).",
            font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w", wraplength=500, justify="left",
        ).pack(fill="x", padx=14, pady=(0, 10))
        fb_btns = ctk.CTkFrame(c3, fg_color="transparent")
        fb_btns.pack(fill="x", padx=14, pady=(0, 12))
        ctk.CTkButton(
            fb_btns, text="💬 Пройти опрос / оставить отзыв", width=228, height=32, corner_radius=8,
            fg_color=C_ARCHIVE_BG, hover_color="#1b3566", border_width=1, border_color=C_ARCHIVE,
            text_color=C_ACCENT_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=lambda: FeedbackModal(self, is_auto_prompt=False),
        ).pack(side="left", padx=(0, 8))
        ctk.CTkButton(
            fb_btns, text="Открыть форму в браузере", width=178, height=32, corner_radius=8,
            fg_color=C_CARD_HOVER, hover_color="#2a344c", border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, font=(FONT_FAMILY, 11, "bold"),
            command=lambda: webbrowser.open(FEEDBACK_FORM_VIEW_URL),
        ).pack(side="left")
        self._register_item(
            "updates",
            "отзыв фидбек опрос обратная связь идея баг предложение оценить feedback survey",
            c3,
        )

    def _check_updates_now(self) -> None:
        self.check_upd_btn.configure(state="disabled", text="Проверяю...")
        self.apply_upd_btn.pack_forget()
        self.restart_upd_btn.pack_forget()
        self.upd_status.configure(text="Связываюсь с GitHub...", text_color=C_AMBER)

        def _worker():
            info = check_for_updates(self._app_dir, self._orig_cfg)

            def _apply():
                if not self.winfo_exists():
                    return
                self.check_upd_btn.configure(state="normal", text="Проверить обновления")
                if not info.ok:
                    self.upd_status.configure(text=f"✕ {info.error}", text_color=C_DOOR)
                    return
                self._last_update_info = info
                if info.has_update:
                    self.upd_status.configure(
                        text=f"★ Доступно обновление: {info.remote_ref} ({info.date_str})\nИзменения: {info.summary}",
                        text_color=C_ACCENT_TEXT,
                    )
                    self.apply_upd_btn.configure(text="⬇ Обновить сейчас")
                    self.apply_upd_btn.pack(side="left", padx=(0, 8))
                else:
                    self.upd_status.configure(
                        text=f"✓ Установлена актуальная версия ({info.remote_ref}, {info.date_str})\nПоследний коммит: {info.summary}",
                        text_color=C_SUCCESS,
                    )
                    self.apply_upd_btn.configure(text="⬇ Синхронизировать")
                    self.apply_upd_btn.pack(side="left", padx=(0, 8))

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _apply_update_now(self) -> None:
        info = self._last_update_info
        if not info or not (info.remote_full_sha or info.remote_sha):
            return
        self.apply_upd_btn.configure(state="disabled", text="Загрузка...")
        self.upd_status.configure(text="Скачиваю обновлённые модули с GitHub и проверяю синтаксис...", text_color=C_AMBER)

        def _worker():
            ref = info.remote_full_sha or info.remote_sha
            ok, msg, _ = download_and_apply_update(self._app_dir, ref)

            def _done():
                if not self.winfo_exists():
                    if ok and self._on_restart:
                        if getattr(sys, "frozen", False):
                            self._on_restart(relaunch_self=False)
                        else:
                            self._on_restart()
                    return
                self.apply_upd_btn.configure(state="normal")
                if ok:
                    self._orig_cfg["installed_commit"] = info.remote_sha
                    try:
                        updated_cfg = self._build_candidate_cfg()
                        save_config(updated_cfg)
                        # Sync live app.cfg so quit_app() does NOT overwrite installed_commit with old SHA!
                        if self._on_save:
                            self._on_save(updated_cfg)
                    except Exception:
                        pass
                    self.apply_upd_btn.pack_forget()
                    if self._on_restart:
                        self.restart_upd_btn.pack(side="left", padx=(0, 8))
                    self.upd_status.configure(text="✓ " + msg + " Автоперезапуск...", text_color=C_SUCCESS)
                    if self._on_restart:
                        # Schedule on master root so closing Settings within 950ms doesn't cancel frozen EXE swap!
                        self.master.after(950, self._restart_after_update)
                else:
                    self.apply_upd_btn.configure(text="⬇ Повторить")
                    self.upd_status.configure(text="✕ " + msg, text_color=C_DOOR)

            try:
                self.master.after(0, _done)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _restart_after_update(self) -> None:
        cb = self._on_restart
        try:
            self.destroy()
        except Exception:
            pass
        if cb:
            # In frozen EXE mode, _apply_update.cmd handles relaunching the swapped EXE!
            if getattr(sys, "frozen", False):
                cb(relaunch_self=False)
            else:
                cb()

    # ------------------------------------------------------------------ NAVIGATION & SEARCH
    def _select_section(self, key: str) -> None:
        self._active_section = key
        if self.search_entry.get().strip():
            self.search_entry.delete(0, "end")
        self._refresh_visible_items()

    def _clear_search(self) -> None:
        self.search_entry.delete(0, "end")
        self._refresh_visible_items()

    def _refresh_visible_items(self) -> None:
        q = self.search_entry.get().strip().lower()
        if q:
            if not self.search_clear_btn.winfo_ismapped():
                self.search_clear_btn.pack(side="right", padx=(0, 4), pady=2)
        else:
            if self.search_clear_btn.winfo_ismapped():
                self.search_clear_btn.pack_forget()

        # Update left nav highlight
        for k, btn in self._nav_buttons.items():
            active = (not q) and (k == self._active_section)
            btn.configure(
                fg_color=C_ARCHIVE_BG if active else "transparent",
                text_color=C_ACCENT_TEXT if active else C_TEXT_SUB,
            )

        # Hide all first
        self.empty_search_lbl.pack_forget()
        for item in self._items:
            item["widget"].pack_forget()

        if q:
            self.section_heading.configure(text=f"Поиск: «{self.search_entry.get().strip()}»")
            shown = 0
            for item in self._items:
                if q in item["keywords"]:
                    item["widget"].pack(fill="x", pady=(0, 10))
                    shown += 1
            if shown == 0:
                self.empty_search_lbl.configure(text=f"По запросу «{self.search_entry.get().strip()}» ничего не найдено")
                self.empty_search_lbl.pack(pady=36)
        else:
            title_map = dict(self.SECTIONS)
            self.section_heading.configure(text=title_map.get(self._active_section, "Настройки"))
            for item in self._items:
                if item["section"] == self._active_section:
                    item["widget"].pack(fill="x", pady=(0, 10))

    def _sync_active_pill(self) -> None:
        lbl = self.e_label.get().strip() or f"Домофон {self._cur_idx + 1}"
        self.active_acc_pill.configure(text=f"● {lbl}")

    def _grid_field(self, parent, row: int, col: int, label: str, value: str) -> ctk.CTkEntry:
        ctk.CTkLabel(
            parent, text=label, font=(FONT_FAMILY, 11), text_color=C_TEXT_SUB, anchor="w"
        ).grid(row=row, column=col, sticky="w", padx=(0 if col == 0 else 12, 6), pady=4)
        entry = ctk.CTkEntry(parent, fg_color=C_CARD, border_color=C_BORDER, text_color=C_TEXT, height=30)
        entry.insert(0, value)
        entry.grid(row=row, column=col + 1, sticky="ew", pady=4)
        entry.bind("<KeyRelease>", lambda _e: self._schedule_autosave())
        return entry

    def _switch_row(self, parent, title: str, subtitle: str, initial: bool) -> ctk.CTkSwitch:
        row = ctk.CTkFrame(parent, fg_color="transparent")
        row.pack(fill="x", padx=14, pady=10)
        txt = ctk.CTkFrame(row, fg_color="transparent")
        txt.pack(side="left", fill="x", expand=True, padx=(0, 12))
        ctk.CTkLabel(txt, text=title, font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT, anchor="w").pack(fill="x")
        ctk.CTkLabel(
            txt, text=subtitle, font=(FONT_FAMILY, 10), text_color=C_TEXT_MUTED, anchor="w", wraplength=410, justify="left"
        ).pack(fill="x")
        sw = ctk.CTkSwitch(
            row, text="", width=42, onvalue=True, offvalue=False,
            fg_color=C_CARD_HOVER, progress_color=C_ARCHIVE,
            command=self._schedule_autosave,
        )
        if initial:
            sw.select()
        sw.pack(side="right")
        return sw

    def _account_menu_labels(self) -> List[str]:
        return [f"{i + 1}. {a.get('label') or f'Домофон {i + 1}'}" for i, a in enumerate(self._accounts)]

    def _save_form_into_current_account(self) -> None:
        if not (0 <= self._cur_idx < len(self._accounts)):
            return
        acc = self._accounts[self._cur_idx]
        lbl = self.e_label.get().strip()
        if lbl:
            acc["label"] = lbl
        acc["token"] = self.e_token.get().strip()
        acc["place_id"] = self.e_place.get().strip()
        acc["door_id"] = self.e_door.get().strip()
        acc["camera_id"] = self.e_camera.get().strip()
        acc["operator"] = self.e_operator.get().strip() or "2"

    def _load_account_into_form(self, idx: int) -> None:
        self._cur_idx = max(0, min(len(self._accounts) - 1, idx))
        acc = self._accounts[self._cur_idx]
        labels = self._account_menu_labels()
        self.acc_menu.configure(values=labels)
        self.acc_menu.set(labels[self._cur_idx])
        self.del_acc_btn.configure(state="normal" if len(self._accounts) > 1 else "disabled")

        for entry, val in [
            (self.e_label, acc.get("label") or ""),
            (self.e_token, acc.get("token") or ""),
            (self.e_place, acc.get("place_id") or ""),
            (self.e_door, acc.get("door_id") or ""),
            (self.e_camera, acc.get("camera_id") or ""),
            (self.e_operator, acc.get("operator") or "2"),
        ]:
            entry.delete(0, "end")
            entry.insert(0, str(val))

        self._sync_active_pill()
        self._found_contracts = []
        self.e_phone.delete(0, "end")
        self.e_sms.delete(0, "end")
        self.addr_menu.configure(values=["Сначала найдите аккаунт"], state="disabled")
        self.addr_menu.set("Сначала найдите аккаунт")
        self.sms_send_btn.configure(state="disabled")
        self.sms_confirm_btn.configure(state="disabled")
        self.test_status.configure(text="Вставьте Bearer Token и нажмите «Автоопределить ID»", text_color=C_TEXT_MUTED)

    def _on_select_account(self, choice: str) -> None:
        self._save_form_into_current_account()
        try:
            idx = int(choice.split(".")[0]) - 1
        except Exception:
            idx = 0
        self._load_account_into_form(idx)
        self._schedule_autosave()

    def _add_account(self) -> None:
        self._save_form_into_current_account()
        new_acc = make_account(f"Домофон {len(self._accounts) + 1}")
        self._accounts.append(new_acc)
        self._load_account_into_form(len(self._accounts) - 1)
        self.sms_status.configure(text="Добавлен новый слот! Войдите по SMS или вставьте Bearer Token.", text_color=C_ARCHIVE)
        self._select_section("sms")
        self._schedule_autosave()

    def _delete_account(self) -> None:
        if len(self._accounts) <= 1:
            return
        self._accounts.pop(self._cur_idx)
        self._load_account_into_form(max(0, self._cur_idx - 1))
        self._schedule_autosave()

    def _toggle_token_vis(self) -> None:
        self._token_visible = not self._token_visible
        self.e_token.configure(show="" if self._token_visible else "•")
        self.eye_btn.configure(text="Скрыть" if self._token_visible else "Показать")

    def _build_current_account_candidate(self) -> Dict[str, Any]:
        self._save_form_into_current_account()
        return copy.deepcopy(self._accounts[self._cur_idx])

    def _build_candidate_cfg(self) -> Dict[str, Any]:
        self._save_form_into_current_account()
        cfg = copy.deepcopy(self._orig_cfg)
        cfg["accounts"] = copy.deepcopy(self._accounts)
        ids = [a["id"] for a in self._accounts]
        if cfg.get("active_account_id") not in ids:
            cfg["active_account_id"] = self._accounts[self._cur_idx]["id"]
        cfg["minimize_to_tray"] = bool(self.sw_tray.get())
        cfg["start_in_tray"] = bool(self.sw_start_tray.get())
        cfg["ui_scale"] = round(float(self._pending_scale), 2)
        cfg["theme"] = self._pending_theme
        cfg["light_stream"] = (self.quality_seg.get() == "SD")
        cfg["confirm_open"] = bool(self.sw_confirm.get())
        cfg["sound_on_call"] = bool(self.sw_sound.get())
        cfg["toast_on_call"] = bool(self.sw_toast.get())
        cfg["courier_mode_minutes"] = int(self.courier_seg.get().split()[0])
        cfg["dnd_enabled"] = bool(self.sw_dnd.get())
        cfg["dnd_start_hour"] = int(self.dnd_start.get().split(":")[0])
        cfg["dnd_end_hour"] = int(self.dnd_end.get().split(":")[0])
        cfg["check_updates_on_start"] = bool(self.sw_auto_update.get())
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
        cand = self._build_current_account_candidate()
        self.sms_status.configure(text="Ищу аккаунт Дом.ру...", text_color=C_AMBER)

        def _worker():
            ok, msg, items = DomruAPI(cand).auth_lookup_phone(phone)

            def _apply():
                if not self.winfo_exists():
                    return
                if ok and items:
                    self._found_contracts = items
                    labels = [f"{i + 1}. {c.get('address') or c.get('accountId')}" for i, c in enumerate(items)]
                    self.addr_menu.configure(values=labels, state="normal")
                    self.addr_menu.set(labels[0])
                    self.sms_send_btn.configure(state="normal")
                    self.sms_status.configure(text="✓ " + msg + " — выберите адрес и нажмите «Получить SMS»", text_color=C_SUCCESS)
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _sms_send(self) -> None:
        contract = self._get_selected_contract()
        if not contract:
            self.sms_status.configure(text="✕ Сначала найдите аккаунт", text_color=C_DOOR)
            return
        phone = self.e_phone.get().strip()
        cand = self._build_current_account_candidate()
        self.sms_status.configure(text="Отправляю SMS...", text_color=C_AMBER)

        def _worker():
            ok, msg = DomruAPI(cand).auth_send_sms(phone, contract)

            def _apply():
                if not self.winfo_exists():
                    return
                if ok:
                    self.sms_confirm_btn.configure(state="normal")
                    self.e_sms.focus_set()
                    self.sms_status.configure(text="✓ " + msg + " — введите код и нажмите «Войти»", text_color=C_SUCCESS)
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _sms_confirm(self) -> None:
        contract = self._get_selected_contract()
        if not contract:
            return
        phone = self.e_phone.get().strip()
        code = self.e_sms.get().strip()
        cand = self._build_current_account_candidate()
        target_acc_id = str(cand.get("id") or "")
        self.sms_status.configure(text="Подтверждаю код и получаю токен...", text_color=C_AMBER)

        def _worker():
            ok, msg, auth = DomruAPI(cand).auth_confirm_sms(phone, contract, code)

            def _apply():
                if not self.winfo_exists():
                    return
                if ok and auth:
                    target_idx = next((i for i, a in enumerate(self._accounts) if str(a.get("id")) == target_acc_id), None)
                    if target_idx is None:
                        return
                    pref_place = str(contract.get("placeId") or "").strip()
                    acc = self._accounts[target_idx]
                    acc["token"] = auth["token"]
                    acc["refresh_token"] = auth.get("refresh_token", "")
                    if auth.get("operator"):
                        acc["operator"] = auth["operator"]
                    if pref_place:
                        acc["place_id"] = pref_place
                    if target_idx == self._cur_idx:
                        self.e_token.delete(0, "end")
                        self.e_token.insert(0, auth["token"])
                        if auth.get("operator"):
                            self.e_operator.delete(0, "end")
                            self.e_operator.insert(0, auth["operator"])
                        if pref_place:
                            self.e_place.delete(0, "end")
                            self.e_place.insert(0, pref_place)
                    self.sms_status.configure(text="✓ Токен получен! Определяю ID домофона...", text_color=C_SUCCESS)
                    self._run_auto_discover(preferred_place_id=pref_place or None, target_acc_id=target_acc_id)
                else:
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _run_auto_discover(self, preferred_place_id: Optional[str] = None, target_acc_id: Optional[str] = None) -> None:
        if target_acc_id:
            t_idx = next((i for i, a in enumerate(self._accounts) if str(a.get("id")) == target_acc_id), None)
            if t_idx is None:
                return
            if t_idx == self._cur_idx:
                cand = self._build_current_account_candidate()
            else:
                cand = copy.deepcopy(self._accounts[t_idx])
        else:
            cand = self._build_current_account_candidate()
            target_acc_id = str(cand.get("id") or "")
        self.test_status.configure(text="Ищу адреса, двери и камеры по токену...", text_color=C_AMBER)

        def _worker():
            ok, msg, found = DomruAPI(cand).auto_discover(preferred_place_id=preferred_place_id)

            def _apply():
                if not self.winfo_exists():
                    return
                if ok and found:
                    target_idx = next((i for i, a in enumerate(self._accounts) if str(a.get("id")) == target_acc_id), None)
                    if target_idx is None:
                        return
                    acc = self._accounts[target_idx]
                    for key in ("place_id", "door_id", "camera_id", "operator"):
                        acc[key] = str(found.get(key) or "")
                    cur_lbl = str(acc.get("label") or "").strip()
                    if found.get("label") and (not cur_lbl or cur_lbl.startswith(("Основной", "Домофон ", "Новый домофон"))):
                        acc["label"] = str(found["label"])
                    if "timezone_offset" in found:
                        acc["timezone_offset"] = found["timezone_offset"]
                    if target_idx == self._cur_idx:
                        self._load_account_into_form(target_idx)
                    labels = self._account_menu_labels()
                    self.acc_menu.configure(values=labels)
                    self.acc_menu.set(labels[self._cur_idx])
                    self._sync_active_pill()
                    self.test_status.configure(text="✓ " + msg, text_color=C_SUCCESS)
                    self.sms_status.configure(text="✓ " + msg + " — сохраняю автоматически...", text_color=C_SUCCESS)
                    self._commit_save(silent=True)
                else:
                    self.test_status.configure(text="✕ " + msg, text_color=C_DOOR)
                    self.sms_status.configure(text="✕ " + msg, text_color=C_DOOR)

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _run_test(self) -> None:
        cand = self._build_current_account_candidate()
        self.test_status.configure(text="Проверяю...", text_color=C_AMBER)

        def _worker():
            ok, msg, _ = DomruAPI(cand).test_connection()
            color = C_SUCCESS if ok else C_DOOR
            prefix = "✓ " if ok else "✕ "

            def _apply():
                if self.winfo_exists():
                    self.test_status.configure(text=prefix + msg, text_color=color)

            try:
                self.master.after(0, _apply)
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    def _update_restart_bar_visibility(self) -> None:
        scale_changed = abs(self._pending_scale - self._initial_scale) >= 0.01
        theme_changed = self._pending_theme != self._initial_theme
        if scale_changed or theme_changed:
            parts = []
            if theme_changed:
                parts.append(f"тема «{THEMES.get(self._pending_theme, {}).get('name', self._pending_theme)}»")
            if scale_changed:
                parts.append(f"масштаб {int(round(self._pending_scale * 100))}%")
            self.restart_bar_lbl.configure(text=f"Сохранено ({', '.join(parts)}) — перезапустите окно")
            if not self.restart_bar.winfo_ismapped():
                self.restart_bar.pack(fill="x", side="bottom", before=self.main_body)
                self.restart_bar_div.pack(fill="x", side="bottom", before=self.main_body)
        else:
            if self.restart_bar.winfo_ismapped():
                self.restart_bar.pack_forget()
                self.restart_bar_div.pack_forget()

    def _schedule_autosave(self, *_args) -> None:
        if self._suppress_autosave:
            return
        self._has_unsaved = True
        if self._autosave_after_id is not None:
            try:
                self.after_cancel(self._autosave_after_id)
            except Exception:
                pass
        self.autosave_pill.configure(text="◌ Сохранение через 3с...", text_color=C_AMBER)
        self._autosave_after_id = self.after(3000, lambda: self._commit_save(silent=True))

    def _commit_save(self, silent: bool = True) -> None:
        if self._autosave_after_id is not None:
            try:
                self.after_cancel(self._autosave_after_id)
            except Exception:
                pass
            self._autosave_after_id = None
        new_cfg = self._build_candidate_cfg()
        set_windows_autostart(
            bool(self.sw_autostart.get()),
            self._script_path,
            start_in_tray=bool(new_cfg.get("start_in_tray", False)),
        )
        creds_changed = new_cfg.get("accounts") != self._orig_cfg.get("accounts")
        self._orig_cfg = copy.deepcopy(new_cfg)
        self._has_unsaved = False
        self._on_save(new_cfg, creds_changed, silent=silent)
        if self.winfo_exists():
            self.autosave_pill.configure(text="✓ Сохранено", text_color=C_SUCCESS)

    def _apply_and_restart_now(self) -> None:
        self._commit_save(silent=True)
        cb = self._on_restart
        try:
            self.destroy()
        except Exception:
            pass
        if cb:
            cb()

    def _close_modal(self) -> None:
        if self._has_unsaved:
            self._commit_save(silent=True)
        self.destroy()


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
            ("Z", "Цифровой зум видео (1x / 1.5x / 2.5x / 4x)"),
            ("S", "Сделать скриншот (сохраняется в Галерею)"),
            ("R", "Начать / Остановить запись MP4 (ffmpeg)"),
            ("L", "Вернуться в прямой эфир (LIVE)"),
            ("← / →", "Перемотка архива на -15с / +15с"),
            ("P", "Мини-режим (PiP) в углу экрана"),
            ("T", "Закрепить поверх всех окон"),
            ("E", "Показать / Скрыть боковую панель"),
            ("G", "Режим Мультикамера (2+ камеры сразу / 1x)"),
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


class FeedbackModal(ctk.CTkToplevel):
    """Voluntary, transparent in-app feedback survey (posts directly to Google Forms)."""

    _RATING_LABELS = {
        0: "Выберите оценку (1–5)",
        1: "1 / 5 — Есть серьёзные проблемы",
        2: "2 / 5 — Многое нужно доработать",
        3: "3 / 5 — Неплохо, но есть нюансы",
        4: "4 / 5 — Хорошо, удобно пользоваться",
        5: "5 / 5 — Отлично!",
    }

    _FEATURES = [
        "Живое видео",
        "Архив и таймлайн",
        "SIP-звонки",
        "Режим курьера",
        "Мультикамера",
        "Мини-плеер (PiP)",
        "Скриншоты / MP4",
        "Умный трей",
    ]

    def __init__(
        self,
        master,
        is_auto_prompt: bool = False,
        on_done: Optional[Callable[[bool], None]] = None,
    ):
        super().__init__(master)
        self._on_done = on_done
        self._submitted = False
        self._sending = False
        self._rating = 0
        self._selected_features: List[str] = []

        self.title("Обратная связь — Дом.ру Интерком Pro")
        self.configure(fg_color=C_VOID)
        self.geometry("560x640")
        self.resizable(False, False)
        self.after(20, lambda: apply_windows_dark_chrome(self))
        self.protocol("WM_DELETE_WINDOW", self._close)
        self.grab_set()

        # Header
        hdr = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0)
        hdr.pack(fill="x")
        hdr_in = ctk.CTkFrame(hdr, fg_color="transparent")
        hdr_in.pack(fill="x", padx=20, pady=(14, 12))
        title_row = ctk.CTkFrame(hdr_in, fg_color="transparent")
        title_row.pack(fill="x")
        ctk.CTkLabel(
            title_row,
            text="💬 Как вам Дом.ру Интерком Pro?",
            font=(FONT_FAMILY, 16, "bold"),
            text_color=C_TEXT,
        ).pack(side="left")
        ctk.CTkLabel(
            title_row,
            text="🔒 Анонимно",
            fg_color=C_SUCCESS_BG,
            text_color=C_SUCCESS,
            corner_radius=6,
            font=(FONT_FAMILY, 10, "bold"),
            padx=8,
            pady=2,
        ).pack(side="right")
        sub_txt = (
            "Быстрый опрос на 30 секунд после обновления. Отправляются только поля ниже — никаких токенов, адресов или фоновой слежки."
            if is_auto_prompt
            else "Расскажите, чем пользуетесь, что работает хорошо и какие баги/идеи добавить. Никаких токенов и личных данных."
        )
        ctk.CTkLabel(
            hdr_in,
            text=sub_txt,
            font=(FONT_FAMILY, 11),
            text_color=C_TEXT_MUTED,
            anchor="w",
            wraplength=516,
            justify="left",
        ).pack(fill="x", pady=(4, 0))

        body = ctk.CTkScrollableFrame(self, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=16, pady=10)

        # 1. Rating stars card
        rate_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        rate_card.pack(fill="x", pady=(0, 10))
        ctk.CTkLabel(
            rate_card, text="1. Общая оценка приложения", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT
        ).pack(anchor="w", padx=14, pady=(10, 6))
        stars_row = ctk.CTkFrame(rate_card, fg_color="transparent")
        stars_row.pack(fill="x", padx=14, pady=(0, 6))
        self._star_btns: List[ctk.CTkButton] = []
        for idx in range(1, 6):
            b = ctk.CTkButton(
                stars_row,
                text=f"★ {idx}",
                width=74,
                height=34,
                corner_radius=8,
                fg_color=C_CARD,
                hover_color=C_CARD_HOVER,
                border_width=1,
                border_color=C_BORDER,
                text_color=C_TEXT_SUB,
                font=(FONT_FAMILY, 12, "bold"),
                command=lambda n=idx: self._set_rating(n),
            )
            b.pack(side="left", padx=(0, 8))
            self._star_btns.append(b)
        self._rating_lbl = ctk.CTkLabel(
            rate_card, text=self._RATING_LABELS[0], font=(FONT_FAMILY, 11), text_color=C_TEXT_MUTED, anchor="w"
        )
        self._rating_lbl.pack(fill="x", padx=14, pady=(0, 10))

        # 2. Features multi-select chips
        feat_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        feat_card.pack(fill="x", pady=(0, 10))
        ctk.CTkLabel(
            feat_card, text="2. Чем пользуетесь чаще всего?", font=(FONT_FAMILY, 12, "bold"), text_color=C_TEXT
        ).pack(anchor="w", padx=14, pady=(10, 6))
        self._feat_btns: Dict[str, ctk.CTkButton] = {}
        grid_f = ctk.CTkFrame(feat_card, fg_color="transparent")
        grid_f.pack(fill="x", padx=14, pady=(0, 10))
        for i, feat in enumerate(self._FEATURES):
            r_i, c_i = divmod(i, 4)
            btn = ctk.CTkButton(
                grid_f,
                text=feat,
                height=30,
                corner_radius=8,
                fg_color=C_CARD,
                hover_color=C_CARD_HOVER,
                border_width=1,
                border_color=C_BORDER,
                text_color=C_TEXT_SUB,
                font=(FONT_FAMILY, 11, "bold"),
                command=lambda f=feat: self._toggle_feature(f),
            )
            btn.grid(row=r_i, column=c_i, padx=(0, 6), pady=(0, 6), sticky="ew")
            grid_f.grid_columnconfigure(c_i, weight=1)
            self._feat_btns[feat] = btn

        # 3. Location (optional)
        loc_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        loc_card.pack(fill="x", pady=(0, 10))
        ctk.CTkLabel(
            loc_card,
            text="3. Откуда вы? (город / страна, по желанию)",
            font=(FONT_FAMILY, 12, "bold"),
            text_color=C_TEXT,
        ).pack(anchor="w", padx=14, pady=(10, 4))
        self._loc_entry = ctk.CTkEntry(
            loc_card,
            height=34,
            fg_color=C_CARD,
            border_color=C_BORDER,
            text_color=C_TEXT,
            placeholder_text="Например: Санкт-Петербург, Россия",
            font=(FONT_FAMILY, 12),
        )
        self._loc_entry.pack(fill="x", padx=14, pady=(0, 10))

        # 4. Comment / Bugs / Ideas
        msg_card = ctk.CTkFrame(body, fg_color=C_SURFACE, corner_radius=12, border_width=1, border_color=C_BORDER)
        msg_card.pack(fill="x", pady=(0, 6))
        ctk.CTkLabel(
            msg_card,
            text="4. Отзыв, найденные баги или идеи для обновлений",
            font=(FONT_FAMILY, 12, "bold"),
            text_color=C_TEXT,
        ).pack(anchor="w", padx=14, pady=(10, 4))
        self._comment_box = ctk.CTkTextbox(
            msg_card,
            height=84,
            fg_color=C_CARD,
            border_width=1,
            border_color=C_BORDER,
            text_color=C_TEXT,
            font=(FONT_FAMILY, 12),
        )
        self._comment_box.pack(fill="x", padx=14, pady=(0, 8))
        ctk.CTkLabel(
            msg_card,
            text=f"Автоматически добавится только версия: {get_platform_summary()}",
            font=(FONT_FAMILY, 10),
            text_color=C_TEXT_MUTED,
            anchor="w",
        ).pack(fill="x", padx=14, pady=(0, 10))

        # Status + Footer
        self._status_lbl = ctk.CTkLabel(
            self, text="", font=(FONT_FAMILY, 11, "bold"), text_color=C_TEXT_SUB, anchor="w"
        )
        self._status_lbl.pack(fill="x", padx=20, pady=(2, 4))

        footer = ctk.CTkFrame(self, fg_color=C_SURFACE, corner_radius=0, height=58)
        footer.pack(fill="x", side="bottom")
        footer.pack_propagate(False)

        ctk.CTkButton(
            footer,
            text="Не сейчас" if is_auto_prompt else "Закрыть",
            width=112,
            height=34,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 11, "bold"),
            command=self._close,
        ).pack(side="left", padx=(18, 8), pady=12)

        ctk.CTkButton(
            footer,
            text="Открыть в браузере",
            width=142,
            height=34,
            corner_radius=8,
            fg_color=C_CARD,
            hover_color=C_CARD_HOVER,
            border_width=1,
            border_color=C_BORDER,
            text_color=C_TEXT_SUB,
            font=(FONT_FAMILY, 11),
            command=lambda: webbrowser.open(FEEDBACK_FORM_VIEW_URL),
        ).pack(side="left", pady=12)

        self._send_btn = ctk.CTkButton(
            footer,
            text="Отправить отзыв",
            width=168,
            height=34,
            corner_radius=8,
            fg_color=C_ARCHIVE,
            hover_color="#2563eb",
            text_color="#ffffff",
            font=(FONT_FAMILY, 12, "bold"),
            command=self._submit,
        )
        self._send_btn.pack(side="right", padx=18, pady=12)

        self.bind("<Escape>", lambda _e: self._close())

    def _set_rating(self, val: int) -> None:
        self._rating = val
        for i, btn in enumerate(self._star_btns, start=1):
            active = i <= val
            btn.configure(
                fg_color="#2c200b" if active else C_CARD,
                border_color=C_AMBER if active else C_BORDER,
                text_color=C_AMBER if active else C_TEXT_SUB,
            )
        self._rating_lbl.configure(
            text=self._RATING_LABELS.get(val, ""),
            text_color=C_AMBER if val > 0 else C_TEXT_MUTED,
        )

    def _toggle_feature(self, feat: str) -> None:
        if feat in self._selected_features:
            self._selected_features.remove(feat)
            active = False
        else:
            self._selected_features.append(feat)
            active = True
        btn = self._feat_btns[feat]
        btn.configure(
            fg_color=C_ARCHIVE_BG if active else C_CARD,
            border_color=C_ARCHIVE if active else C_BORDER,
            text_color=C_ACCENT_TEXT if active else C_TEXT_SUB,
        )

    def _submit(self) -> None:
        if self._sending:
            return
        loc = self._loc_entry.get().strip()
        comment = self._comment_box.get("1.0", "end").strip()
        if self._rating == 0 and not self._selected_features and not comment and not loc:
            self._status_lbl.configure(
                text="Выберите оценку или напишите хотя бы пару слов перед отправкой",
                text_color=C_AMBER,
            )
            return
        self._sending = True
        self._send_btn.configure(state="disabled", text="Отправляю...")
        self._status_lbl.configure(text="Отправка отзыва...", text_color=C_TEXT_SUB)
        rating_val = self._rating
        feats_val = list(self._selected_features)

        def _worker():
            ok, msg = submit_feedback(rating_val, feats_val, loc, comment)

            def _apply():
                if not self.winfo_exists():
                    return
                self._sending = False
                if ok:
                    self._submitted = True
                    self._status_lbl.configure(text=f"✓ {msg}", text_color=C_SUCCESS)
                    self._send_btn.configure(text="✓ Отправлено", fg_color=C_SUCCESS)
                    self.after(1100, self._close)
                else:
                    self._status_lbl.configure(text=f"✕ {msg}", text_color=C_DOOR)
                    self._send_btn.configure(state="normal", text="Повторить отправку")

            self.after(0, _apply)

        threading.Thread(target=_worker, daemon=True).start()

    def _close(self) -> None:
        cb = self._on_done
        self._on_done = None
        try:
            self.destroy()
        finally:
            if cb:
                cb(self._submitted)
