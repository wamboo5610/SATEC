"""Respaldo automático diario de la base de datos.

Un hilo en segundo plano revisa cada pocos minutos si ya existe el respaldo
del día; si no, guarda una copia consistente (API de respaldo de SQLite, segura
aunque la base esté en uso) en un ZIP y conserva solo los últimos N.
"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import threading
import time
import zipfile
from datetime import datetime
from pathlib import Path

from .auth import AUTH_PATH
from .database import DB_PATH
from .paths import IS_VERCEL, ROOT, get_data_dir
from .version import APP_NAME, APP_VERSION, AUTHOR

PREFIX = "satec_auto_"
DEFAULT_KEEP = 30
CHECK_EVERY = 10 * 60  # segundos
_lock = threading.Lock()
_started = False


def _settings_path() -> Path:
    return get_data_dir() / "auto_backup.json"


def default_folder() -> Path:
    return ROOT / "RESPALDOS"


def load_settings() -> dict:
    data = {"enabled": True, "keep": DEFAULT_KEEP, "folder": "", "hour": 0}
    try:
        stored = json.loads(_settings_path().read_text(encoding="utf-8"))
        if isinstance(stored, dict):
            data.update(stored)
    except Exception:
        pass
    try:
        data["keep"] = max(3, min(365, int(data.get("keep") or DEFAULT_KEEP)))
    except (TypeError, ValueError):
        data["keep"] = DEFAULT_KEEP
    try:
        data["hour"] = max(0, min(23, int(data.get("hour") or 0)))
    except (TypeError, ValueError):
        data["hour"] = 0
    data["enabled"] = bool(data.get("enabled", True))
    return data


def save_settings(data: dict) -> dict:
    current = load_settings()
    current.update({k: v for k, v in data.items() if v is not None})
    path = _settings_path()
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(current, indent=2, ensure_ascii=False), encoding="utf-8")
    tmp.replace(path)
    return load_settings()


def backup_folder(settings: dict | None = None) -> Path:
    settings = settings or load_settings()
    folder = (settings.get("folder") or "").strip()
    path = Path(folder).expanduser() if folder else default_folder()
    return path


def list_backups(settings: dict | None = None) -> list[dict]:
    folder = backup_folder(settings)
    if not folder.exists():
        return []
    items = []
    for f in sorted(folder.glob(f"{PREFIX}*.zip"), key=lambda p: p.stat().st_mtime, reverse=True):
        st = f.stat()
        items.append({
            "name": f.name,
            "path": str(f),
            "size_bytes": st.st_size,
            "created_at": datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m-%d %H:%M"),
        })
    return items


def _today_done(settings: dict) -> bool:
    stamp = datetime.now().strftime("%Y%m%d")
    folder = backup_folder(settings)
    return folder.exists() and any(folder.glob(f"{PREFIX}{stamp}*.zip"))


def _prune(settings: dict) -> int:
    keep = settings["keep"]
    removed = 0
    for item in list_backups(settings)[keep:]:
        try:
            Path(item["path"]).unlink()
            removed += 1
        except OSError:
            pass
    return removed


def run_backup(reason: str = "manual", prune: bool = True) -> dict:
    """Crea el respaldo ahora. Devuelve la ruta y el tamaño."""
    if not DB_PATH.exists():
        raise FileNotFoundError("No hay base de datos para respaldar")
    with _lock:
        settings = load_settings()
        folder = backup_folder(settings)
        folder.mkdir(parents=True, exist_ok=True)
        now = datetime.now()
        dest = folder / f"{PREFIX}{now.strftime('%Y%m%d_%H%M%S')}.zip"
        part = dest.with_suffix(".part")
        with tempfile.TemporaryDirectory(prefix="satec_bak_") as tmp:
            snap = Path(tmp) / "attendance.db"
            src = sqlite3.connect(str(DB_PATH), timeout=60)
            dst = sqlite3.connect(str(snap))
            try:
                src.backup(dst)
            finally:
                dst.close()
                src.close()
            with zipfile.ZipFile(part, "w", zipfile.ZIP_DEFLATED) as zf:
                zf.write(snap, "attendance.db")
                if AUTH_PATH.exists():
                    zf.write(AUTH_PATH, "auth.json")
                zf.writestr("backup_meta.json", json.dumps({
                    "exported_at": now.isoformat(),
                    "version": APP_VERSION,
                    "app": APP_NAME,
                    "author": AUTHOR,
                    "kind": "satec-database",
                    "auto": reason,
                }, indent=2, ensure_ascii=False))
        part.replace(dest)
        removed = _prune(settings) if prune else 0
        result = {
            "ok": True,
            "path": str(dest),
            "name": dest.name,
            "size_bytes": dest.stat().st_size,
            "removed": removed,
            "at": now.strftime("%Y-%m-%d %H:%M"),
        }
        save_settings({"last_at": result["at"], "last_file": str(dest), "last_error": ""})
        return result


def status() -> dict:
    settings = load_settings()
    backups = list_backups(settings)
    return {
        **settings,
        "folder_effective": str(backup_folder(settings)),
        "folder_default": str(default_folder()),
        "count": len(backups),
        "total_bytes": sum(b["size_bytes"] for b in backups),
        "backups": backups[:60],
        "today_done": _today_done(settings),
    }


def _loop() -> None:
    time.sleep(45)  # dejar que la app termine de arrancar
    while True:
        try:
            settings = load_settings()
            if settings["enabled"] and datetime.now().hour >= settings["hour"] and not _today_done(settings):
                run_backup("diario")
        except Exception as exc:  # noqa: BLE001 - se reporta en la configuración
            try:
                save_settings({"last_error": f"{datetime.now():%Y-%m-%d %H:%M} — {exc}"})
            except Exception:
                pass
        time.sleep(CHECK_EVERY)


def start_scheduler() -> None:
    global _started
    if _started or IS_VERCEL:
        return
    _started = True
    threading.Thread(target=_loop, name="satec-autobackup", daemon=True).start()
