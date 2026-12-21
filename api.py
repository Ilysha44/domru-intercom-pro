import copy
import json
import os
import shutil
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import requests

_CONFIG_LOCK = threading.RLock()
_FFMPEG_BIN: Optional[str] = None
_FFMPEG_CHECKED = False


def _has_ffmpeg() -> bool:
    global _FFMPEG_BIN, _FFMPEG_CHECKED
    if not _FFMPEG_CHECKED:
        _FFMPEG_BIN = shutil.which("ffmpeg")
        _FFMPEG_CHECKED = True
    return bool(_FFMPEG_BIN)


def get_app_dir() -> str:
    if getattr(sys, "frozen", False):
        return os.path.dirname(os.path.abspath(sys.executable))
    return os.path.dirname(os.path.abspath(__file__))


DEFAULT_CONFIG_PATH = os.path.join(get_app_dir(), "config.json")
EXAMPLE_CONFIG_PATH = os.path.join(get_app_dir(), "config.example.json")

DEFAULT_ACCOUNT: Dict[str, Any] = {
    "id": "acc_1",
    "label": "Основной домофон",
    "token": "",
    "refresh_token": "",
    "place_id": "",
    "door_id": "",
    "camera_id": "",
    "operator": "2",
    "base_url": "https://myhome.proptech.ru",
    "user_agent": "Samsung SMA528B | Android 15 | erth | 7.7.0 (7070001) | | 2 | 00000000-0000-0000-0000-000000000000 | 0",
    "timezone_offset": 10800,
}

DEFAULT_CONFIG: Dict[str, Any] = {
    "active_account_id": "acc_1",
    "view_mode": "single",  # single | grid
    "accounts": [],
    "default_volume": 85,
    "light_stream": False,
    "confirm_open": False,
    "minimize_to_tray": True,
    "start_in_tray": False,
    "ui_scale": 1.0,
    "theme": "obsidian",
    "poll_interval_sec": 5,
    "sound_on_call": True,
    "toast_on_call": True,
    "courier_mode_minutes": 15,
    "dnd_enabled": False,
    "dnd_start_hour": 23,
    "dnd_end_hour": 8,
    "check_updates_on_start": True,
    "installed_commit": "",
    "feedback_survey_seen_version": "",
}


def make_account(label: str = "Новый домофон", acc_id: Optional[str] = None, **overrides: Any) -> Dict[str, Any]:
    acc = copy.deepcopy(DEFAULT_ACCOUNT)
    acc["id"] = acc_id or f"acc_{uuid.uuid4().hex[:6]}"
    acc["label"] = label
    for k, v in overrides.items():
        if k in acc and v is not None:
            acc[k] = v
    return acc


def _migrate_config_if_needed(raw: Dict[str, Any]) -> Dict[str, Any]:
    """Seamlessly migrate legacy single-account config.json to multi-account format."""
    cfg = copy.deepcopy(DEFAULT_CONFIG)
    for k in DEFAULT_CONFIG:
        if k in raw and k != "accounts":
            cfg[k] = raw[k]

    raw_accounts = raw.get("accounts")
    if isinstance(raw_accounts, list) and len(raw_accounts) > 0:
        accounts = []
        for idx, item in enumerate(raw_accounts):
            if not isinstance(item, dict):
                continue
            acc = copy.deepcopy(DEFAULT_ACCOUNT)
            acc.update(item)
            if not acc.get("id"):
                acc["id"] = f"acc_{idx + 1}"
            if not acc.get("label"):
                acc["label"] = f"Домофон {idx + 1}"
            accounts.append(acc)
        cfg["accounts"] = accounts
    else:
        # Migrate legacy top-level fields into accounts[0]
        acc = copy.deepcopy(DEFAULT_ACCOUNT)
        acc["id"] = "acc_1"
        acc["label"] = str(raw.get("label") or "Основной домофон")
        for field in (
            "token", "refresh_token", "place_id", "door_id",
            "camera_id", "operator", "base_url", "user_agent", "timezone_offset",
        ):
            if field in raw and raw[field] is not None:
                acc[field] = raw[field]
        cfg["accounts"] = [acc]
        cfg["active_account_id"] = "acc_1"

    # Ensure active_account_id points to an existing account
    ids = [a["id"] for a in cfg["accounts"]]
    if cfg.get("active_account_id") not in ids and ids:
        cfg["active_account_id"] = ids[0]
    if cfg.get("view_mode") not in ("single", "grid"):
        cfg["view_mode"] = "single"
    return cfg


