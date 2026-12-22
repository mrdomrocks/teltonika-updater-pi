"""Web app for the TUA Pi appliance."""

from __future__ import annotations

import json
import os
import secrets
import time
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from jinja2 import Environment, FileSystemLoader, select_autoescape

from rutkeeper import __version__
from rutkeeper import auth
from rutkeeper.crypto import SecretBox
from rutkeeper.db import DB
from rutkeeper.partsync_accounts import import_if_empty
from rutkeeper.firmware import human_size
from rutkeeper.rutos import RutosError
from rutkeeper.bench import Bench, connect_host, files_root
from rutkeeper.bench import Busy as BenchBusy
from rutkeeper.rms import format_mac, name_for, prefix_for, read_access_token, read_devices, remember_device, token_path
from rutkeeper.worker import Runner

PACKAGE = Path(__file__).resolve().parent


def default_data_dir() -> Path:
    env = os.environ.get("RUTKEEPER_DATA")
    if env:
        return Path(env)
    return Path.cwd() / "data"


def format_local(value: object) -> str:
    if not value:
        return "—"
    try:
        stamp = datetime.fromisoformat(str(value))
    except ValueError:
        return str(value)
    if stamp.tzinfo is None:
        stamp = stamp.replace(tzinfo=timezone.utc)
    return stamp.astimezone().strftime("%d %b %Y %H:%M")


def phone_name(settings: dict[str, str]) -> str:
    """Name the Android app shows for this Pi. Blank and retired names stay TUA."""
    raw = (settings.get("site_name") or "").strip()
    if raw in {"", "Rutkeeper", "TUA"}:
        return "TUA"
    return raw


def pretty_json(text: str) -> str:
    if not text:
        return ""
    try:
        return json.dumps(json.loads(text), indent=2)[:8000]
    except (ValueError, TypeError):
        return text[:8000]


