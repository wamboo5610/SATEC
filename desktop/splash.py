"""Pantalla de arranque minimalista (estilo Windows 11) mientras sube el motor local."""

from __future__ import annotations

import time

from app.paths import assets_dir, icon_path
from app.version import APP_NAME, APP_VERSION, AUTHOR

WIDTH, HEIGHT = 440, 280

LIGHT = {"bg": "#f3f3f3", "text": "#1b1b1b", "muted": "#616161", "faint": "#8a8a8a", "track": "#e0e0e0", "accent": "#0f7b4a", "line": "#e5e5e5"}
DARK = {"bg": "#202020", "text": "#f3f3f3", "muted": "#a9adb3", "faint": "#7a7d82", "track": "#3a3a3a", "accent": "#3ccf8e", "line": "#2d2d2d"}


def _windows_uses_dark() -> bool:
    try:
        import winreg

        key = winreg.OpenKey(
            winreg.HKEY_CURRENT_USER,
            r"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
        )
        value, _ = winreg.QueryValueEx(key, "AppsUseLightTheme")
        winreg.CloseKey(key)
        return int(value) == 0
    except Exception:
        return False


def _round_corners(root) -> None:
    """Esquinas redondeadas y sombra nativas de Windows 11 (si están disponibles)."""
    try:
        import ctypes
        from ctypes import wintypes

        hwnd = ctypes.windll.user32.GetParent(root.winfo_id()) or root.winfo_id()
        pref = ctypes.c_int(2)  # DWMWCP_ROUND
        ctypes.windll.dwmapi.DwmSetWindowAttribute(
            wintypes.HWND(hwnd), 33, ctypes.byref(pref), ctypes.sizeof(pref)
        )
    except Exception:
        pass


class Splash:
    def __init__(self) -> None:
        self.root = None
        self.status = None
        self._t0 = time.perf_counter()
        try:
            import tkinter as tk
            from tkinter import font as tkfont
        except Exception:
            return

        colors = DARK if _windows_uses_dark() else LIGHT
        self.colors = colors
        root = tk.Tk()
        self.root = root
        root.overrideredirect(True)
        root.attributes("-topmost", True)
        try:
            root.attributes("-alpha", 0.0)
        except Exception:
            pass
        x = (root.winfo_screenwidth() - WIDTH) // 2
        y = (root.winfo_screenheight() - HEIGHT) // 2
        root.geometry(f"{WIDTH}x{HEIGHT}+{x}+{y}")
        root.configure(bg=colors["bg"])

        families = set(tkfont.families())

        def pick(*names):
            return next((n for n in names if n in families), "Segoe UI")

        display = pick("Segoe UI Variable Display", "Segoe UI Semibold", "Segoe UI")
        text = pick("Segoe UI Variable Text", "Segoe UI")

        canvas = tk.Canvas(root, width=WIDTH, height=HEIGHT, highlightthickness=0, bd=0, bg=colors["bg"])
        canvas.pack(fill="both", expand=True)
        self.canvas = canvas
        cx = WIDTH // 2

        self._draw_icon(canvas, cx, 92, colors["bg"])
        canvas.create_text(cx, 162, text=APP_NAME, fill=colors["text"], font=(display, 20, "bold"))
        canvas.create_text(cx, 188, text="Control de asistencia", fill=colors["muted"], font=(text, 10))

        # Barra de progreso indeterminada (como en Windows 11)
        self.bar_w = 180
        self.bar_x = cx - self.bar_w // 2
        self.bar_y = 222
        canvas.create_line(self.bar_x, self.bar_y, self.bar_x + self.bar_w, self.bar_y, fill=colors["track"], width=3, capstyle="round")
        self.seg = canvas.create_line(self.bar_x, self.bar_y, self.bar_x, self.bar_y, fill=colors["accent"], width=3, capstyle="round")

        self.status = canvas.create_text(cx, 244, text="Iniciando…", fill=colors["muted"], font=(text, 9))
        canvas.create_text(cx, HEIGHT - 14, text=f"v{APP_VERSION}  ·  {AUTHOR}", fill=colors["faint"], font=(text, 8))

        root.update_idletasks()
        _round_corners(root)
        root.update()
        self._fade_in()

    def _draw_icon(self, canvas, cx: int, cy: int, bg: str) -> None:
        png = assets_dir() / "icon.png"
        path = png if png.exists() else icon_path()
        if not path.exists():
            return
        try:
            from PIL import Image, ImageTk

            image = Image.open(path).convert("RGBA").resize((76, 76), Image.LANCZOS)
            base = Image.new("RGBA", image.size, bg)
            base.alpha_composite(image)
            self._icon_photo = ImageTk.PhotoImage(base)
            canvas.create_image(cx, cy, image=self._icon_photo)
        except Exception:
            pass

    def _fade_in(self) -> None:
        if self.root is None:
            return
        try:
            for i in range(1, 9):
                self.root.attributes("-alpha", i / 8)
                self._animate()
                self.root.update()
                time.sleep(0.016)
        except Exception:
            pass

    def _animate(self) -> None:
        if self.root is None:
            return
        # Un segmento que recorre la pista y se estira/encoge, ciclo de 1.6 s
        t = ((time.perf_counter() - self._t0) % 1.6) / 1.6
        head = min(1.0, t * 1.35)
        tail = max(0.0, (t - 0.25) * 1.35)
        x1 = self.bar_x + self.bar_w * tail
        x2 = self.bar_x + self.bar_w * head
        if x2 - x1 < 2:
            x2 = x1 + 2
        self.canvas.coords(self.seg, x1, self.bar_y, min(x2, self.bar_x + self.bar_w), self.bar_y)

    def pump(self) -> None:
        """Mantiene viva la animación mientras el hilo principal espera."""
        if self.root is None:
            return
        try:
            self._animate()
            self.root.update()
        except Exception:
            self.root = None

    def set_status(self, text: str) -> None:
        if self.root is None or self.status is None:
            return
        try:
            self.canvas.itemconfigure(self.status, text=text)
            self.pump()
        except Exception:
            pass

    def hold(self, seconds: float) -> None:
        end = time.perf_counter() + seconds
        while time.perf_counter() < end and self.root is not None:
            self.pump()
            time.sleep(0.016)

    def close(self) -> None:
        if self.root is None:
            return
        try:
            for i in range(6, -1, -1):
                self.root.attributes("-alpha", i / 6)
                self.root.update()
                time.sleep(0.012)
        except Exception:
            pass
        try:
            self.root.destroy()
        except Exception:
            pass
        self.root = None
