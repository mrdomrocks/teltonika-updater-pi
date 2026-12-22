"""Copy PartSync dashboard accounts from the database already on this Pi.

PartSync stores a scrypt hash, never the password itself. The hash is copied as
it is, and TUA accepts the same password. Sessions are left behind.
"""

from __future__ import annotations

import os
import sqlite3
from pathlib import Path

from rutkeeper import auth
from rutkeeper.db import DB


def import_if_empty(db: DB) -> list[str]:
    """On first start, reuse the PartSync accounts already stored on this Pi."""
    if os.environ.get("RUTKEEPER_SKIP_PARTSYNC_IMPORT") == "1":
        return []
    if db.user_count():
        return []
    copied, _note = copy_accounts(db)
    return copied


def copy_accounts(db: DB) -> tuple[list[str], str]:
    """Add PartSync accounts that TUA does not already have.

    Returns the emails copied and a short note for the console. Hashes are never
    included in the note.
    """
    source = find_database()
    if source is None:
        return [], "No PartSync database was found on this Pi."
    rows, problem = read_accounts(source)
    if problem:
        return [], problem
    copied: list[str] = []
    for row in rows:
        email = auth.normalize_email(str(row.get("email") or ""))
        stored = str(row.get("password_hash") or "")
        if not email or not _looks_like_hash(stored):
            continue
        if db.user_by_email(email):
            continue
        name = str(row.get("name") or "").strip()[:80]
        db.add_user(email, name, stored)
        copied.append(email)
    if copied:
        db.add_event("info", "account", f"Copied {len(copied)} account(s) from PartSync.")
        return copied, f"Copied {len(copied)} account(s) from {source}."
    if rows:
        return [], f"PartSync accounts in {source} are already on TUA."
    return [], f"PartSync database {source} has no accounts to copy."


def find_database() -> Path | None:
    for candidate in _candidates():
        if candidate.is_file():
            return candidate
    return None


def read_accounts(path: Path) -> tuple[list[dict[str, str]], str]:
    try:
        conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=5)
    except sqlite3.Error:
        return [], f"Could not read the PartSync database at {path}."
    try:
        conn.row_factory = sqlite3.Row
        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type = 'table'")
        }
        if "users" not in tables:
            return [], f"PartSync database {path} has no saved accounts."
        rows = conn.execute("SELECT email, name, password_hash FROM users").fetchall()
    except sqlite3.Error:
        return [], f"Could not read accounts from {path}."
    finally:
        conn.close()
    return [dict(row) for row in rows], ""


def _looks_like_hash(stored: str) -> bool:
    parts = stored.split("$")
    return len(parts) == 3 and parts[0] == "scrypt" and bool(parts[1]) and bool(parts[2])


def _candidates() -> list[Path]:
    found: list[Path] = []
    override = os.environ.get("PARTSYNC_DB", "").strip()
    if override:
        found.append(Path(override))
    homes = [Path("/home/pi"), Path.home()]
    home_root = Path("/home")
    if home_root.is_dir():
        homes.extend(sorted(path for path in home_root.iterdir() if path.is_dir()))
    seen: set[Path] = set()
    for home in homes:
        folder = home / "partsync"
        if folder in seen:
            continue
        seen.add(folder)
        found.extend(_databases_in(folder))
    # Keep the first mention of each path, including a missing override so the
    # caller can say that file was not found only when nothing else exists.
    unique: list[Path] = []
    for path in found:
        if path not in unique:
            unique.append(path)
    return unique


def _databases_in(folder: Path) -> list[Path]:
    paths: list[Path] = []
    configured = _database_path_from_env(folder)
    if configured is not None:
        paths.append(configured)
    paths.append(folder / "data" / "partsync.db")
    return paths


def _database_path_from_env(folder: Path) -> Path | None:
    env_file = folder / ".env.local"
    if not env_file.is_file():
        return None
    try:
        text = env_file.read_text(encoding="utf-8")
    except OSError:
        return None
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip() != "DATABASE_PATH":
            continue
        value = value.strip().strip("'\"")
        if not value:
            return None
        path = Path(value)
        return path if path.is_absolute() else folder / path
    return None