def create_app(data_dir: Path | None = None, secure_cookies: bool = False) -> FastAPI:
    data = Path(data_dir) if data_dir is not None else default_data_dir()
    data.mkdir(parents=True, exist_ok=True)
    (data / "backups").mkdir(parents=True, exist_ok=True)
    db = DB(data / "rutkeeper.sqlite")
    import_if_empty(db)
    box = SecretBox(data / "secret.key")
    runner = Runner(db, box, data / "backups")
    runner.demo_delay = float(os.environ.get("RUTKEEPER_DEMO_DELAY", "0.5"))
    bench = Bench(db, box, files_root(data))
    watch = os.environ.get("RUTKEEPER_DISABLE_SCHEDULER") != "1"

    env = Environment(
        loader=FileSystemLoader(PACKAGE / "templates"),
        autoescape=select_autoescape(["html"]),
    )
    env.filters["when"] = format_local
    env.filters["size"] = lambda value: human_size(int(value)) if value else "—"

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        if watch:
            bench.start()
        yield
        bench.stop()
        db.close()

    app = FastAPI(title="TUA", docs_url=None, redoc_url=None, lifespan=lifespan)
    app.state.db = db
    app.state.runner = runner
    app.state.bench = bench
    app.state.secrets = box
    app.mount("/static", StaticFiles(directory=PACKAGE / "static"), name="static")

    def render(request: Request, template: str, status: int = 200, **ctx: object) -> HTMLResponse:
        settings = db.settings()
        now = datetime.now().astimezone()
        html = env.get_template(template).render(
            csrf=request.state.csrf,
            settings=settings,
            site_name=phone_name(settings),
            notice=request.query_params.get("notice", ""),
            version=__version__,
            now_label=now.strftime("%H:%M"),
            zone_label=now.tzname() or "local",
            now_epoch=int(now.timestamp() * 1000),
            path=request.url.path,
            user=getattr(request.state, "user", None),
            **ctx,
        )
        return HTMLResponse(html, status_code=status)

    def redirect(url: str, notice: str = "") -> RedirectResponse:
        if notice:
            join = "&" if "?" in url else "?"
            url = f"{url}{join}notice={notice}"
        return RedirectResponse(url, status_code=303)

    async def posted(request: Request):
        form = await request.form()
        sent = form.get("csrf") or request.headers.get("x-csrf")
        if sent != request.state.csrf:
            raise HTTPException(403, "The form expired. Reload the page and try again.")
        return form

    @app.middleware("http")
    async def csrf_middleware(request: Request, call_next):
        token = request.cookies.get("csrf") or secrets.token_urlsafe(32)
        request.state.csrf = token
        response = await call_next(request)
        if request.cookies.get("csrf") != token:
            response.set_cookie("csrf", token, httponly=True, samesite="lax", secure=secure_cookies, path="/")
        return response

    @app.middleware("http")
    async def login_middleware(request: Request, call_next):
        path = request.url.path
        token = request.cookies.get(auth.SESSION_COOKIE)
        user = db.session_user(auth.token_hash(token), int(time.time())) if token else None
        request.state.user = user
        # The phone checks /api/tua before anyone has signed in.
        if user or path in {"/login", "/api/tua"} or path.startswith("/static/"):
            return await call_next(request)
        if "text/html" in request.headers.get("accept", ""):
            target = "/login"
            if request.method == "GET" and path != "/":
                target += "?" + urlencode({"next": path})
            return RedirectResponse(target, status_code=303)
        return JSONResponse({"error": "Sign in again."}, status_code=401)

    def login_page(
        request: Request,
        email: str = "",
        error: str = "",
        status: int = 200,
        next_path: str | None = None,
    ) -> HTMLResponse:
        return render(
            request,
            "login.html",
            status=status,
            email=email,
            error=error,
            next=auth.safe_next(next_path if next_path is not None else request.query_params.get("next")),
            has_users=db.user_count() > 0,
        )

    @app.get("/login")
    def login_form(request: Request):
        if request.state.user:
            return RedirectResponse(auth.safe_next(request.query_params.get("next")), status_code=303)
        return login_page(request)

    @app.post("/login")
    async def login_submit(request: Request):
        form = await posted(request)
        typed = str(form.get("email") or "")
        password = str(form.get("password") or "")
        email = auth.normalize_email(typed) or typed.strip().lower()[:200]
        now = int(time.time())
        db.purge_logins(now, auth.LOCK_SECONDS)
        next_path = str(form.get("next") or "")
        if db.login_failures(email, now - auth.LOCK_SECONDS) >= auth.MAX_FAILURES:
            db.add_event("warn", "login", f"Sign-in refused for {email}: too many wrong passwords.")
            return login_page(request, email, "Too many wrong passwords. Wait 15 minutes and try again.", 429, next_path)
        account = db.user_by_email(email)
        if not auth.check_login(password, account["password_hash"] if account else None):
            db.add_login_failure(email, now)
            return login_page(request, email, "That email and password do not match.", 400, next_path)
        db.clear_login_failures(email)
        session = auth.new_token()
        db.add_session(auth.token_hash(session), account["id"], now + auth.SESSION_SECONDS)
        db.add_event("info", "login", f"{account['email']} signed in.")
        response = RedirectResponse(auth.safe_next(str(form.get("next") or "")), status_code=303)
        response.set_cookie(
            auth.SESSION_COOKIE,
            session,
            max_age=auth.SESSION_SECONDS,
            httponly=True,
            samesite="lax",
            secure=secure_cookies,
            path="/",
        )
        response.delete_cookie("csrf", path="/")
        return response

    @app.post("/logout")
    async def logout(request: Request) -> RedirectResponse:
        await posted(request)
        token = request.cookies.get(auth.SESSION_COOKIE)
        if token:
            db.delete_session(auth.token_hash(token))
        response = RedirectResponse("/login", status_code=303)
        response.delete_cookie(auth.SESSION_COOKIE, path="/")
        return response

    @app.get("/health")
    def health() -> JSONResponse:
        return JSONResponse({"ok": True, "version": __version__, "devices": len(db.devices())})

    @app.get("/api/tua")
    def tua_identity() -> JSONResponse:
        """What the phone checks before it treats an address as this workbench."""
        response = JSONResponse(
            {"app": "tua", "name": phone_name(db.settings()), "version": __version__}
        )
        response.headers["X-TUA"] = "1"
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.get("/")
    def bench_page(request: Request) -> HTMLResponse:
        return render(request, "bench.html", bench=bench.snapshot())

    @app.get("/bench/status")
    def bench_status() -> JSONResponse:
        return JSONResponse(bench.snapshot())

    @app.post("/bench/setup")
    async def bench_setup(request: Request):
        form = await posted(request)
        try:
            host = connect_host(str(form.get("host") or "192.168.1.1"))
        except RutosError as exc:
            return redirect("/", str(exc))
        try:
            next_host = str(form.get("next_host") or "")
            if next_host.strip():
                next_host = connect_host(next_host)
        except RutosError as exc:
            return redirect("/", str(exc))
        bench.save_setup(
            host,
            str(form.get("username") or "admin"),
            next_host,
            bool(form.get("simulate")),
        )
        db.add_event("info", "workbench", "Workbench setup saved.")
        return redirect("/", "Workbench setup saved.")

    @app.post("/bench/run")
    async def bench_run(request: Request):
        form = await posted(request)
        action = str(form.get("action") or "install")
        slot = str(form.get("config") or "")
        if action == "install":
            if slot not in {"config1", "config2"}:
                return redirect("/", "Select Config 1 or Config 2.")
        elif action == "config":
            if slot not in {"config1", "config2"}:
                return redirect("/", "Select Config 1 or Config 2.")
            action = slot
        elif action not in {"login", "firmware", "config1", "config2"}:
            return redirect("/", "Choose sign in, firmware, or a config.")
        try:
            bench.start_job(
                action,
                str(form.get("current_password") or ""),
                slot,
                serial=str(form.get("device_serial") or ""),
                mac=str(form.get("device_mac") or ""),
            )
        except BenchBusy:
            return redirect("/", "The workbench is already working on this router.")
        except RutosError as exc:
            return redirect("/", str(exc))
        return redirect("/", "Job started.")

    @app.get("/rms")
    def rms_page(request: Request) -> HTMLResponse:
        folder = files_root(data)
        path = token_path(folder)
        ready = False
        try:
            read_access_token(folder)
            ready = True
        except RutosError:
            ready = False
        log_path = data / "configured-devices.txt"
        devices = read_devices(log_path)
        _number, next_q1, _known = name_for(log_path, "", prefix_for("config1"))
        _number, next_q2, _known = name_for(log_path, "", prefix_for("config2"))
        return render(
            request,
            "rms.html",
            token_path=str(path),
            token_ready=ready,
            company_id=db.setting("rms_company_id"),
            devices=devices,
            log_path=str(log_path),
            next_q1=next_q1,
            next_q2=next_q2,
        )

    @app.post("/rms")
    async def rms_save(request: Request):
        form = await posted(request)
        company = str(form.get("company_id") or "").strip()
        if company and not company.isdigit():
            return redirect("/rms", "The company id is the number from RMS.")
        db.set_settings({"rms_company_id": company})
        db.add_event("info", "rms", "RMS company id saved.")
        return redirect("/rms", "RMS company id saved.")

    @app.post("/rms/devices")
    async def rms_record_device(request: Request):
        """Append a router that already has a wireless name to the configured devices log."""
        form = await posted(request)
        serial = str(form.get("serial") or "").strip()
        if not serial:
            return redirect("/rms", "Enter the serial number from the router label.")
        try:
            mac = format_mac(str(form.get("mac") or ""))
        except RutosError as exc:
            return redirect("/rms", str(exc))
        slot = str(form.get("config") or "config1").strip()
        if slot not in {"config1", "config2"}:
            return redirect("/rms", "Choose Config 1 or Config 2.")
        log_path = data / "configured-devices.txt"
        prefix = prefix_for(slot)
        number, wifi_name, known = name_for(log_path, serial, prefix)
        if known:
            return redirect("/rms", f"{wifi_name} is already in the configured devices log.")
        remember_device(log_path, number, wifi_name, serial, mac)
        db.add_event("info", "rms", f"Recorded {wifi_name} in the configured devices log.")
        return redirect("/rms", f"Recorded {wifi_name}. The next one for this config is {prefix}{number + 1}.")

    @app.post("/backups")
    async def upload_backup(request: Request):
        form = await posted(request)
        upload = form.get("file")
        filename = getattr(upload, "filename", "") or ""
        content = await upload.read() if upload is not None and hasattr(upload, "read") else b""
        product = str(form.get("product_code") or "").strip()
        firmware = str(form.get("firmware") or "").strip()
        profile_name = str(form.get("profile_name") or "").strip()
        if not content:
            return redirect("/", "Choose a backup file.")
        if len(content) > 32 * 1024 * 1024:
            return redirect("/", "Backup files must be 32 MB or smaller.")
        if not product or not firmware:
            return redirect("/", "Product code and firmware version are required.")
        import hashlib

        digest = hashlib.sha256(content).hexdigest()
        stored = f"{digest[:16]}-{_safe_upload(filename)}"
        path = data / "backups" / stored
        path.write_bytes(content)
        path.chmod(0o600)
        db.insert_backup(
            {
                "device_id": None,
                "filename": _safe_upload(filename),
                "stored_name": stored,
                "sha256": digest,
                "product_code": product,
                "firmware": firmware,
                "kind": str(form.get("kind") or "device"),
                "size_bytes": len(content),
                "is_profile": 1 if profile_name else 0,
                "profile_name": profile_name,
                "note": "Uploaded from this browser.",
            }
        )
        db.add_event("info", "backup", f"Uploaded backup {profile_name or filename} for {product}.")
        return redirect("/", "Backup stored on this Pi.")

    @app.post("/backups/{backup_id}/profile")
    async def mark_profile(request: Request, backup_id: int) -> RedirectResponse:
        row = db.backup(backup_id)
        if not row:
            raise HTTPException(404, "Backup not found.")
        form = await posted(request)
        name = str(form.get("profile_name") or row.get("filename") or "Profile").strip()
        enabled = 1 if form.get("is_profile") else 0
        db.update_backup(backup_id, {"is_profile": enabled, "profile_name": name if enabled else row.get("profile_name") or ""})
        return redirect("/", "Backup updated.")

    @app.post("/backups/{backup_id}/delete")
    async def delete_backup(request: Request, backup_id: int) -> RedirectResponse:
        await posted(request)
        row = db.delete_backup(backup_id)
        if row:
            path = data / "backups" / row["stored_name"]
            if path.exists():
                path.unlink()
        return redirect("/", "Backup deleted.")

    @app.get("/backups/{backup_id}/download")
    def download_backup(backup_id: int) -> FileResponse:
        row = db.backup(backup_id)
        if not row:
            raise HTTPException(404, "Backup not found.")
        path = data / "backups" / row["stored_name"]
        if not path.exists():
            raise HTTPException(404, "Backup file is missing.")
        return FileResponse(path, filename=row["filename"], media_type="application/octet-stream")

    @app.get("/log")
    def log_page(request: Request) -> HTMLResponse:
        return render(request, "log.html", events=db.events(limit=200))

    async def http_error(request: Request, exc: Exception) -> HTMLResponse:
        status = getattr(exc, "status_code", 500)
        detail = getattr(exc, "detail", "Something went wrong.")
        if status == 404:
            if not hasattr(request.state, "csrf"):
                request.state.csrf = request.cookies.get("csrf") or ""
            return render(request, "error.html", status=404, message="That page is not on this Pi.")
        return HTMLResponse(str(detail), status_code=status)

    app.add_exception_handler(HTTPException, http_error)
    app.add_exception_handler(404, http_error)

    return app


def _annotated_backups(db: DB) -> list[dict]:
    return [dict(row) for row in db.backups()]


def _safe_upload(name: str) -> str:
    import re
    from pathlib import Path as P

    base = P(name).name or "backup.bin"
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "_", base).strip("._")
    return (cleaned or "backup.bin")[:80]
