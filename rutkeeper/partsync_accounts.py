"""Copy PartSync dashboard accounts from the database already on this Pi.

PartSync stores a scrypt hash, never the password itself. The hash is copied as
it is, and TUA accepts the same password. Updating an existing account signs
that account out.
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
    """Copy PartSync accounts, including the current PartSync password hash.

    An email that already exists on TUA is updated to the PartSync hash, so the
    PartSync password signs in. Returns the emails copied or updated and a short
    note for the console. Hashes are never included in the note.
    """
    source = find_database()
    if source is None:
        return [], (
            "No PartSync database was found on this Pi. "
            "If you know the file, run: sudo PARTSYNC_DB=/path/to/partsync.db tua-user import-partsync"
        )
    rows, problem = read_accounts(source)
    if problem:
        return [], problem
    copied: list[str] = []
    updated: list[str] = []
    for row in rows:
        email = auth.normalize_email(str(row.get("email") or ""))
        stored = str(row.get("password_hash") or "")
        if not email or not _looks_like_hash(stored):
            continue
        account = db.user_by_email(email)
        if account:
            if account["password_hash"] != stored:
                db.set_password(account["id"], stored)
                updated.append(email)
            continue
        name = str(row.get("name") or "").strip()[:80]
        db.add_user(email, name, stored)
        copied.append(email)
    changed = copied + updated
    if copied:
        db.add_event("info", "account", f"Copied {len(copied)} account(s) from PartSync.")
    if updated:
        db.add_event("info", "account", f"Updated {len(updated)} account password(s) from PartSync.")
    if changed:
        parts = []
        if copied:
            parts.append(f"Copied {len(copied)} account(s) from {source}.")
        if updated:
            parts.append(f"Updated {len(updated)} account password(s) from {source}.")
        return changed, " ".join(parts)
    if rows:
        return [], f"PartSync accounts in {source} already match TUA."
    return [], f"PartSync database {source} has no accounts to copy."


def find_database() -> Path | None:
    found = [candidate for candidate in _candidates() if candidate.is_file()]
    if not found:
        return None
    for candidate in found:
        rows, problem = read_accounts(candidate)
        if not problem and rows:
            return candidate
    return found[0]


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
    found.extend(_databases_from_service())
    found.extend(_databases_from_processes())
    for folder in _partsync_folders():
        found.extend(_databases_in(folder))
        found.extend(_db_files_under(folder))
    for home in _homes():
        found.extend(_db_files_under(home, max_depth=5))
    unique: list[Path] = []
    for path in found:
        if path not in unique:
            unique.append(path)
    return unique


def _homes() -> list[Path]:
    homes: list[Path] = []
    sudo_user = os.environ.get("SUDO_USER", "").strip()
    if sudo_user and sudo_user != "root":
        homes.append(Path("/home") / sudo_user)
    homes.extend([Path("/home/pi"), Path("/home/dom"), Path.home()])
    home_root = Path("/home")
    if home_root.is_dir():
        try:
            homes.extend(sorted(path for path in home_root.iterdir() if path.is_dir()))
        except OSError:
            pass
    unique: list[Path] = []
    for home in homes:
        if home not in unique:
            unique.append(home)
    return unique


def _partsync_folders() -> list[Path]:
    folders: list[Path] = []
    roots = [*_homes(), Path("/opt"), Path("/srv"), Path("/var/lib")]
    for root in roots:
        if not root.is_dir():
            continue
        try:
            children = list(root.iterdir())
        except OSError:
            continue
        for child in children:
            if not child.is_dir() or "partsync" not in child.name.lower():
                continue
            folders.append(child)
            nested = child / "partsync"
            if nested.is_dir():
                folders.append(nested)
    unique: list[Path] = []
    for folder in folders:
        if folder not in unique:
            unique.append(folder)
    return unique


def _databases_in(folder: Path) -> list[Path]:
    paths: list[Path] = []
    configured = _database_path_from_env(folder)
    if configured is not None:
        paths.append(configured)
    paths.append(folder / "data" / "partsync.db")
    paths.append(folder / "partsync.db")
    return paths


def _db_files_under(root: Path, max_depth: int = 4) -> list[Path]:
    if not root.is_dir():
        return []
    found: list[Path] = []
    root_depth = len(root.parts)
    try:
        for dirpath, dirnames, filenames in os.walk(root):
            current = Path(dirpath)
            depth = len(current.parts) - root_depth
            dirnames[:] = [
                name
                for name in dirnames
                if name not in {".git", "node_modules", ".next", ".venv"} and not name.startswith(".")
            ]
            if depth >= max_depth:
                dirnames[:] = []
            if "partsync.db" in filenames:
                found.append(current / "partsync.db")
    except OSError:
        return found
    return found


def _databases_from_service() -> list[Path]:
    paths: list[Path] = []
    for unit in (
        Path("/etc/systemd/system/partsync.service"),
        Path("/lib/systemd/system/partsync.service"),
    ):
        paths.extend(_databases_from_unit(unit))
    return paths


def _databases_from_unit(unit: Path) -> list[Path]:
    if not unit.is_file():
        return []
    try:
        text = unit.read_text(encoding="utf-8")
    except OSError:
        return []
    folder: Path | None = None
    paths: list[Path] = []
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("WorkingDirectory="):
            folder = Path(line.split("=", 1)[1].strip())
        elif line.startswith("EnvironmentFile="):
            env_file = Path(line.split("=", 1)[1].strip().lstrip("-"))
            configured = _database_path_from_file(env_file, env_file.parent)
            if configured is not None:
                paths.append(configured)
        elif line.startswith("Environment="):
            value = line.split("=", 1)[1].strip().strip("'\"")
            if value.startswith("DATABASE_PATH="):
                db_path = value.split("=", 1)[1].strip().strip("'\"")
                if db_path:
                    paths.append(Path(db_path))
    if folder is not None:
        paths.extend(_databases_in(folder))
    return paths


def _databases_from_processes() -> list[Path]:
    proc = Path("/proc")
    if not proc.is_dir():
        return []
    paths: list[Path] = []
    try:
        entries = list(proc.iterdir())
    except OSError:
        return []
    for entry in entries:
        if not entry.name.isdigit():
            continue
        try:
            cmdline = (entry / "cmdline").read_bytes().replace(b"\x00", b" ").decode("utf-8", "replace").lower()
        except OSError:
            continue
        if "partsync" not in cmdline and "next" not in cmdline:
            continue
        try:
            cwd = Path(os.readlink(entry / "cwd"))
        except OSError:
            continue
        if "partsync" not in str(cwd).lower() and "partsync" not in cmdline:
            continue
        paths.extend(_databases_in(cwd))
        configured = _database_path_from_proc_environ(entry / "environ", cwd)
        if configured is not None:
            paths.append(configured)
    return paths


def _database_path_from_proc_environ(environ_file: Path, folder: Path) -> Path | None:
    try:
        raw = environ_file.read_bytes()
    except OSError:
        return None
    for item in raw.split(b"\x00"):
        if not item.startswith(b"DATABASE_PATH="):
            continue
        value = item.split(b"=", 1)[1].decode("utf-8", "replace").strip()
        if not value:
            return None
        path = Path(value)
        return path if path.is_absolute() else folder / path
    return None


def _database_path_from_env(folder: Path) -> Path | None:
    return _database_path_from_file(folder / ".env.local", folder)


def _database_path_from_file(env_file: Path, folder: Path) -> Path | None:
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
