import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from starlette.applications import Starlette
from starlette.responses import JSONResponse
from starlette.routing import Route
from starlette.testclient import TestClient

from public_site import PublicSite
from publish_release import publish


class PublicSiteTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.releases = self.root / "releases"

        async def protected(_request):
            return JSONResponse({"error": "unauthorized"}, status_code=401)

        self.app = PublicSite(Starlette(routes=[Route("/{path:path}", protected, methods=["GET", "POST"])]),
                              release_dir=self.releases)
        self.client = TestClient(self.app)

    def tearDown(self):
        self.client.close()
        self.temp.cleanup()

    def make_apk(self, name="test.apk", content=b"verified test fixture"):
        path = self.root / name
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"test manifest")
            archive.writestr("classes.dex", content)
        return path

    def publish(self, apk=None, code=27):
        apk = apk or self.make_apk()
        sha = hashlib.sha256(apk.read_bytes()).hexdigest()
        return publish(apk, self.releases, code, f"2.1.{code}", "开发版\n更新检查与客户端名称", expected_sha256=sha)

    def test_public_routes_do_not_expose_protected_api(self):
        home = self.client.get("/")
        self.assertEqual(home.status_code, 200)
        self.assertIn("ControlMyPhone", home.text)
        self.assertIn("YOUR_MCP_TOKEN", home.text)
        self.assertIn("frame-ancestors 'none'", home.headers["content-security-policy"])
        for path in ("/assets/site.css", "/assets/site.js", "/assets/icon.svg"):
            self.assertEqual(self.client.get(path).status_code, 200)
        for path in ("/mcp", "/health", "/api/app/latest/private", "/server.py"):
            self.assertEqual(self.client.get(path).status_code, 401, path)
        for path in ("/assets/server.py", "/downloads/latest.json", "/downloads/server.py"):
            self.assertEqual(self.client.get(path).status_code, 404, path)
        self.assertEqual(self.client.post("/api/app/latest").status_code, 405)
        self.assertEqual(self.client.head("/").content, b"")

    def test_no_apk_is_honestly_unavailable(self):
        response = self.client.get("/api/app/latest")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), {"available": False})
        self.assertEqual(response.headers["cache-control"], "no-store")
        self.assertEqual(self.client.get("/downloads/controlmyphone-latest.apk").status_code, 404)

    def test_published_release_download_hash_range_and_head(self):
        apk = self.make_apk()
        metadata = self.publish(apk)
        response = self.client.get("/api/app/latest")
        self.assertEqual(response.json(), metadata)
        download = self.client.get(metadata["downloadUrl"])
        self.assertEqual(download.content, apk.read_bytes())
        self.assertEqual(hashlib.sha256(download.content).hexdigest(), metadata["sha256"])
        self.assertEqual(download.headers["content-type"], "application/vnd.android.package-archive")
        self.assertIn("attachment", download.headers["content-disposition"])
        alias = self.client.get("/downloads/controlmyphone-latest.apk", follow_redirects=False)
        self.assertEqual(alias.status_code, 307)
        self.assertEqual(alias.headers["location"], metadata["downloadUrl"])
        self.assertEqual(alias.headers["cache-control"], "no-store")
        head = self.client.head(metadata["downloadUrl"])
        self.assertEqual(int(head.headers["content-length"]), metadata["fileSize"])
        self.assertEqual(head.content, b"")
        partial = self.client.get(metadata["downloadUrl"], headers={"Range": "bytes=0-9"})
        self.assertEqual(partial.status_code, 206)
        self.assertEqual(partial.content, apk.read_bytes()[:10])

    def test_bad_or_missing_published_file_fails_closed(self):
        metadata = self.publish()
        path = self.releases / "latest.json"
        metadata["downloadUrl"] = "https://example.com/not-our-release.apk"
        path.write_text(json.dumps(metadata))
        with self.assertLogs("cmp.site", level="ERROR"):
            response = self.client.get("/api/app/latest")
        self.assertEqual(response.status_code, 503)
        self.assertFalse(response.json()["available"])
        metadata["downloadUrl"] = "https://control.example.invalid/downloads/absent.apk"
        path.write_text(json.dumps(metadata))
        with self.assertLogs("cmp.site", level="ERROR"):
            self.assertEqual(self.client.get("/api/app/latest").status_code, 503)

    def test_publisher_rejects_tampering_downgrade_and_same_version_replacement(self):
        apk = self.make_apk()
        with self.assertRaisesRegex(ValueError, "SHA256"):
            publish(apk, self.releases, 27, "2.1.27", "", expected_sha256="0" * 64)
        self.assertFalse((self.releases / "latest.json").exists())
        original = self.publish(apk)
        self.assertEqual(self.publish(apk), original)
        before = (self.releases / "latest.json").read_bytes()
        with self.assertRaisesRegex(ValueError, "older"):
            self.publish(apk, code=26)
        different = self.make_apk("other.apk", b"different artifact")
        with self.assertRaisesRegex(ValueError, "versionCode"):
            self.publish(different)
        self.assertEqual((self.releases / "latest.json").read_bytes(), before)
        self.assertFalse(list(self.releases.glob("*.tmp")))
        self.assertFalse(list(self.releases.glob("*.part")))

    def test_download_rejects_symlink_outside_release_directory(self):
        self.releases.mkdir()
        outside = self.make_apk()
        try:
            (self.releases / "outside.apk").symlink_to(outside)
        except OSError:
            self.skipTest("Symlinks unavailable on this host")
        self.assertEqual(self.client.get("/downloads/outside.apk").status_code, 404)


if __name__ == "__main__":
    unittest.main()
