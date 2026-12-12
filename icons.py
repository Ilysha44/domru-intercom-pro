import io
from typing import Dict, Tuple

import customtkinter as ctk
from PIL import Image, ImageDraw, ImageOps

SCALE = 4


def _canvas(size: int) -> Tuple[Image.Image, ImageDraw.ImageDraw, int]:
    s = size * SCALE
    img = Image.new("RGBA", (s, s), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    return img, draw, s


def _finalize(img: Image.Image, size: int) -> ctk.CTkImage:
    resized = img.resize((size, size), Image.Resampling.LANCZOS)
    return ctk.CTkImage(light_image=resized, dark_image=resized, size=(size, size))


def _w(s: int, frac: float = 0.085) -> int:
    return max(2, int(round(s * frac)))


def make_icon(name: str, size: int = 18, color: str = "#f1f5f9") -> ctk.CTkImage:
    img, d, s = _canvas(size)
    w = _w(s)
    p = s * 0.14  # padding

    if name == "lock_closed":
        # Shackle
        d.arc([s * 0.30, s * 0.14, s * 0.70, s * 0.56], 180, 360, fill=color, width=w)
        d.line([s * 0.30, s * 0.34, s * 0.30, s * 0.48], fill=color, width=w)
        d.line([s * 0.70, s * 0.34, s * 0.70, s * 0.48], fill=color, width=w)
        # Body
        d.rounded_rectangle([s * 0.20, s * 0.44, s * 0.80, s * 0.88], radius=s * 0.12, outline=color, width=w)
        # Keyhole dot
        r = s * 0.075
        d.ellipse([s * 0.50 - r, s * 0.65 - r, s * 0.50 + r, s * 0.65 + r], fill=color)

    elif name == "lock_open":
        # Open shackle shifted up-right
        d.arc([s * 0.32, s * 0.10, s * 0.72, s * 0.50], 180, 360, fill=color, width=w)
        d.line([s * 0.32, s * 0.30, s * 0.32, s * 0.46], fill=color, width=w)
        # Body
        d.rounded_rectangle([s * 0.20, s * 0.44, s * 0.80, s * 0.88], radius=s * 0.12, fill=color)
        r = s * 0.075
        d.ellipse([s * 0.50 - r, s * 0.65 - r, s * 0.50 + r, s * 0.65 + r], fill="#064e3b")

    elif name == "volume_on":
        # Speaker cone
        poly = [
            (s * 0.14, s * 0.38),
            (s * 0.32, s * 0.38),
            (s * 0.52, s * 0.20),
            (s * 0.52, s * 0.80),
            (s * 0.32, s * 0.62),
            (s * 0.14, s * 0.62),
        ]
        d.polygon(poly, fill=color)
        # Sound waves
        d.arc([s * 0.46, s * 0.30, s * 0.72, s * 0.70], -55, 55, fill=color, width=w)
        d.arc([s * 0.52, s * 0.18, s * 0.88, s * 0.82], -55, 55, fill=color, width=w)

    elif name == "volume_off":
        poly = [
            (s * 0.14, s * 0.38),
            (s * 0.32, s * 0.38),
            (s * 0.52, s * 0.20),
            (s * 0.52, s * 0.80),
            (s * 0.32, s * 0.62),
            (s * 0.14, s * 0.62),
        ]
        d.polygon(poly, fill=color)
        # Cross
        d.line([s * 0.64, s * 0.38, s * 0.86, s * 0.62], fill=color, width=w)
        d.line([s * 0.86, s * 0.38, s * 0.64, s * 0.62], fill=color, width=w)

    elif name == "play":
        poly = [(s * 0.28, s * 0.18), (s * 0.82, s * 0.50), (s * 0.28, s * 0.82)]
        d.polygon(poly, fill=color)

    elif name == "pause":
        d.rounded_rectangle([s * 0.24, s * 0.20, s * 0.43, s * 0.80], radius=s * 0.06, fill=color)
        d.rounded_rectangle([s * 0.57, s * 0.20, s * 0.76, s * 0.80], radius=s * 0.06, fill=color)

    elif name == "camera":
        d.rounded_rectangle([s * 0.12, s * 0.28, s * 0.88, s * 0.82], radius=s * 0.12, outline=color, width=w)
        d.polygon(
            [(s * 0.32, s * 0.28), (s * 0.39, s * 0.16), (s * 0.61, s * 0.16), (s * 0.68, s * 0.28)],
            fill=color,
        )
        d.ellipse([s * 0.35, s * 0.40, s * 0.65, s * 0.70], outline=color, width=w)

    elif name == "record":
        d.ellipse([s * 0.14, s * 0.14, s * 0.86, s * 0.86], outline=color, width=w)
        d.ellipse([s * 0.30, s * 0.30, s * 0.70, s * 0.70], fill=color)

    elif name == "stop_rec":
        d.ellipse([s * 0.12, s * 0.12, s * 0.88, s * 0.88], outline=color, width=w)
        d.rounded_rectangle([s * 0.34, s * 0.34, s * 0.66, s * 0.66], radius=s * 0.06, fill=color)

    elif name == "folder":
        d.rounded_rectangle([s * 0.12, s * 0.28, s * 0.88, s * 0.82], radius=s * 0.10, outline=color, width=w)
        d.line([s * 0.16, s * 0.28, s * 0.22, s * 0.18, s * 0.44, s * 0.18, s * 0.52, s * 0.28], fill=color, width=w)

    elif name == "pin":
        # Pushpin angled / upright
        d.rounded_rectangle([s * 0.30, s * 0.16, s * 0.70, s * 0.26], radius=s * 0.04, fill=color)
        d.polygon(
            [(s * 0.36, s * 0.26), (s * 0.64, s * 0.26), (s * 0.74, s * 0.58), (s * 0.26, s * 0.58)],
            fill=color,
        )
        d.line([s * 0.50, s * 0.58, s * 0.50, s * 0.88], fill=color, width=w)

    elif name == "pip":
        d.rounded_rectangle([s * 0.12, s * 0.18, s * 0.88, s * 0.82], radius=s * 0.10, outline=color, width=w)
        d.rounded_rectangle([s * 0.50, s * 0.48, s * 0.80, s * 0.74], radius=s * 0.06, fill=color)

    elif name == "fullscreen":
        d.line([s * 0.16, s * 0.36, s * 0.16, s * 0.16, s * 0.36, s * 0.16], fill=color, width=w)
        d.line([s * 0.64, s * 0.16, s * 0.84, s * 0.16, s * 0.84, s * 0.36], fill=color, width=w)
        d.line([s * 0.84, s * 0.64, s * 0.84, s * 0.84, s * 0.64, s * 0.84], fill=color, width=w)
        d.line([s * 0.36, s * 0.84, s * 0.16, s * 0.84, s * 0.16, s * 0.64], fill=color, width=w)

    elif name == "sidebar":
        d.rounded_rectangle([s * 0.12, s * 0.18, s * 0.88, s * 0.82], radius=s * 0.10, outline=color, width=w)
        d.line([s * 0.62, s * 0.18, s * 0.62, s * 0.82], fill=color, width=w)
        d.line([s * 0.70, s * 0.34, s * 0.80, s * 0.34], fill=color, width=w)
        d.line([s * 0.70, s * 0.50, s * 0.80, s * 0.50], fill=color, width=w)

    elif name == "refresh":
        d.arc([s * 0.18, s * 0.18, s * 0.82, s * 0.82], 35, 325, fill=color, width=w)
        d.polygon(
            [(s * 0.74, s * 0.14), (s * 0.88, s * 0.34), (s * 0.66, s * 0.36)],
            fill=color,
        )

    elif name == "courier":
        # Shield / package auto-open icon
        d.polygon(
            [
                (s * 0.50, s * 0.12),
                (s * 0.84, s * 0.28),
                (s * 0.84, s * 0.72),
                (s * 0.50, s * 0.88),
                (s * 0.16, s * 0.72),
                (s * 0.16, s * 0.28),
            ],
            outline=color,
            width=w,
        )
        d.line([s * 0.18, s * 0.30, s * 0.50, s * 0.48, s * 0.82, s * 0.30], fill=color, width=w)
        d.line([s * 0.50, s * 0.48, s * 0.50, s * 0.86], fill=color, width=w)

    elif name == "bell":
        d.arc([s * 0.24, s * 0.18, s * 0.76, s * 0.68], 180, 360, fill=color, width=w)
        d.line([s * 0.24, s * 0.42, s * 0.20, s * 0.70, s * 0.80, s * 0.70, s * 0.76, s * 0.42], fill=color, width=w)
        d.arc([s * 0.40, s * 0.68, s * 0.60, s * 0.86], 0, 180, fill=color, width=w)

    elif name == "help":
        d.ellipse([p, p, s - p, s - p], outline=color, width=w)
        d.arc([s * 0.36, s * 0.28, s * 0.64, s * 0.52], 180, 45, fill=color, width=w)
        d.line([s * 0.50, s * 0.52, s * 0.50, s * 0.62], fill=color, width=w)
        r = s * 0.055
        d.ellipse([s * 0.50 - r, s * 0.73 - r, s * 0.50 + r, s * 0.73 + r], fill=color)

    elif name == "dot":
        d.ellipse([s * 0.22, s * 0.22, s * 0.78, s * 0.78], fill=color)

    elif name == "expand":
        d.line([s * 0.22, s * 0.50, s * 0.78, s * 0.50], fill=color, width=w)
        d.line([s * 0.50, s * 0.22, s * 0.50, s * 0.78], fill=color, width=w)

    elif name == "settings":
        # Crisp gear wheel
        import math
        cx, cy = s * 0.50, s * 0.50
        r_out = s * 0.36
        r_in = s * 0.28
        for i in range(8):
            ang = i * math.pi / 4
            x1 = cx + math.cos(ang) * r_in
            y1 = cy + math.sin(ang) * r_in
            x2 = cx + math.cos(ang) * r_out
            y2 = cy + math.sin(ang) * r_out
            d.line([x1, y1, x2, y2], fill=color, width=max(w + 2, int(s * 0.13)))
        d.ellipse([cx - r_in, cy - r_in, cx + r_in, cy + r_in], outline=color, width=w)
        r_core = s * 0.13
        d.ellipse([cx - r_core, cy - r_core, cx + r_core, cy + r_core], outline=color, width=w)

    elif name == "download":
        d.line([s * 0.50, s * 0.16, s * 0.50, s * 0.64], fill=color, width=w)
        d.line([s * 0.30, s * 0.46, s * 0.50, s * 0.66, s * 0.70, s * 0.46], fill=color, width=w)
        d.line([s * 0.18, s * 0.72, s * 0.18, s * 0.84, s * 0.82, s * 0.84, s * 0.82, s * 0.72], fill=color, width=w)

    elif name == "zoom":
        d.ellipse([s * 0.16, s * 0.16, s * 0.68, s * 0.68], outline=color, width=w)
        d.line([s * 0.60, s * 0.60, s * 0.86, s * 0.86], fill=color, width=w + 1)
        d.line([s * 0.32, s * 0.42, s * 0.52, s * 0.42], fill=color, width=max(2, w - 1))
        d.line([s * 0.42, s * 0.32, s * 0.42, s * 0.52], fill=color, width=max(2, w - 1))

    elif name == "trash":
        d.line([s * 0.18, s * 0.28, s * 0.82, s * 0.28], fill=color, width=w)
        d.line([s * 0.36, s * 0.28, s * 0.38, s * 0.16, s * 0.62, s * 0.16, s * 0.64, s * 0.28], fill=color, width=w)
        d.rounded_rectangle([s * 0.26, s * 0.28, s * 0.74, s * 0.84], radius=s * 0.08, outline=color, width=w)
        d.line([s * 0.42, s * 0.42, s * 0.42, s * 0.72], fill=color, width=max(2, w - 1))
        d.line([s * 0.58, s * 0.42, s * 0.58, s * 0.72], fill=color, width=max(2, w - 1))

    elif name == "film":
        d.rounded_rectangle([s * 0.14, s * 0.20, s * 0.86, s * 0.80], radius=s * 0.10, outline=color, width=w)
        d.polygon([(s * 0.42, s * 0.36), (s * 0.66, s * 0.50), (s * 0.42, s * 0.64)], fill=color)

    elif name == "tray":
        d.rounded_rectangle([s * 0.14, s * 0.18, s * 0.86, s * 0.82], radius=s * 0.10, outline=color, width=w)
        d.line([s * 0.50, s * 0.30, s * 0.50, s * 0.66], fill=color, width=w)
        d.line([s * 0.34, s * 0.52, s * 0.50, s * 0.68, s * 0.66, s * 0.52], fill=color, width=w)

    elif name == "grid":
        g = s * 0.08
        d.rounded_rectangle([s * 0.14, s * 0.14, s * 0.50 - g / 2, s * 0.50 - g / 2], radius=s * 0.07, outline=color, width=w)
        d.rounded_rectangle([s * 0.50 + g / 2, s * 0.14, s * 0.86, s * 0.50 - g / 2], radius=s * 0.07, outline=color, width=w)
        d.rounded_rectangle([s * 0.14, s * 0.50 + g / 2, s * 0.50 - g / 2, s * 0.86], radius=s * 0.07, outline=color, width=w)
        d.rounded_rectangle([s * 0.50 + g / 2, s * 0.50 + g / 2, s * 0.86, s * 0.86], radius=s * 0.07, outline=color, width=w)

    return _finalize(img, size)


class IconPack:
    """Cached vector icon store."""

    def __init__(self):
        self._cache: Dict[Tuple[str, int, str], ctk.CTkImage] = {}

    def get(self, name: str, size: int = 18, color: str = "#f1f5f9") -> ctk.CTkImage:
        key = (name, size, color)
        if key not in self._cache:
            self._cache[key] = make_icon(name, size, color)
        return self._cache[key]


def make_rounded_thumbnail(jpeg_bytes: bytes, size: Tuple[int, int] = (96, 58), radius: int = 8) -> ctk.CTkImage:
    """Convert raw JPEG bytes into a crisp, aspect-fitted rounded-corner CTkImage."""
    img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGBA")
    img = ImageOps.fit(img, size, method=Image.Resampling.LANCZOS)

    mask = Image.new("L", (size[0] * 2, size[1] * 2), 0)
    mdraw = ImageDraw.Draw(mask)
    mdraw.rounded_rectangle([0, 0, size[0] * 2 - 1, size[1] * 2 - 1], radius=radius * 2, fill=255)
    mask = mask.resize(size, Image.Resampling.LANCZOS)
    img.putalpha(mask)

    return ctk.CTkImage(light_image=img, dark_image=img, size=size)


def make_placeholder_thumbnail(size: Tuple[int, int] = (96, 58), radius: int = 8) -> ctk.CTkImage:
    """Dark sleek skeleton placeholder while thumbnail loads."""
    img = Image.new("RGBA", size, (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([0, 0, size[0] - 1, size[1] - 1], radius=radius, fill=(24, 30, 44, 255), outline=(38, 46, 66, 255))
    # Subtle camera glyph in center
    cx, cy = size[0] // 2, size[1] // 2
    d.rounded_rectangle([cx - 10, cy - 7, cx + 10, cy + 7], radius=3, outline=(76, 89, 117, 255), width=2)
    d.ellipse([cx - 4, cy - 4, cx + 4, cy + 4], outline=(76, 89, 117, 255), width=2)
    return ctk.CTkImage(light_image=img, dark_image=img, size=size)
