"""Public website and APK distribution, kept outside the protected MCP app."""
from __future__ import annotations

import json
import logging
import os
import re
from datetime import datetime
from pathlib import Path
from urllib.parse import urlsplit

from starlette.applications import Starlette
from starlette.responses import FileResponse, JSONResponse, RedirectResponse, Response
from starlette.routing import Mount, Route
from starlette.staticfiles import StaticFiles

log = logging.getLogger("cmp.site")
SITE_DIR = Path(__file__).resolve().parent / "site"
APK_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.apk\Z")
NO_CACHE = {"Cache-Control": "no-store"}
PUBLIC_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "strict-origin-when-cross-origin",
    "Content-Security-Policy": (
        "default-src 'self'; script-src 'self'; style-src 'self'; "
        "img-src 'self'; connect-src 'self'; object-src 'none'; "
        "base-uri 'none'; frame-ancestors 'none'; form-action 'none'"
    ),
}


class ReleaseStore:
    def __init__(self, directory: Path, public_base_url: str):
        self.directory = directory.resolve()
        self.public_base_url = public_base_url.rstrip("/")

    def apk_path(self, name: str) -> Path | None:
        if not APK_NAME.fullmatch(name):
            return None
        path = (self.directory / name).resolve()
        if path.parent != self.directory or not path.is_file():
            return None
        return path

    def latest(self) -> dict:
        manifest = self.directory / "latest.json"
        if not manifest.exists():
            return {"available": False}
        # Only return the documented public fields, never arbitrary file contents.
        data = json.loads(manifest.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise ValueError("Release metadata must be an object")
        if data.get("available") is False:
            return {"available": False}
        code = data.get("versionCode")
        if data.get("available") is not True or type(code) is not int or code <= 0:
            raise ValueError("Invalid release versionCode")
        for field in ("versionName", "releaseNotes", "sha256", "publishedAt", "downloadUrl"):
            if not isinstance(data.get(field), str):
                raise ValueError("Invalid release field: " + field)
        if not data["versionName"] or len(data["versionName"]) > 80:
            raise ValueError("Invalid versionName")
        if not re.fullmatch(r"[a-f0-9]{64}", data["sha256"]):
            raise ValueError("Invalid SHA256")
        published = datetime.fromisoformat(data["publishedAt"].replace("Z", "+00:00"))
        if published.tzinfo is None:
            raise ValueError("Release timestamp needs a timezone")
        url = urlsplit(data["downloadUrl"])
        base = urlsplit(self.public_base_url)
        if (url.scheme, url.netloc) != (base.scheme, base.netloc) or url.query or url.fragment:
            raise ValueError("Download must use the configured public origin")
        name = url.path.removeprefix("/downloads/")
        if url.path != "/downloads/" + name or name == "controlmyphone-latest.apk":
            raise ValueError("Metadata must reference an immutable APK filename")
        path = self.apk_path(name)
        size = data.get("fileSize")
        if path is None or type(size) is not int or size <= 0 or path.stat().st_size != size:
            raise ValueError("Published APK is missing or incomplete")
        return {key: data[key] for key in (
            "available", "versionCode", "versionName", "downloadUrl", "releaseNotes",
            "sha256", "fileSize", "publishedAt",
        )}


class PublicSite:
    """Dispatch an explicit public allowlist; all other traffic retains its auth."""
    def __init__(self, protected_app, release_dir: Path | None = None, public_base_url: str | None = None):
        self.protected_app = protected_app
        self.releases = ReleaseStore(
            release_dir or Path(os.environ.get("APP_RELEASE_DIR", Path(__file__).resolve().parent / "releases")),
            public_base_url or os.environ.get("PUBLIC_BASE_URL", "https://control.example.invalid"),
        )
        self.public_app = Starlette(routes=[
            Route("/", self.homepage, methods=["GET", "HEAD"]),
            Route("/api/app/latest", self.latest_release, methods=["GET", "HEAD"]),
            Route("/downloads/{filename}", self.download, methods=["GET", "HEAD"]),
            Mount("/assets", app=StaticFiles(directory=SITE_DIR / "assets")),
        ])

    async def __call__(self, scope, receive, send):
        path = scope.get("path", "")
        is_public = path in {"/", "/api/app/latest", "/assets", "/downloads"} or path.startswith(("/assets/", "/downloads/"))
        if scope["type"] == "http" and is_public:
            async def send_public(message):
                if message["type"] == "http.response.start":
                    headers = list(message.get("headers", []))
                    headers.extend((key.lower().encode(), value.encode()) for key, value in PUBLIC_HEADERS.items())
                    message = {**message, "headers": headers}
                await send(message)
            await self.public_app(scope, receive, send_public)
        else:
            # Includes lifespan and WebSocket scopes: preserve the MCP app lifecycle.
            await self.protected_app(scope, receive, send)

    async def homepage(self, _request):
        return FileResponse(SITE_DIR / "index.html", headers=NO_CACHE)

    async def latest_release(self, _request):
        try:
            return JSONResponse(self.releases.latest(), headers=NO_CACHE)
        except (ValueError, OSError, TypeError):
            log.exception("Cannot read published APK metadata")
            return JSONResponse({"available": False, "error": "release_metadata_unavailable"}, status_code=503, headers=NO_CACHE)

    async def download(self, request):
        name = request.path_params["filename"]
        if name == "controlmyphone-latest.apk":
            try:
                latest = self.releases.latest()
            except (ValueError, OSError, TypeError):
                return Response("Release temporarily unavailable", status_code=503, headers=NO_CACHE)
            if latest["available"]:
                return RedirectResponse(latest["downloadUrl"], status_code=307, headers=NO_CACHE)
        else:
            path = self.releases.apk_path(name)
            if path is not None:
                return FileResponse(path, media_type="application/vnd.android.package-archive", filename=name,
                                    headers={"Cache-Control": "public, max-age=31536000, immutable"})
        return Response("APK not found", status_code=404, headers=NO_CACHE)