def load_config(path: str = DEFAULT_CONFIG_PATH) -> Dict[str, Any]:
    with _CONFIG_LOCK:
        raw: Dict[str, Any] = {}
        existed = os.path.exists(path)
        corrupt = False
        if existed:
            try:
                with open(path, "r", encoding="utf-8") as f:
                    parsed = json.load(f)
                if isinstance(parsed, dict):
                    raw = parsed
                else:
                    corrupt = True
            except Exception:
                corrupt = True
                raw = {}
        elif os.path.exists(EXAMPLE_CONFIG_PATH):
            try:
                with open(EXAMPLE_CONFIG_PATH, "r", encoding="utf-8") as f:
                    raw = json.load(f)
            except Exception:
                raw = {}

        if corrupt and existed:
            try:
                bak = path + ".corrupt"
                shutil.copy2(path, bak)
            except Exception:
                pass
            return _migrate_config_if_needed({})

        cfg = _migrate_config_if_needed(raw)
        if not existed or "accounts" not in raw:
            save_config(cfg, path)
        return cfg


def is_account_ready(acc: Optional[Dict[str, Any]]) -> bool:
    if not acc:
        return False
    token = str(acc.get("token") or "").strip()
    place_id = str(acc.get("place_id") or "").strip()
    camera_id = str(acc.get("camera_id") or "").strip()
    if not token or token.startswith("YOUR_"):
        return False
    if not place_id or place_id.startswith("YOUR_"):
        return False
    if not camera_id or camera_id.startswith("YOUR_"):
        return False
    return True


def get_active_account(cfg: Dict[str, Any]) -> Dict[str, Any]:
    accounts = cfg.get("accounts") or []
    active_id = cfg.get("active_account_id")
    for acc in accounts:
        if acc.get("id") == active_id:
            return acc
    if accounts:
        return accounts[0]
    return copy.deepcopy(DEFAULT_ACCOUNT)


def get_ready_accounts(cfg: Dict[str, Any]) -> List[Dict[str, Any]]:
    return [a for a in (cfg.get("accounts") or []) if is_account_ready(a)]


def is_config_ready(cfg: Dict[str, Any]) -> bool:
    if "accounts" in cfg:
        return len(get_ready_accounts(cfg)) > 0
    return is_account_ready(cfg)


def save_config(cfg: Dict[str, Any], path: str = DEFAULT_CONFIG_PATH) -> None:
    with _CONFIG_LOCK:
        tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
        try:
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(cfg, f, ensure_ascii=False, indent=2)
                f.flush()
                try:
                    os.fsync(f.fileno())
                except Exception:
                    pass
            os.replace(tmp, path)
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except Exception:
                    pass


@dataclass
class DeviceInfo:
    name: str = "Домофон Дом.ру"
    quota_seconds: int = 259200  # 72 hours default
    timezone_offset: int = 10800
    allow_open: bool = True
    allow_video: bool = True
    video_download_available: bool = True
    record_type: str = "CONTINUOUS"


@dataclass
class CallEvent:
    id: str
    event_type: str  # accessControlCallAccepted | accessControlCallMissed | other
    timestamp: int
    message: str
    is_missed: bool
    is_call: bool


@dataclass
class CameraEvent:
    id: int
    timestamp: int
    duration: int
    message: str
    subject_id: int


