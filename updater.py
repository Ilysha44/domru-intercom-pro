import os
import subprocess
from dataclasses import dataclass
from typing import Any, Dict, List, Optional, Tuple

import requests

APP_VERSION = "2.2.0"
GITHUB_REPO = "Ilysha44/domru-intercom-pro"
GITHUB_BRANCH = "main"
GITHUB_REPO_URL = f"https://github.com/{GITHUB_REPO}"

UPDATABLE_FILES = [
    "api.py",
    "icons.py",
    "modals.py",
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
    summary: str = ""
    date_str: str = ""
    url: str = GITHUB_REPO_URL
    error: Optional[str] = None


def get_local_commit(app_dir: str, cfg: Optional[Dict[str, Any]] = None) -> str:
    """Return local 7-char commit SHA from .git if available, else from config.json."""
    git_dir = os.path.join(app_dir, ".git")
    if os.path.isdir(git_dir):
        try:
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            out = subprocess.check_output(
                ["git", "-C", app_dir, "rev-parse", "--short=7", "HEAD"],
                stderr=subprocess.DEVNULL,
                timeout=3,
                creationflags=creationflags,
            )
            sha = out.decode("utf-8", "ignore").strip()
            if sha:
                return sha
        except Exception:
            pass
    if cfg:
        saved = str(cfg.get("installed_commit") or "").strip()
        if saved:
            return saved[:7]
    return ""


def check_for_updates(app_dir: str, cfg: Optional[Dict[str, Any]] = None) -> UpdateInfo:
    """Check GitHub repository for newer releases or commits on main."""
    local_sha = get_local_commit(app_dir, cfg)
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": f"DomruIntercomPro/{APP_VERSION}",
    }

    try:
        # 1. Check latest commit on main branch
        r = requests.get(
            f"https://api.github.com/repos/{GITHUB_REPO}/commits/{GITHUB_BRANCH}",
            headers=headers,
            timeout=8.0,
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

        # Optional: check if there's also a tagged release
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
            # First time checking without recorded commit: show remote info & allow syncing
            has_update = False
            local_label = f"v{APP_VERSION} (локальная)"
        else:
            has_update = short_sha.lower() != local_sha.lower()
            local_label = f"v{APP_VERSION} ({local_sha})"

        return UpdateInfo(
            ok=True,
            has_update=has_update,
            local_ref=local_label,
            remote_ref=remote_label,
            remote_sha=short_sha,
            summary=raw_msg or "Обновление кода",
            date_str=date_clean,
            url=html_url,
        )
    except Exception as e:
        return UpdateInfo(ok=False, local_ref=local_sha or APP_VERSION, error=f"Нет связи с GitHub: {e}")


def download_and_apply_update(app_dir: str, remote_sha: str) -> Tuple[bool, str, List[str]]:
    """
    Safely download latest Python modules from GitHub main branch, syntax-check all of them
    before writing to disk, and never touch config.json or captures/.
    """
    staged: Dict[str, bytes] = {}
    headers = {"User-Agent": f"DomruIntercomPro/{APP_VERSION}"}

    try:
        for fname in UPDATABLE_FILES:
            url = f"https://raw.githubusercontent.com/{GITHUB_REPO}/{GITHUB_BRANCH}/{fname}"
            r = requests.get(url, headers=headers, timeout=12.0)
            if r.status_code != 200 or not r.content:
                return False, f"Не удалось скачать {fname} (HTTP {r.status_code})", []
            # Validate Python syntax before touching local files!
            try:
                compile(r.content.decode("utf-8"), fname, "exec")
            except Exception as syn_err:
                return False, f"Ошибка синтаксиса в {fname}: {syn_err}", []
            staged[fname] = r.content

        written: List[str] = []
        for fname, content in staged.items():
            target = os.path.join(app_dir, fname)
            with open(target, "wb") as f:
                f.write(content)
            written.append(fname)

        return True, f"Обновлено {len(written)} файлов до {remote_sha}. Перезапустите приложение.", written
    except Exception as e:
        return False, f"Ошибка загрузки обновления: {e}", []
