import os
import platform
import re
import subprocess
import sys
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import requests

APP_VERSION = "2.5.1"
FEEDBACK_SURVEY_VERSION = "2.5.0"
FEEDBACK_FORM_ID = "1FAIpQLScpk2gDqFawWUOqAZxBvJwiOWyQ8rOsJQoMboxRF_7Urbn9FA"
FEEDBACK_FORM_ACTION_URL = f"https://docs.google.com/forms/d/e/{FEEDBACK_FORM_ID}/formResponse"
FEEDBACK_FORM_VIEW_URL = f"https://docs.google.com/forms/d/e/{FEEDBACK_FORM_ID}/viewform"
FEEDBACK_ENTRY_PLATFORM = "entry.1959546880"
FEEDBACK_ENTRY_RATING = "entry.1916511581"
FEEDBACK_ENTRY_FEATURES = "entry.252958273"
FEEDBACK_ENTRY_LOCATION = "entry.1070024940"
FEEDBACK_ENTRY_COMMENT = "entry.712167264"
GITHUB_REPO = "Ilysha44/domru-intercom-pro"
GITHUB_BRANCH = "main"
GITHUB_REPO_URL = f"https://github.com/{GITHUB_REPO}"

UPDATABLE_FILES = [
    "api.py",
    "themes.py",
    "icons.py",
    "modals.py",
    "sip_client.py",
    "tray.py",
    "updater.py",
    "domru.py",
]


@dataclass
class UpdateInfo:
    ok: bool
    has_update: bool = False
    local_ref: str = ""
    remote_ref: str = ""
    remote_sha: str = ""
    remote_full_sha: str = ""
    summary: str = ""
    date_str: str = ""
    url: str = GITHUB_REPO_URL
    error: Optional[str] = None


def _parse_version_tuple(ver_str: str) -> Tuple[int, ...]:
    cleaned = str(ver_str or "").strip().lstrip("vV")
    nums = [int(p) for p in re.findall(r"\d+", cleaned)[:4]]
    return tuple(nums) if nums else (0,)


def is_remote_version_newer(remote_tag: str, local_ver: str) -> bool:
    rt = _parse_version_tuple(remote_tag)
    lt = _parse_version_tuple(local_ver)
    max_len = max(len(rt), len(lt))
    rt = rt + (0,) * (max_len - len(rt))
    lt = lt + (0,) * (max_len - len(lt))
    return rt > lt


def get_local_commit(app_dir: str, cfg: Optional[Dict[str, Any]] = None) -> str:
    """Return local 7-char commit SHA from config.json or .git."""
    saved = str((cfg or {}).get("installed_commit") or "").strip()
    git_dir = os.path.join(app_dir, ".git")
    git_sha = ""
    if os.path.isdir(git_dir):
        try:
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            out = subprocess.check_output(
                ["git", "-C", app_dir, "rev-parse", "--short=7", "HEAD"],
                stderr=subprocess.DEVNULL,
                timeout=3,
                creationflags=creationflags,
            )
            git_sha = out.decode("utf-8", "ignore").strip()
        except Exception:
            pass
    return (saved[:7] or git_sha[:7])


