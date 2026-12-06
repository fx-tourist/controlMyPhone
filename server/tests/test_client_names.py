import asyncio
import json
import unittest
from pathlib import Path
import secrets
import tempfile

from starlette.websockets import WebSocketDisconnect

from server import DeviceManager, normalize_client_name
from device_auth import DeviceIdentityStore
from mcp.server.mcpserver.exceptions import ToolError
from unittest.mock import patch


class Socket:
    def __init__(self, device_id, name=None, gate=None, identity=None):
        self.incoming = asyncio.Queue()
        self.outgoing = asyncio.Queue()
        self.closed = None
        self.gate = gate
        auth = {"type": "auth", "deviceId": device_id, "password": "never-retain-this"}
        auth.update(identity or {})
        if name is not None:
            auth["clientName"] = name
        self.incoming.put_nowait(json.dumps(auth))

    async def accept(self):
        pass

    async def receive_text(self):
        value = await self.incoming.get()
        if isinstance(value, Exception):
            raise value
        return value

    async def send_text(self, value):
        if self.gate:
            await self.gate.wait()
        self.outgoing.put_nowait(json.loads(value))

    async def close(self, code=1000, reason=""):
        self.closed = code
        self.incoming.put_nowait(WebSocketDisconnect(code=code, reason=reason))

    async def response(self):
        return await asyncio.wait_for(self.outgoing.get(), timeout=2)


class ClientNamesTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.manager = DeviceManager(DeviceIdentityStore(Path(self.temp.name) / "auth.sqlite3"))
        self.tokens = {}
        self.tasks = []

    async def asyncTearDown(self):
        for task in self.tasks:
            task.cancel()
        await asyncio.gather(*self.tasks, return_exceptions=True)
        self.temp.cleanup()

    def start(self, device_id, name=None, gate=None):
        if device_id not in self.tokens:
            self.tokens[device_id] = secrets.token_hex(32)
            code = self.manager.identities.issue_code(device_id)["pairingCode"]
        else:
            code = None
        identity = {"appVersionCode": 33, "deviceToken": self.tokens[device_id], "pairingCode": code}
        ws = Socket(device_id, name, gate, identity)
        task = asyncio.create_task(self.manager.handle(ws))
        self.tasks.append(task)
        return ws, task

    async def test_paired_client_without_name_uses_id_and_password_not_retained(self):
        ws, _ = self.start("legacy-device")
        response = await ws.response()
        self.assertTrue(response["success"])
        self.assertEqual(response["clientName"], "未命名客户端")
        self.assertEqual(self.manager.public_list()[0]["clientName"], "未命名客户端")
        self.assertNotIn("password", self.manager.devices["legacy-device"].info)

    async def test_case_and_fullwidth_collision_then_name_released(self):
        first, first_task = self.start("first", "  ＭｙＰｈｏｎｅ  ")
        self.assertEqual((await first.response())["clientName"], "MyPhone")
        second, rejected = self.start("second", "myphone")
        response = await second.response()
        await rejected
        self.assertFalse(response["success"])
        self.assertEqual(response["reasonCode"], "CLIENT_NAME_TAKEN")
        self.assertIn("修改名称", response["message"])
        self.assertEqual(second.closed, 4003)
        self.assertIs(self.manager.devices["first"].ws, first)
        await first.close()
        await first_task
        third, _ = self.start("third", "MYPHONE")
        self.assertEqual((await third.response())["reasonCode"], "CLIENT_NAME_TAKEN")
        owner, _ = self.start("first", "MYPHONE")
        self.assertTrue((await owner.response())["success"])

    async def test_same_id_reconnect_survives_old_finally_and_conflict_keeps_old(self):
        old, old_task = self.start("same-id", "Alpha")
        await old.response()
        new, _ = self.start("same-id", "Alpha")
        self.assertTrue((await new.response())["success"])
        await old_task
        self.assertEqual(old.closed, 4002)
        self.assertIs(self.manager.devices["same-id"].ws, new)
        other, _ = self.start("other-id", "Beta")
        await other.response()
        rejected, rejected_task = self.start("same-id", "Beta")
        self.assertEqual((await rejected.response())["reasonCode"], "CLIENT_NAME_TAKEN")
        await rejected_task
        self.assertIs(self.manager.devices["same-id"].ws, new)
        self.assertIsNone(new.closed)

    async def test_concurrent_registration_reserves_name_before_auth_send(self):
        gate = asyncio.Event()
        first, _ = self.start("first", "Shared", gate)
        # Yield until registration reaches the suspended auth send.
        for _ in range(10):
            if "first" in self.manager.devices:
                break
            await asyncio.sleep(0)
        self.assertIn("first", self.manager.devices)
        second, task = self.start("second", "shared")
        self.assertEqual((await second.response())["reasonCode"], "CLIENT_NAME_TAKEN")
        await task
        gate.set()
        self.assertTrue((await first.response())["success"])

    async def test_invalid_names_rejected_without_reservation(self):
        for value in ["", " " * 5, "a" * 41, "phone\u200b", "phone\x00", "\ud800", 123, ["phone"]]:
            with self.subTest(name=repr(value)):
                ws, task = self.start("invalid", value)
                response = await ws.response()
                await task
                self.assertEqual(response["reasonCode"], "INVALID_CLIENT_NAME")
                self.assertNotIn("invalid", self.manager.devices)
        self.assertEqual(normalize_client_name("📱" * 40, "id"), "📱" * 40)

    async def test_outdated_records_are_bounded_expire_and_never_shadow_verified_id(self):
        real, _ = self.start("real", "真实设备")
        await real.response()
        old = Socket("real")
        await self.manager.handle(old)
        self.assertIs(self.manager.devices["real"].ws, real)
        self.assertNotIn("real", self.manager.outdated)
        for index in range(130):
            await self.manager.handle(Socket(f"old-{index}"))
        self.assertEqual(len(self.manager.outdated), 128)
        self.assertIs(self.manager.pick(None).ws, real)
        with self.assertRaises(ToolError) as error:
            self.manager.pick("old-129")
        self.assertIn("https://control.example.invalid/", str(error.exception))
        with patch("server.time.monotonic", return_value=10**20):
            self.assertEqual(self.manager._outdated_list(), [])


if __name__ == "__main__":
    unittest.main()
