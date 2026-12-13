import os
import subprocess
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import requests

APP_VERSION = "2.2.1"
GITHUB_REPO = "Ilysha44/domru-intercom-pro"
GITHUB_BRANCH = "main"
GITHUB_REPO_URL = f"https://github.com/{GITHUB_REPO}"

UPDATABLE_FILES = [
    "api.py",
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
    # Prefer saved SHA if app updated itself via raw download, otherwise git HEAD
    return (saved[:7] or git_sha[:7])


def check_for_updates(app_dir: str, cfg: Optional[Dict[str, Any]] = None) -> UpdateInfo:
    """Check GitHub repository for newer commits/releases on main."""
    local_sha = get_local_commit(app_dir, cfg)
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": f"DomruIntercomPro/{APP_VERSION}",
    }

    try:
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
            # Downloaded as ZIP without .git or first check: allow one-click update!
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
    Download latest Python modules pinned to exact commit SHA (zero CDN caching!),
    syntax-check every file before touching disk, and never touch config.json or captures/.
    """
    ref = (remote_sha or GITHUB_BRANCH).strip()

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

        written: List[str] = []
        for fname, content in staged.items():
            target = os.path.join(app_dir, fname)
            with open(target, "wb") as f:
                f.write(content)
            written.append(fname)

        return True, f"Обновлено {len(written)} файлов до {ref[:7]}. Нажмите «Перезапустить».", written
    except Exception as e:
        return False, f"Ошибка загрузки обновления: {e}", []