def check_for_updates(app_dir: str, cfg: Optional[Dict[str, Any]] = None) -> UpdateInfo:
    """Check GitHub Releases (in frozen EXE mode) or main commits (in source mode)."""
    local_sha = get_local_commit(app_dir, cfg)
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": f"DomruIntercomPro/{APP_VERSION}",
    }

    try:
        # In frozen EXE mode, compare strictly against published GitHub Releases (with .exe asset!)
        if getattr(sys, "frozen", False):
            rr = requests.get(
                f"https://api.github.com/repos/{GITHUB_REPO}/releases/latest",
                headers=headers,
                timeout=10.0,
            )
            if rr.status_code != 200:
                return UpdateInfo(
                    ok=False,
                    local_ref=f"v{APP_VERSION}",
                    error=f"GitHub Releases вернул HTTP {rr.status_code}",
                )
            rel = rr.json()
            tag = str(rel.get("tag_name") or "").strip()
            html_url = str(rel.get("html_url") or GITHUB_REPO_URL)
            raw_date = str(rel.get("published_at") or "")
            date_clean = raw_date.replace("T", " ").replace("Z", " UTC")[:16] if raw_date else ""
            title = str(rel.get("name") or tag or "Новый релиз").strip()
            has_exe = any(str(a.get("name") or "").lower().endswith(".exe") for a in (rel.get("assets") or []))
            newer = bool(tag) and is_remote_version_newer(tag, APP_VERSION) and has_exe
            return UpdateInfo(
                ok=True,
                has_update=newer,
                local_ref=f"v{APP_VERSION}",
                remote_ref=tag or f"v{APP_VERSION}",
                remote_sha=tag,
                remote_full_sha=tag,
                summary=title if has_exe else f"{title} (сборка EXE ещё идёт...)",
                date_str=date_clean,
                url=html_url,
            )

        # Source / Python script mode: check latest commit on main
        r = requests.get(
            f"https://api.github.com/repos/{GITHUB_REPO}/commits/{GITHUB_BRANCH}",
            headers=headers,
            timeout=10.0,
        )
        if r.status_code != 200:
            return UpdateInfo(
                ok=False,
                local_ref=local_sha or APP_VERSION,
                error=f"GitHub API вернул HTTP {r.status_code}",
            )

        data = r.json()
        full_sha = str(data.get("sha") or "")
        short_sha = full_sha[:7]
        commit_obj = data.get("commit") or {}
        raw_msg = str(commit_obj.get("message") or "").splitlines()[0].strip()
        raw_date = str((commit_obj.get("committer") or {}).get("date") or "")
        date_clean = raw_date.replace("T", " ").replace("Z", " UTC")[:16] if raw_date else ""
        html_url = str(data.get("html_url") or GITHUB_REPO_URL)

        remote_label = f"{GITHUB_BRANCH}@{short_sha}"
        try:
            rr = requests.get(
                f"https://api.github.com/repos/{GITHUB_REPO}/releases/latest",
                headers=headers,
                timeout=4.0,
            )
            if rr.status_code == 200:
                rel = rr.json()
                tag = str(rel.get("tag_name") or "").strip()
                if tag:
                    remote_label = f"{tag} ({short_sha})"
                    html_url = str(rel.get("html_url") or html_url)
        except Exception:
            pass

        if not local_sha:
            has_update = True
            local_label = f"v{APP_VERSION} (ZIP)"
        else:
            has_update = short_sha.lower() != local_sha.lower()
            local_label = f"v{APP_VERSION} ({local_sha})"

        return UpdateInfo(
            ok=True,
            has_update=has_update,
            local_ref=local_label,
            remote_ref=remote_label,
            remote_sha=short_sha,
            remote_full_sha=full_sha or short_sha,
            summary=raw_msg or "Обновление кода",
            date_str=date_clean,
            url=html_url,
        )
    except Exception as e:
        return UpdateInfo(ok=False, local_ref=local_sha or APP_VERSION, error=f"Нет связи с GitHub: {e}")


def _fetch_file_bytes(ref: str, fname: str) -> Tuple[Optional[bytes], str]:
    """Fetch exact file at commit ref from raw.githubusercontent.com with api.github.com fallback."""
    ua = f"DomruIntercomPro/{APP_VERSION}"
    attempts = [
        (
            f"https://raw.githubusercontent.com/{GITHUB_REPO}/{ref}/{fname}",
            {"User-Agent": ua, "Cache-Control": "no-cache"},
        ),
        (
            f"https://api.github.com/repos/{GITHUB_REPO}/contents/{fname}?ref={ref}",
            {"User-Agent": ua, "Accept": "application/vnd.github.raw"},
        ),
    ]
    last_err = ""
    for url, hdrs in attempts:
        try:
            r = requests.get(url, headers=hdrs, timeout=14.0)
            if r.status_code == 200 and r.content:
                return r.content, ""
            last_err = f"HTTP {r.status_code}"
        except Exception as e:
            last_err = str(e)
    return None, last_err