class DomruAPI:
    """Clean client for myhome.proptech.ru (Dom.ru Smart Intercom & Forpost CCTV)."""

    def __init__(self, config: Dict[str, Any]):
        self.session = requests.Session()
        self.update_config(config)

    def update_config(self, config: Dict[str, Any]) -> None:
        self.cfg = config
        self.base_url = str(config.get("base_url") or "https://myhome.proptech.ru").rstrip("/")
        self.place_id = str(config.get("place_id") or "")
        self.door_id = str(config.get("door_id") or "")
        self.camera_id = str(config.get("camera_id") or "")
        try:
            self.tz_offset = int(config.get("timezone_offset") or 10800)
        except (TypeError, ValueError):
            self.tz_offset = 10800
        op = str(config.get("operator") or "2")
        ua = str(config.get("user_agent") or DEFAULT_ACCOUNT["user_agent"])
        # Keep Operator & Place inside User-Agent aligned if using default template
        if "00000000-0000-0000-0000-000000000000" in ua:
            ua = f"Samsung SMA528B | Android 15 | erth | 7.7.0 (7070001) | | {op} | 00000000-0000-0000-0000-000000000000 | {self.place_id or '0'}"
        self.session.headers.update(
            {
                "Authorization": f"Bearer {config.get('token', '')}",
                "Operator": op,
                "User-Agent": ua,
            }
        )

    @staticmethod
    def normalize_phone(phone: str) -> str:
        digits = "".join(ch for ch in phone if ch.isdigit())
        if len(digits) == 11 and digits.startswith("8"):
            digits = "7" + digits[1:]
        elif len(digits) == 10:
            digits = "7" + digits
        return digits

    def auth_lookup_phone(self, phone: str) -> Tuple[bool, str, List[Dict[str, Any]]]:
        """Step 1: Look up Dom.ru accounts/addresses attached to a phone number."""
        clean = self.normalize_phone(phone)
        if len(clean) != 11 or not clean.startswith("7"):
            return False, "Введите корректный номер телефона (11 цифр, например 79...)", []
        try:
            r = requests.get(
                f"{self.base_url}/auth/v2/login/{clean}",
                headers={"User-Agent": self.session.headers["User-Agent"]},
                timeout=8.0,
            )
            if r.status_code in (200, 300):
                raw = r.json()
                items = raw if isinstance(raw, list) else (raw.get("data") if isinstance(raw, dict) else [])
                if isinstance(items, dict):
                    items = [items]
                if not items:
                    return False, "Аккаунт по этому номеру не найден", []
                return True, f"Найдено адресов: {len(items)}", items
            if r.status_code == 404:
                return False, "Номер не найден в системе Дом.ру", []
            return False, f"Ошибка поиска (HTTP {r.status_code})", []
        except Exception as e:
            return False, f"Ошибка сети: {e}", []

    def auth_send_sms(self, phone: str, contract: Dict[str, Any]) -> Tuple[bool, str]:
        """Step 2: Request SMS confirmation code for the selected contract/address."""
        clean = self.normalize_phone(phone)
        op = str(contract.get("operatorId") or "2")
        try:
            r = requests.post(
                f"{self.base_url}/auth/v2/confirmation/{clean}",
                json=contract,
                headers={
                    "User-Agent": self.session.headers["User-Agent"],
                    "Operator": op,
                    "Content-Type": "application/json",
                },
                timeout=8.0,
            )
            if 200 <= r.status_code < 300:
                return True, "SMS-код отправлен на ваш телефон"
            return False, f"Не удалось отправить SMS (HTTP {r.status_code}): {r.text[:120]}"
        except Exception as e:
            return False, f"Ошибка сети: {e}"

    def auth_confirm_sms(
        self, phone: str, contract: Dict[str, Any], sms_code: str
    ) -> Tuple[bool, str, Optional[Dict[str, str]]]:
        """Step 3: Exchange SMS code for Bearer accessToken + refreshToken."""
        clean = self.normalize_phone(phone)
        code = sms_code.strip()
        if not code:
            return False, "Введите код из SMS", None
        op = int(contract.get("operatorId") or 2)
        payload = {
            "operatorId": op,
            "login": clean,
            "accountId": contract.get("accountId"),
            "profileId": contract.get("profileId"),
            "confirm1": code,
            "confirm2": code,
            "subscriberId": str(contract.get("subscriberId") or ""),
        }
        try:
            r = requests.post(
                f"{self.base_url}/auth/v2/auth/{clean}/confirmation",
                json=payload,
                headers={
                    "User-Agent": self.session.headers["User-Agent"],
                    "Operator": str(op),
                    "Content-Type": "application/json",
                },
                timeout=8.0,
            )
            if 200 <= r.status_code < 300:
                body = r.json()
                data = body.get("data") if isinstance(body, dict) and "data" in body else body
                token = (data or {}).get("accessToken") or (data or {}).get("token")
                refresh = (data or {}).get("refreshToken") or ""
                if token:
                    return True, "Авторизация успешна! Токен получен.", {
                        "token": str(token),
                        "refresh_token": str(refresh),
                        "operator": str((data or {}).get("operatorId") or op),
                    }
                return False, "Сервер не вернул accessToken", None
            return False, f"Неверный код или ошибка входа (HTTP {r.status_code})", None
        except Exception as e:
            return False, f"Ошибка сети: {e}", None

    def _extract_camera_id(self, control: Dict[str, Any], place_id: str) -> str:
        """Try every known Dom.ru field & fallback endpoint to find the camera ID."""
        for key in ("externalCameraId", "cameraId", "forpostCameraId", "ID"):
            val = control.get(key)
            if val is not None and str(val).strip() and str(val).strip() != "0":
                return str(val).strip()

        for ent in (control.get("entrances") or []):
            if isinstance(ent, dict):
                for key in ("externalCameraId", "cameraId", "forpostCameraId"):
                    val = ent.get(key)
                    if val is not None and str(val).strip() and str(val).strip() != "0":
                        return str(val).strip()

        # Fallback 1: /rest/v1/forpost/cameras
        for ep in (
            "/rest/v1/forpost/cameras",
            f"/rest/v1/places/{place_id}/cameras",
            f"/rest/v2/places/{place_id}/public/cameras",
        ):
            try:
                rc = self._get(ep, timeout=6.0)
                if rc.status_code != 200:
                    continue
                cams = rc.json().get("data") or []
                if isinstance(cams, dict):
                    cams = [cams]
                for cam in cams:
                    if not isinstance(cam, dict):
                        continue
                    for k in ("ID", "id", "externalCameraId", "cameraId"):
                        v = cam.get(k)
                        if v is not None and str(v).strip() and str(v).strip() != "0":
                            return str(v).strip()
            except Exception:
                pass
        return ""

    def auto_discover(self, preferred_place_id: Optional[str] = None) -> Tuple[bool, str, Optional[Dict[str, Any]]]:
        """
        Resiliently discover place_id, door_id, camera_id, operator, and timezone_offset
        across all subscriber places (v3/v2/v1), checking every place & camera fallback.
        """
        token = str(self.cfg.get("token") or "").strip()
        if not token or token.startswith("YOUR_"):
            return False, "Сначала вставьте Bearer Token", None

        try:
            # 1. Collect candidate places from v3 -> v2 -> v1 subscriberplaces endpoints
            candidates: List[Tuple[str, str]] = []  # (place_id, operator_id)
            default_op = str(self.cfg.get("operator") or "2")
            pref_pid = str(preferred_place_id or self.cfg.get("place_id") or "").strip()
            if pref_pid and not pref_pid.startswith("YOUR_"):
                candidates.append((pref_pid, default_op))

            last_err_status = None
            for ep in ("/rest/v3/subscriber-places", "/rest/v2/subscriberplaces", "/rest/v1/subscriberplaces"):
                try:
                    r = self._get(ep, timeout=8.0)
                    if r.status_code in (401, 403):
                        last_err_status = r.status_code
                        continue
                    if r.status_code != 200:
                        last_err_status = r.status_code
                        continue
                    raw_places = r.json().get("data") or []
                    found_from_api = False
                    for item in raw_places:
                        if not isinstance(item, dict):
                            continue
                        p_obj = item.get("place") if isinstance(item.get("place"), dict) else item
                        pid = str(p_obj.get("id") or item.get("placeId") or "").strip()
                        op = str(p_obj.get("operatorId") or item.get("operatorId") or default_op).strip()
                        if pid:
                            found_from_api = True
                            if all(x[0] != pid for x in candidates):
                                candidates.append((pid, op))
                    if found_from_api:
                        break
                except Exception:
                    continue

            if not candidates:
                if last_err_status in (401, 403):
                    return False, f"Токен отклонён сервером (HTTP {last_err_status}). Проверьте Operator или войдите заново.", None
                return False, f"Не удалось найти адреса на аккаунте (HTTP {last_err_status or 'нет ответа'})", None

            # 2. Check every candidate place for accesscontrols (doors) or cameras
            diag_notes: List[str] = []
            for pid, op in candidates:
                self.session.headers["Operator"] = op
                r2 = self._get(f"/rest/v1/places/{pid}/accesscontrols", timeout=8.0)
                if r2.status_code != 200:
                    diag_notes.append(f"place {pid}: HTTP {r2.status_code}")
                    continue

                controls = r2.json().get("data") or []
                if not controls:
                    diag_notes.append(f"place {pid}: 0 домофонов")
                    continue

                # Prefer control with both allowOpen and video/camera
                chosen = controls[0]
                for c in controls:
                    if c.get("allowOpen") and (c.get("externalCameraId") or c.get("allowVideo")):
                        chosen = c
                        break

                door_id = str(chosen.get("id") or "")
                camera_id = self._extract_camera_id(chosen, pid)
                tz_offset = int(chosen.get("timeZone") or 10800)
                name = " ".join(str(chosen.get("name") or "Домофон").split())

                discovered = {
                    "label": name,
                    "place_id": pid,
                    "door_id": door_id,
                    "camera_id": camera_id,
                    "operator": op,
                    "timezone_offset": tz_offset,
                }
                if not camera_id:
                    return True, f"Найден домофон {name} (Place {pid}, Door {door_id}), но Camera ID не обнаружен (возможно без камеры)", discovered
                return True, f"Найдено: {name} (Place {pid}, Door {door_id}, Cam {camera_id})", discovered

            # 3. Last resort: maybe account only has Forpost cameras without accesscontrols
            pid, op = candidates[0]
            self.session.headers["Operator"] = op
            cam_only = self._extract_camera_id({}, pid)
            if cam_only:
                discovered = {
                    "label": f"Камера {cam_only}",
                    "place_id": pid,
                    "door_id": "",
                    "camera_id": cam_only,
                    "operator": op,
                    "timezone_offset": 10800,
                }
                return True, f"Найдена камера {cam_only} (Place {pid}), но дверь домофона не найдена", discovered

            details = "; ".join(diag_notes) if diag_notes else f"проверено адресов: {len(candidates)}"
            return False, f"Домофон не найден ({details}). Возможно, умный домофон не подключён к этому договору.", None
        except Exception as e:
            return False, f"Ошибка сети: {e}", None

    def test_connection(self) -> Tuple[bool, str, Optional[DeviceInfo]]:
        """Validate credentials against the Dom.ru API without triggering any door actions."""
        if not is_config_ready(self.cfg):
            return False, "Заполните Token, Place ID и Camera ID", None
        try:
            r = self._get(f"/rest/v1/places/{self.place_id}/accesscontrols", timeout=6.0)
            if r.status_code == 200:
                info = self.get_device_info()
                quota_h = max(1, info.quota_seconds // 3600)
                return True, f"Подключено: {info.name} (архив {quota_h}ч)", info
            if r.status_code in (401, 403):
                return False, f"Токен отклонён сервером (HTTP {r.status_code})", None
            return False, f"Ошибка API (HTTP {r.status_code})", None
        except Exception as e:
            return False, f"Ошибка сети: {e}", None

    def _get(self, path: str, params: Optional[Dict[str, Any]] = None, timeout: float = 8.0) -> requests.Response:
        return self.session.get(self.base_url + path, params=params, timeout=timeout)

    def _post(self, path: str, payload: Dict[str, Any], timeout: float = 8.0) -> requests.Response:
        return self.session.post(self.base_url + path, json=payload, timeout=timeout)

    def get_device_info(self) -> DeviceInfo:
        try:
            r = self._get(f"/rest/v1/places/{self.place_id}/accesscontrols", timeout=6.0)
            if r.status_code == 200:
                items = r.json().get("data", [])
                for item in items:
                    if str(item.get("id")) == self.door_id or len(items) == 1:
                        name = (item.get("name") or "Домофон Дом.ру").strip()
                        name = " ".join(name.split())
                        self.tz_offset = int(item.get("timeZone") or self.tz_offset)
                        return DeviceInfo(
                            name=name,
                            quota_seconds=int(item.get("quota") or 259200),
                            timezone_offset=self.tz_offset,
                            allow_open=bool(item.get("allowOpen", True)),
                            allow_video=bool(item.get("allowVideo", True)),
                            video_download_available=bool(item.get("videoDownloadAvailable", True)),
                            record_type=str(item.get("recordType") or "CONTINUOUS"),
                        )
        except Exception as e:
            print("[API device_info error]:", e)
        return DeviceInfo(timezone_offset=self.tz_offset)

    def get_stream_url(
        self,
        timestamp: Optional[int] = None,
        light_stream: bool = False,
        speed: float = -1.0,
    ) -> Tuple[Optional[str], Optional[str]]:
        """
        Fetch RTSP stream URL.
        - Live mode: timestamp=None (uses current ts) and speed=-1.0
        - Archive mode: timestamp=<unix_ts> and speed=1.0 / 2.0 / 4.0
        Returns (url, error_message).
        """
        ts = int(time.time()) if timestamp is None else int(timestamp)
        params = {
            "TS": str(ts),
            "tz": str(self.tz_offset),
            "LightStream": "1" if light_stream else "0",
            "Format": "H264",
            "Speed": f"{speed:.1f}",
        }
        try:
            r = self._get(f"/rest/v1/forpost/cameras/{self.camera_id}/video", params=params, timeout=8.0)
            if r.status_code == 200:
                data = r.json().get("data") or {}
                url = data.get("URL")
                err = data.get("Error")
                if url:
                    return url, None
                return None, err or "Пустой URL потока"
            return None, f"HTTP {r.status_code}"
        except Exception as e:
            return None, str(e)

    def provision_sip_device(self, installation_id: str) -> Optional[Dict[str, str]]:
        """Register/fetch SIP credentials (realm, login, password) for instant incoming call INVITEs."""
        if not self.place_id or not self.door_id:
            return None
        try:
            r = self._post(
                f"/rest/v1/places/{self.place_id}/accesscontrols/{self.door_id}/sipdevices",
                {"installationId": installation_id},
                timeout=8.0,
            )
            if 200 <= r.status_code < 300:
                data = (r.json() or {}).get("data") or {}
                if data.get("realm") and data.get("login") and data.get("password"):
                    return {
                        "id": str(data.get("id") or ""),
                        "realm": str(data["realm"]),
                        "login": str(data["login"]),
                        "password": str(data["password"]),
                    }
        except Exception as e:
            print("[API sipdevices error]:", e)
        return None

    def open_door(self) -> Tuple[bool, str]:
        """Send unlock command to the intercom door."""
        if not self.place_id or not self.door_id:
            return False, "Дверь не настроена для этого аккаунта"
        path = f"/rest/v1/places/{self.place_id}/accesscontrols/{self.door_id}/actions"
        try:
            r = self._post(path, {"name": "accessControlOpen"}, timeout=8.0)
            if 200 <= r.status_code < 300:
                return True, "Дверь открыта"
            return False, f"Ошибка сервера ({r.status_code})"
        except Exception as e:
            return False, f"Ошибка сети: {e}"

    def get_snapshot(self, timestamp: Optional[int] = None, quota_seconds: int = 259200) -> Optional[bytes]:
        """
        Fetch JPEG snapshot:
        - Live (timestamp=None): fast REST videosnapshots endpoint.
        - Historical (timestamp=<unix_ts>): extracts the REAL archive frame at that exact second
          via ffmpeg from the archive stream (because Dom.ru's /snapshots endpoint ignores TS and
          always returns the current live image). Returns None if older than cloud archive quota.
        """
        if timestamp is None:
            try:
                r = self._get(
                    f"/rest/v1/places/{self.place_id}/accesscontrols/{self.door_id}/videosnapshots",
                    timeout=8.0,
                )
                if r.status_code == 200 and r.content and len(r.content) > 500 and r.content[:2] == b"\xff\xd8":
                    return r.content
            except Exception as e:
                print("[API live snapshot error]:", e)
            return None

        # Historical frame: only available within cloud archive quota
        age = int(time.time()) - int(timestamp)
        if age > quota_seconds:
            return None
        if age <= 8:
            return self.get_snapshot(timestamp=None)

        if not _has_ffmpeg():
            return None

        url, _ = self.get_stream_url(timestamp=int(timestamp), light_stream=False, speed=1.0)
        if not url:
            return None

        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error"]
        if url.lower().startswith("rtsp://"):
            cmd += ["-rtsp_transport", "tcp"]
        cmd += ["-i", url, "-frames:v", "1", "-q:v", "3", "-f", "image2pipe", "-vcodec", "mjpeg", "-"]
        try:
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            proc = subprocess.run(
                cmd,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                timeout=10,
                creationflags=creationflags,
            )
            if proc.returncode == 0 and len(proc.stdout) > 500 and proc.stdout[:2] == b"\xff\xd8":
                return proc.stdout
        except Exception as e:
            print("[API archive snapshot error]:", e)
        return None

    def get_call_events(self, include_notifications: bool = False) -> List[CallEvent]:
        """Fetch call history from place events."""
        events: List[CallEvent] = []
        try:
            r = self._get(f"/rest/v1/places/{self.place_id}/events", timeout=8.0)
            if r.status_code != 200:
                return events
            raw = r.json().get("data") or []
            for item in raw:
                ev_type = str(item.get("eventTypeName") or "")
                is_accepted = ev_type == "accessControlCallAccepted"
                is_missed = ev_type == "accessControlCallMissed"
                is_call = is_accepted or is_missed
                if not is_call and not include_notifications:
                    continue
                try:
                    ts = int(item.get("timestamp") or 0)
                except (TypeError, ValueError):
                    ts = 0
                msg = str(item.get("message") or item.get("header") or "Событие")
                msg = " ".join(msg.split())
                events.append(
                    CallEvent(
                        id=str(item.get("id") or ts),
                        event_type=ev_type,
                        timestamp=ts,
                        message=msg,
                        is_missed=is_missed,
                        is_call=is_call,
                    )
                )
            events.sort(key=lambda e: e.timestamp, reverse=True)
        except Exception as e:
            print("[API call_events error]:", e)
        return events

    def get_camera_events(self) -> List[CameraEvent]:
        """Fetch Forpost camera timeline activity intervals."""
        items: List[CameraEvent] = []
        try:
            r = self._get(f"/rest/v1/forpost/cameras/{self.camera_id}/events", timeout=8.0)
            if r.status_code != 200:
                return items
            raw = r.json().get("data") or []
            for item in raw:
                items.append(
                    CameraEvent(
                        id=int(item.get("ID") or 0),
                        timestamp=int(item.get("Time") or 0),
                        duration=int(item.get("Duration") or 0),
                        message=str(item.get("Message") or "").strip(),
                        subject_id=int(item.get("EventSubjectID") or 0),
                    )
                )
            items.sort(key=lambda e: e.timestamp, reverse=True)
        except Exception as e:
            print("[API camera_events error]:", e)
        return items
