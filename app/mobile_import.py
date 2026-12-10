"""Descargas hechas con la app «SATEC Campo» (celular conectado al reloj).

El celular lee el reloj ZKTeco por cable de red y genera un paquete
(.satec = JSON comprimido con gzip). El paquete llega a esta PC de dos formas:

1. Se sube el archivo en «Más opciones → Descarga desde celular».
2. El celular lo envía por Wi-Fi a /api/mobile/push con el código de vinculación.

En ambos casos queda en una bandeja de entrada y solo se guarda en la base
cuando alguien con sesión en SATEC lo revisa y confirma la sede.
"""

from __future__ import annotations

import gzip
import hmac
import json
import re
import secrets
import time
import uuid
from datetime import datetime
from pathlib import Path

from . import attendance_logic as al
from . import database as db
from . import offline_download as offdl
from .paths import ROOT, get_data_dir, get_offline_downloads_dir

KIND = "satec-mobile-download"
MAX_BYTES = 60 * 1024 * 1024
MAX_RAW_BYTES = 400 * 1024 * 1024
_TS_RE = re.compile(r"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$")
_push_attempts: dict[str, list[float]] = {}


# ── Bandeja de entrada ──────────────────────────────────────────────────────
def inbox_dir() -> Path:
    folder = get_data_dir() / "_mobile_inbox"
    folder.mkdir(parents=True, exist_ok=True)
    return folder


def apk_path() -> Path:
    return ROOT / "assets" / "movil" / "SATEC-Campo.apk"