def download_and_apply_update(app_dir: str, remote_sha: str) -> Tuple[bool, str, List[str]]:
    """
    Download latest EXE (frozen mode) or Python modules pinned to exact commit SHA (source mode),
    verifying integrity before atomically replacing files.
    """
    ref = (remote_sha or GITHUB_BRANCH).strip()

    # Frozen standalone EXE mode: download latest Windows EXE from GitHub Releases
    if getattr(sys, "frozen", False):
        cur_exe = os.path.abspath(sys.executable)
        new_exe = cur_exe + ".new"
        try:
            headers = {
                "Accept": "application/vnd.github+json",
                "User-Agent": f"DomruIntercomPro/{APP_VERSION}",
            }
            rel_resp = requests.get(
                f"https://api.github.com/repos/{GITHUB_REPO}/releases/latest",
                headers=headers,
                timeout=12.0,
            )
            if rel_resp.status_code != 200:
                return False, f"GitHub Releases недоступен (HTTP {rel_resp.status_code})", []
            rel = rel_resp.json()
            exe_url = ""
            expected_asset_size = 0
            for asset in rel.get("assets") or []:
                name = str(asset.get("name") or "").lower()
                if name.endswith(".exe"):
                    exe_url = str(asset.get("browser_download_url") or "")
                    expected_asset_size = int(asset.get("size") or 0)
                    break
            if not exe_url:
                return False, "В последнем релизе нет .exe файла — откройте GitHub Releases.", []

            written_bytes = 0
            expected_len = expected_asset_size
            with requests.get(exe_url, headers={"User-Agent": f"DomruIntercomPro/{APP_VERSION}"}, stream=True, timeout=60.0) as dl:
                if dl.status_code != 200:
                    return False, f"Не удалось скачать новый EXE (HTTP {dl.status_code})", []
                cl_hdr = dl.headers.get("Content-Length")
                if cl_hdr and cl_hdr.isdigit():
                    expected_len = int(cl_hdr)
                with open(new_exe, "wb") as f:
                    for chunk in dl.iter_content(chunk_size=65536):
                        if chunk:
                            f.write(chunk)
                            written_bytes += len(chunk)

            if written_bytes < 5_000_000 or (expected_len > 0 and written_bytes != expected_len):
                try:
                    os.remove(new_exe)
                except Exception:
                    pass
                return False, f"Файл EXE скачался не полностью ({written_bytes} из {expected_len} байт).", []

            with open(new_exe, "rb") as f:
                if f.read(2) != b"MZ":
                    os.remove(new_exe)
                    return False, "Скачанный файл не является Windows EXE.", []

            # UTF-8 batch with chcp 65001 so Cyrillic folder paths work cleanly!
            bat_path = os.path.join(app_dir, "_apply_update.cmd")
            bat = (
                "@echo off\r\n"
                "chcp 65001 >nul\r\n"
                "setlocal\r\n"
                "for /L %%i in (1,1,30) do (\r\n"
                f'  move /Y "{new_exe}" "{cur_exe}" >nul 2>&1\r\n'
                "  if not errorlevel 1 goto launch\r\n"
                "  ping 127.0.0.1 -n 2 >nul\r\n"
                ")\r\n"
                f'if exist "{new_exe}" del /F /Q "{new_exe}" >nul 2>&1\r\n'
                ":launch\r\n"
                f'start "" "{cur_exe}"\r\n'
                'del "%~f0"\r\n'
            )
            with open(bat_path, "w", encoding="utf-8") as f:
                f.write(bat)
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0)
            subprocess.Popen(["cmd.exe", "/C", bat_path], cwd=app_dir, creationflags=creationflags)
            tag = str(rel.get("tag_name") or ref[:7])
            return True, f"Скачан новый EXE ({tag}). Перезапускаю приложение...", [os.path.basename(cur_exe)]
        except Exception as e:
            if os.path.exists(new_exe):
                try:
                    os.remove(new_exe)
                except Exception:
                    pass
            return False, f"Ошибка обновления EXE: {e}", []

    # If local folder is a clean git checkout, try fast-forward pull first
    if os.path.isdir(os.path.join(app_dir, ".git")):
        try:
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            p = subprocess.run(
                ["git", "-C", app_dir, "pull", "--ff-only", "origin", GITHUB_BRANCH],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=15,
                creationflags=creationflags,
            )
            if p.returncode == 0:
                return True, f"Обновлено через git pull до {ref[:7]}. Нажмите «Перезапустить».", list(UPDATABLE_FILES)
        except Exception:
            pass

    staged: Dict[str, bytes] = {}
    tmp_paths: List[str] = []
    try:
        for fname in UPDATABLE_FILES:
            content, err = _fetch_file_bytes(ref, fname)
            if not content:
                return False, f"Не удалось скачать {fname} ({err})", []
            try:
                compile(content.decode("utf-8"), fname, "exec")
            except Exception as syn_err:
                return False, f"Ошибка синтаксиса в {fname}: {syn_err}", []
            staged[fname] = content

        # Stage all temp files first, then atomically os.replace()
        for fname, content in staged.items():
            tmp_path = os.path.join(app_dir, f".{fname}.upd.tmp")
            with open(tmp_path, "wb") as f:
                f.write(content)
                f.flush()
            tmp_paths.append(tmp_path)

        written: List[str] = []
        for fname, tmp_path in zip(staged.keys(), tmp_paths):
            target = os.path.join(app_dir, fname)
            os.replace(tmp_path, target)
            written.append(fname)

        return True, f"Обновлено {len(written)} файлов до {ref[:7]}. Нажмите «Перезапустить».", written
    except Exception as e:
        for tp in tmp_paths:
            if os.path.exists(tp):
                try:
                    os.remove(tp)
                except Exception:
                    pass
        return False, f"Ошибка загрузки обновления: {e}", []