def parse_package(content: bytes) -> dict:
    if not content:
        raise ValueError("El archivo está vacío")
    if len(content) > MAX_BYTES:
        raise ValueError("Archivo demasiado grande (máx. 60 MB)")
    raw = content
    if content[:2] == b"\x1f\x8b":
        try:
            with gzip.GzipFile(fileobj=__import__("io").BytesIO(content)) as gz:
                raw = gz.read(MAX_RAW_BYTES + 1)
        except OSError as exc:
            raise ValueError("Archivo dañado: no se pudo descomprimir") from exc
        if len(raw) > MAX_RAW_BYTES:
            raise ValueError("Archivo demasiado grande")
    try:
        pkg = json.loads(raw.decode("utf-8-sig"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError("No es un archivo de SATEC Campo") from exc
    if not isinstance(pkg, dict) or pkg.get("kind") != KIND:
        raise ValueError("No es un archivo de SATEC Campo")
    device = pkg.get("device") or {}
    if not isinstance(device, dict):
        raise ValueError("Archivo incompleto: faltan los datos del reloj")
    records = pkg.get("records")
    users = pkg.get("users") or []
    if not isinstance(records, list) or not isinstance(users, list):
        raise ValueError("Archivo incompleto: faltan las marcaciones")
    clean = []
    for r in records:
        if not isinstance(r, dict):
            continue
        uid = str(r.get("user_id") or "").strip()[:32]
        ts = str(r.get("timestamp") or "").strip()
        if not uid or not _TS_RE.match(ts):
            continue
        clean.append({
            "user_id": uid,
            "timestamp": ts,
            "status": _int(r.get("status")),
            "punch": _int(r.get("punch")),
        })
    pkg["records"] = clean
    pkg["users"] = [
        {
            "user_id": str(u.get("user_id") or "").strip()[:32],
            "name": str(u.get("name") or "").strip()[:64],
            "privilege": _int(u.get("privilege")),
        }
        for u in users
        if isinstance(u, dict) and str(u.get("user_id") or "").strip()
    ]
    return pkg


def _int(value) -> int:
    try:
        return int(value or 0)
    except (TypeError, ValueError):
        return 0


def _summary(pkg: dict) -> dict:
    device = pkg.get("device") or {}
    records = pkg["records"]
    stamps = sorted(r["timestamp"] for r in records)
    serial = str(device.get("serial") or "").strip()
    known = db.get_device_by_serial(serial) if serial else None
    sede_names = {s["id"]: s["name"] for s in db.get_sedes()}
    return {
        "serial": serial or None,
        "device_ip": device.get("ip"),
        "device_name": device.get("name"),
        "platform": device.get("platform"),
        "firmware": device.get("firmware"),
        "label": pkg.get("label") or "",
        "notes": pkg.get("notes") or "",
        "downloaded_at": pkg.get("downloaded_at"),
        "phone": pkg.get("phone"),
        "app_version": pkg.get("app_version"),
        "users": len(pkg["users"]),
        "records": len(records),
        "first": stamps[0] if stamps else None,
        "last": stamps[-1] if stamps else None,
        "known_device": {
            "id": known["id"],
            "name": known.get("name"),
            "sede_id": known.get("sede_id"),
            "sede_name": sede_names.get(known.get("sede_id")),
        } if known else None,
    }


def store_in_inbox(content: bytes, origin: str) -> dict:
    pkg = parse_package(content)
    item_id = uuid.uuid4().hex[:12]
    folder = inbox_dir()
    (folder / f"{item_id}.satec").write_bytes(content)
    meta = {"id": item_id, "origin": origin, "received_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"), **_summary(pkg)}
    (folder / f"{item_id}.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    return meta


def list_inbox() -> list[dict]:
    items = []
    for meta_path in sorted(inbox_dir().glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True):
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except Exception:
            continue
        if not (inbox_dir() / f"{meta.get('id')}.satec").exists():
            continue
        # El reloj pudo registrarse después de recibir el archivo
        serial = meta.get("serial")
        if serial and not meta.get("known_device"):
            known = db.get_device_by_serial(serial)
            if known:
                sedes = {s["id"]: s["name"] for s in db.get_sedes()}
                meta["known_device"] = {"id": known["id"], "name": known.get("name"), "sede_id": known.get("sede_id"), "sede_name": sedes.get(known.get("sede_id"))}
        items.append(meta)
    return items


def _inbox_paths(item_id: str) -> tuple[Path, Path]:
    if not re.fullmatch(r"[0-9a-f]{12}", item_id or ""):
        raise ValueError("Elemento inválido")
    folder = inbox_dir()
    return folder / f"{item_id}.satec", folder / f"{item_id}.json"


def discard(item_id: str) -> None:
    for path in _inbox_paths(item_id):
        path.unlink(missing_ok=True)


def import_item(item_id: str, sede_id: int | None, device_name: str | None = None) -> dict:
    pkg_path, meta_path = _inbox_paths(item_id)
    if not pkg_path.exists():
        raise FileNotFoundError("Ya no está en la bandeja (¿ya se importó?)")
    pkg = parse_package(pkg_path.read_bytes())
    result = import_package(pkg, sede_id, device_name)

    archive = get_offline_downloads_dir() / "movil"
    archive.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    pkg_path.replace(archive / f"{result['device_serial'] or 'reloj'}_{stamp}.satec")
    meta_path.unlink(missing_ok=True)
    return result


def import_package(pkg: dict, sede_id: int | None, device_name: str | None = None) -> dict:
    device = pkg.get("device") or {}
    serial = str(device.get("serial") or "").strip() or None
    ip = str(device.get("ip") or "").strip() or "movil"
    port = _int(device.get("port")) or 4370
    sedes = {s["id"]: s["name"] for s in db.get_sedes()}

    existing = db.get_device_by_serial(serial) if serial else None
    if existing:
        device_id = existing["id"]
        if sede_id and sede_id in sedes and sede_id != existing.get("sede_id"):
            db.update_device(device_id, sede_id=sede_id)
        sede_id = sede_id if sede_id in sedes else existing.get("sede_id")
        label = (device_name or "").strip() or existing.get("name") or f"Reloj {serial}"
        if device_name and device_name.strip() != existing.get("name"):
            db.update_device(device_id, name=label)
    else:
        if sede_id not in sedes:
            raise ValueError("Elige la sede a la que pertenece este reloj")
        if not serial:
            serial = f"MOVIL-{ip}"
        label = (device_name or pkg.get("label") or device.get("name") or "").strip() or f"Reloj {ip}"
        device_id = offdl._ensure_device(sede_id, ip, port, 0, serial, label)
    sede_name = sedes.get(sede_id, "Sin sede")

    users = [
        {"user_id": u["user_id"], "name": u["name"] or f"Usuario {u['user_id']}", "privilege": "Admin" if u["privilege"] == 14 else "Usuario"}
        for u in pkg["users"]
    ]
    name_map = {u["user_id"]: u["name"] for u in users}
    records = []
    for r in pkg["records"]:
        records.append(al.enrich_record({
            "user_id": r["user_id"],
            "user_name": name_map.get(r["user_id"]),
            "timestamp": r["timestamp"],
            "status": r["status"],
            "verify_mode": al.resolve_verify_mode(r["status"], r["punch"]),
            "device_serial": serial,
            "source": "direct",
        }))
    records = al.infer_punch_types(records)

    db.upsert_users(users, serial)
    inserted = db.insert_attendance(records)
    db.backfill_attendance_names(name_map, serial)
    db.record_device_sync(device_id, ok=True, users=len(users), records_fetched=len(records), records_new=inserted)

    notes = " · ".join(x for x in [
        "Celular" + (f" ({pkg.get('phone')})" if pkg.get("phone") else ""),
        f"descargado {str(pkg.get('downloaded_at') or '')[:16].replace('T', ' ')}",
        pkg.get("notes") or "",
    ] if x)
    snapshot = offdl._build_snapshot(
        sede_name=sede_name, device_name=label, ip=ip, port=port, serial=serial,
        users=users, records=records, users_count=len(users), records_fetched=len(records),
        records_new=inserted, notes=notes,
    )
    download_id = db.save_offline_download(
        sede_id=sede_id, sede_name=sede_name, device_name=label, device_ip=ip, device_port=port,
        device_serial=serial, users_count=len(users), records_fetched=len(records), records_new=inserted,
        snapshot_file=snapshot, notes=notes,
    )
    return {
        "ok": True,
        "download_id": download_id,
        "device_id": device_id,
        "device_name": label,
        "device_serial": serial,
        "sede_id": sede_id,
        "sede_name": sede_name,
        "users": len(users),
        "records_fetched": len(records),
        "records_new": inserted,
        "message": f"{inserted} marcaciones nuevas de {len(records)} leídas · {len(users)} empleados",
    }


# ── Vinculación con el celular (envío por Wi-Fi) ────────────────────────────
def _pair_path() -> Path:
    return get_data_dir() / "mobile_pair.json"


def pairing(regenerate: bool = False) -> dict:
    data = {}
    try:
        data = json.loads(_pair_path().read_text(encoding="utf-8"))
    except Exception:
        data = {}
    if regenerate or not re.fullmatch(r"\d{6}", str(data.get("code") or "")):
        data = {"code": f"{secrets.randbelow(1_000_000):06d}", "created_at": datetime.now().strftime("%Y-%m-%d %H:%M")}
        _pair_path().write_text(json.dumps(data), encoding="utf-8")
    return data


def check_push(code: str, client: str) -> bool:
    """Valida el código con límite de intentos (5 fallos por minuto por IP)."""
    now = time.time()
    tries = [t for t in _push_attempts.get(client, []) if now - t < 60]
    _push_attempts[client] = tries
    if len(tries) >= 5:
        return False
    ok = hmac.compare_digest(str(code or "").strip(), pairing()["code"])
    if not ok:
        tries.append(now)
    return ok