def get_platform_summary() -> str:
    """Minimal anonymous platform + version string (no hostnames, IPs, or personal IDs)."""
    os_name = platform.system() or "Desktop"
    os_rel = platform.release() or ""
    if os_name == "Windows":
        try:
            build = int(platform.version().split(".")[-1])
            if os_rel == "10" and build >= 22000:
                os_rel = "11"
        except Exception:
            pass
    pkg = "EXE" if getattr(sys, "frozen", False) else "Python"
    return f"{os_name} {os_rel} ({pkg}) • v{APP_VERSION}".strip()


def submit_feedback(
    rating: int,
    features: List[str],
    location: str,
    comment: str,
) -> Tuple[bool, str]:
    """Voluntarily submits anonymous user feedback to Google Forms over HTTPS."""
    payload = {
        FEEDBACK_ENTRY_PLATFORM: get_platform_summary(),
        FEEDBACK_ENTRY_RATING: f"{rating}/5" if 1 <= rating <= 5 else "",
        FEEDBACK_ENTRY_FEATURES: ", ".join(f.strip() for f in features if f.strip()),
        FEEDBACK_ENTRY_LOCATION: (location or "").strip()[:120],
        FEEDBACK_ENTRY_COMMENT: (comment or "").strip()[:2000],
    }
    try:
        resp = requests.post(
            FEEDBACK_FORM_ACTION_URL,
            data=payload,
            headers={"User-Agent": f"DomruIntercomPro/{APP_VERSION}"},
            timeout=12,
        )
        if 200 <= resp.status_code < 400:
            return True, "Спасибо! Ваш отзыв успешно отправлен."
        return False, f"Google Forms вернул HTTP {resp.status_code}"
    except Exception as exc:
        return False, f"Не удалось отправить: {exc}"
