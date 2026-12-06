"""Real HTTP + WebSocket contract tests against an isolated server and fake phone."""
import asyncio
import base64
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.request

import websockets
import fake_device


class CurrentMCPTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.admin, self.password = secrets.token_hex(32), secrets.token_hex(24)
        self.secret_values = [self.admin, self.password]
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        self.base, self.ws_url = f"http://127.0.0.1:{port}", f"ws://127.0.0.1:{port}/ws/device"
        env = {**os.environ, "HOST": "127.0.0.1", "PORT": str(port), "MCP_TOKEN": self.admin,
               "DEVICE_AUTH_DB": str(self.root / "auth.sqlite3"), "MIN_APP_VERSION_CODE": "33",
               "APP_RELEASE_DIR": str(self.root / "releases"), "CMD_TIMEOUT": "2", "RECONNECT_WAIT": "0.01"}
        self.log_path = self.root / "server.log"
        self.log_file = self.log_path.open("wb")
        self.process = subprocess.Popen([sys.executable, str(Path(__file__).resolve().parents[1] / "server.py")],
                                        env=env, stdout=self.log_file, stderr=self.log_file)
        self.sockets, self.workers, self.sequence = [], [], 0
        deadline = time.monotonic() + 15
        while True:
            try:
                if (await self.http("/health"))[0] == 200:
                    break
            except OSError:
                pass
            if time.monotonic() > deadline:
                self.process.terminate()
                raise RuntimeError("Isolated server startup failed")
            await asyncio.sleep(.1)

    async def asyncTearDown(self):
        for ws in self.sockets:
            await ws.close()
        for worker in self.workers:
            worker.cancel()
        await asyncio.gather(*self.workers, return_exceptions=True)
        self.process.terminate()
        try:
            await asyncio.to_thread(self.process.wait, timeout=5)
        except subprocess.TimeoutExpired:
            self.process.kill()
            await asyncio.to_thread(self.process.wait)
        self.log_file.close()
        logs = self.log_path.read_text(encoding="utf-8", errors="replace")
        for secret in self.secret_values:
            self.assertNotIn(secret, logs, "Credentials appeared in server logs")
        self.temp.cleanup()

    async def http(self, path, body=None, authenticated=True):
        headers = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json"}
        if authenticated:
            headers["Authorization"] = "Bearer " + self.admin
        def request():
            req = urllib.request.Request(self.base + path, headers=headers,
                                         data=None if body is None else json.dumps(body).encode())
            try:
                with urllib.request.urlopen(req, timeout=15) as response:
                    return response.status, json.load(response)
            except urllib.error.HTTPError as error:
                return error.code, json.load(error)
        return await asyncio.to_thread(request)

    async def rpc(self, method, params):
        self.sequence += 1
        status, body = await self.http("/mcp", {"jsonrpc": "2.0", "id": self.sequence, "method": method, "params": params})
        self.assertEqual(status, 200)
        self.assertNotIn("error", body)
        return body["result"]

    async def tool(self, name, arguments, allow_error=False):
        result = await self.rpc("tools/call", {"name": name, "arguments": arguments})
        if not allow_error:
            self.assertFalse(result.get("isError"), str(result)[:400])
        return result

    async def data(self, name, arguments):
        result = await self.tool(name, arguments)
        return json.loads(next(part["text"] for part in result["content"] if part["type"] == "text"))

    async def phone(self, ws):
        async for raw in ws:
            message = json.loads(raw)
            if message.get("type") != "command":
                continue
            command_id, params = message["commandId"], message.get("params") or {}
            await ws.send(json.dumps({"type": "ack", "commandId": command_id}))
            response = {"type": "response", "commandId": command_id, "success": True, "message": "ok"}
            try:
                if params.get("password") != self.password:
                    raise fake_device.Reject("设备密码不匹配")
                action = message["action"]
                if action == "shell_command":
                    # Only test-owned commands on loopback, in a private temp dir.
                    process = await asyncio.create_subprocess_exec("/bin/sh", "-c", params["command"], cwd=self.root,
                        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
                    communication = asyncio.create_task(process.communicate())
                    timed_out = False
                    try:
                        stdout, stderr = await asyncio.wait_for(asyncio.shield(communication), timeout=min(5, params.get("timeoutMs", 10000) / 1000))
                    except asyncio.TimeoutError:
                        timed_out = True
                        process.kill()
                        stdout, stderr = await communication
                    response["success"] = not timed_out and process.returncode == 0
                    response["message"] = "Shell 执行超时，已终止进程" if timed_out else "Shell completed"
                    response["data"] = {"exitCode": -1 if timed_out else process.returncode,
                                        "stdout": stdout.decode(), "stderr": stderr.decode(), "timedOut": timed_out}
                elif action == "close_app":
                    response["message"] = "已成功强行关闭应用"
                elif action == "get_ui_tree" and hasattr(self, "ui_payload"):
                    response["data"] = self.ui_payload
                else:
                    response["data"] = fake_device.reply(action, params)
            except fake_device.Reject as exc:
                response.update(success=False, message=str(exc))
            await ws.send(json.dumps(response, ensure_ascii=False))

    async def pair(self, device_id="test-phone", client_name="测试手机"):
        token = secrets.token_hex(32)
        status, code = await self.http("/api/devices/pairing-code", {"deviceId": device_id})
        self.assertEqual(status, 200)
        self.secret_values += [token, code["pairingCode"], code["pairingCode"].replace("-", "")]
        ws = await websockets.connect(self.ws_url)
        self.sockets.append(ws)
        await ws.send(json.dumps({"type": "auth", "deviceId": device_id, "clientName": client_name,
            "appVersionCode": 33, "appVersionName": "2.1.33-test", "deviceToken": token,
            "pairingCode": code["pairingCode"], "password": self.password}))
        response = json.loads(await ws.recv())
        self.assertTrue(response["success"])
        self.assertTrue(response["identityVerified"])
        self.workers.append(asyncio.create_task(self.phone(ws)))
        return device_id, token

    async def rejected_auth(self, payload):
        async with websockets.connect(self.ws_url) as ws:
            await ws.send(json.dumps({"type": "auth", **payload}))
            return json.loads(await ws.recv())

    async def test_final_tool_names_and_exact_input_schemas(self):
        result = await self.rpc("tools/list", {})
        actual = {tool["name"]: tool["inputSchema"] for tool in result["tools"]}
        expected = json.loads((Path(__file__).resolve().parents[1] / "tool_contract.json").read_text())["tools"]
        self.assertEqual(actual, expected)
        self.assertFalse({"get_ui_tree", "find_node", "click_node", "create_pairing_code"} & actual.keys())
        self.assertNotIn("device_id", json.dumps(actual))
        self.assertIn("client_name", actual["shell_command"]["properties"])
        for name, schema in actual.items():
            if name not in {"list_devices", "request_device_authorization", "get_device_authorization"}:
                self.assertIn("password", schema.get("required", []), name)
        self.assertEqual((await self.http("/mcp", {}, authenticated=False))[0], 401)
        self.assertEqual((await self.http("/api/devices/pairing-code", {"deviceId": "new"}, authenticated=False))[0], 401)
        status, code = await self.http("/api/devices/pairing-code", {"deviceId": "http-pair"})
        self.assertEqual(status, 200)
        self.secret_values.append(code["pairingCode"])

    async def test_old_app_agent_error_and_unpaired_cannot_take_over(self):
        response = await self.rejected_auth({"deviceId": "old-phone", "clientName": "旧手机"})
        self.assertEqual(response["reasonCode"], "APP_VERSION_TOO_OLD")
        devices = await self.data("list_devices", {})
        self.assertTrue(devices[0]["needsUpdate"])
        self.assertFalse(devices[0]["authenticated"])
        for target in ({"client_name": "旧手机"}, {}):
            result = await self.tool("get_installed_apps", {"password": self.password, **target}, allow_error=True)
            self.assertTrue(result["isError"])
            self.assertIn("https://control.example.invalid/", str(result))
            self.assertIn("版本过低", str(result))
        device_id, _ = await self.pair()
        for extra, expected in [({}, "DEVICE_TOKEN_REQUIRED"), ({"deviceToken": "0" * 64}, "DEVICE_TOKEN_INVALID")]:
            response = await self.rejected_auth({"deviceId": device_id, "clientName": "冒用者", "appVersionCode": 33, **extra})
            self.assertEqual(response["reasonCode"], expected)
        await self.rejected_auth({"deviceId": device_id})
        real = next(item for item in await self.data("list_devices", {}) if item["clientName"] == "测试手机")
        self.assertTrue(real["authenticated"])
        self.assertNotIn("needsUpdate", real)
        self.assertIn("com.tencent.mm", str(await self.data("get_installed_apps", {"password": self.password, "client_name": "测试手机"})))
        _, health = await self.http("/health")
        for field in ("deviceToken", "pairingCode", self.password):
            self.assertNotIn(field, json.dumps(health))
        for secret in self.secret_values:
            self.assertNotIn(secret, json.dumps(health))

    async def test_ui_normalization_and_duplicate_diff_over_real_mcp_and_ws(self):
        await self.pair()
        args = {"password": self.password, "client_name": "测试手机"}
        leaf = {"className": "TextView", "id": "test:id/label", "text": "内层",
                "bounds": "[10,10][100,50]"}
        outer = {**leaf, "text": "外层", "children": [leaf]}
        self.ui_payload = {"packageName": "test.ui", "screen": [200,200], "root": {
            "className": "FrameLayout", "bounds": "[0,0][200,200]", "children": [
                {"className": "LinearLayout", "children": [outer, {"className": "View"}]},
                {"className": "ImageView"}]}}
        first = await self.data("diff_tree", {**args, "full": True})
        self.assertEqual(first["fullUiTree"]["text"], "外层")
        self.assertEqual(first["fullUiTree"]["children"][0]["text"], "内层")
        leaf["enabled"] = False
        second = await self.data("diff_tree", {**args, "full": True})
        self.assertIs(second["fullUiTree"]["children"][0]["enabled"], False)
        change = second["diff"]
        self.assertEqual(change["nodesBefore"], 2)
        self.assertEqual(change["nodesAfter"], 2)
        self.assertEqual(change["changedCount"], 1)
        self.assertIs(change["changed"][0]["after"]["enabled"], False)
        third = await self.data("diff_tree", args)
        self.assertTrue(third["diff"]["noChange"])

    async def test_current_ui_shell_and_task_tools(self):
        device_id, _ = await self.pair()
        args = {"password": self.password, "client_name": "测试手机"}
        tree = await self.data("diff_tree", {**args, "full": True})
        self.assertIn("fullUiTree", tree)
        self.assertEqual(tree["packageName"], "com.tencent.mm")
        await self.tool("wait_for", {**args, "text": "工作群"})
        calls = [
            ("tap", {"text": "工作群", "diffParts": "none"}),
            ("swipe_direction", {"direction": "up", "diffParts": "none"}),
            ("swipe_coordinates", {"startX": 100, "startY": 200, "endX": 100, "endY": 300, "diffParts": "none"}),
            ("scroll_action", {"targetText": "工作群", "timeoutSeconds": .1, "diffParts": "none"}),
            ("input_text", {"text": "输入测试", "targetId": "_Q0", "diffParts": "none"}),
            ("type_into", {"text": "新内容", "bounds": "[100,940][800,1010]", "diffParts": "none"}),
            ("press_key", {"key": "home", "diffParts": "none"}),
            ("open_app", {"packageName": "com.tencent.mm"}),
            ("close_app", {"packageName": "com.tencent.mm", "diffParts": "none"}),
            ("show_prompt", {"message": "联调测试"}), ("get_installed_apps", {})]
        for name, parameters in calls:
            await self.tool(name, {**args, **parameters})
        for name, extra in [("take_screenshot", {}), ("grid_action", {"action": "show"})]:
            result = await self.tool(name, {**args, **extra})
            self.assertTrue(any(part["type"] == "image" for part in result["content"]))
        self.assertEqual((await self.data("shell_command", {**args, "command": "printf '你好'"}))["stdout"], "你好")
        await self.data("run_task", {**args, "command": "echo job", "taskName": "job"})
        self.assertIn("job", str(await self.data("get_task_list", args)))
        self.assertEqual((await self.data("get_task", {**args, "taskName": "job", "waitTimeoutMs": 100}))["status"], "COMPLETED")
        await self.data("run_task", {**args, "command": "echo job", "taskName": "kill-job"})
        await self.data("kill_task", {**args, "taskName": "kill-job"})
        self.assertTrue((await self.tool("shell_command", {**args, "password": "wrong", "command": "echo denied"}, allow_error=True))["isError"])

    async def test_shell_nonzero_and_timeout_keep_partial_output(self):
        device_id, _ = await self.pair()
        args = {"password": self.password, "client_name": "测试手机"}
        failed = await self.data("shell_command", {**args, "command": "printf partial; printf reason >&2; exit 7"})
        self.assertFalse(failed["ok"])
        self.assertEqual(failed["exitCode"], 7)
        self.assertEqual(failed["stdout"], "partial")
        self.assertEqual(failed["stderr"], "reason")
        timed = await self.data("shell_command", {**args, "command": "printf before; printf timeout-reason >&2; exec sleep 2", "timeoutMs": 100})
        self.assertFalse(timed["ok"])
        self.assertTrue(timed["timedOut"])
        self.assertEqual(timed["exitCode"], -1)
        self.assertEqual(timed["stdout"], "before")
        self.assertEqual(timed["stderr"], "timeout-reason")
        self.assertIn("超时", timed["message"])

    async def test_offline_owned_name_cannot_be_claimed_or_redirect_password(self):
        from device_auth import canonical_device_id
        device_id, _ = await self.pair()
        await self.sockets[0].close()
        await asyncio.sleep(.05)
        token = secrets.token_hex(32)
        rejected = await self.rejected_auth({"deviceId": canonical_device_id(token), "deviceToken": token,
                                             "clientName": "测试手机", "appVersionCode": 35})
        self.assertEqual(rejected["reasonCode"], "CLIENT_NAME_TAKEN")
        result = await self.tool("shell_command", {"client_name": "测试手机", "password": self.password,
                                                   "command": "printf secret"}, allow_error=True)
        self.assertTrue(result["isError"])
        self.assertIn("测试手机", str(result))
        self.assertNotIn(device_id, str(result))

    async def test_cached_id_selector_is_rejected_instead_of_selecting_another_client(self):
        await self.pair()
        status, result = await self.http("/mcp", {"jsonrpc": "2.0", "id": 500, "method": "tools/call", "params": {
            "name": "shell_command", "arguments": {"device_id": "some-other-offline-client", "password": self.password,
                                                       "command": "printf must-not-run"}}})
        self.assertEqual(status, 200)
        self.assertEqual(result["error"]["code"], -32602)
        self.assertIn("client_name", result["error"]["message"])

    async def test_new_owner_popup_approval_is_required_and_remembered(self):
        from device_auth import canonical_device_id
        token = secrets.token_hex(32)
        device_id = canonical_device_id(token)
        self.secret_values.append(token)
        fake_token = secrets.token_hex(32)
        rejected = await self.rejected_auth({"deviceId": device_id, "deviceToken": fake_token, "appVersionCode": 34})
        self.assertEqual(rejected["reasonCode"], "DEVICE_ID_MIGRATION_REQUIRED")
        ws = await websockets.connect(self.ws_url)
        self.sockets.append(ws)
        await ws.send(json.dumps({"type": "auth", "deviceId": device_id, "clientName": "授权测试手机", "deviceToken": token, "appVersionCode": 34}))
        self.assertEqual(json.loads(await ws.recv())["type"], "authorization_pending")
        waiting = await self.data("list_devices", {})
        self.assertTrue(waiting[0]["authorizationPending"])
        self.assertNotIn("deviceId", str(waiting))
        self.assertFalse(waiting[0]["authenticated"])
        args = {"password": self.password, "client_name": "授权测试手机"}
        gated = await self.tool("get_installed_apps", args, allow_error=True)
        self.assertTrue(gated["isError"])
        request = json.loads(await ws.recv())
        self.assertEqual(request["type"], "authorization_request")
        self.assertIn(request["verificationCode"], str(gated))
        self.assertNotIn(self.password, str(request))
        again = await self.data("request_device_authorization", {"client_name": "授权测试手机"})
        self.assertEqual(again["requestId"], request["requestId"])
        self.assertEqual((await self.data("get_device_authorization", {"request_id": request["requestId"]}))["status"], "pending")
        await ws.send(json.dumps({"type": "authorization_response", "requestId": request["requestId"],
                                 "verificationCode": request["verificationCode"], "approved": True}))
        auth = json.loads(await ws.recv())
        self.assertTrue(auth["identityVerified"])
        self.workers.append(asyncio.create_task(self.phone(ws)))
        self.assertEqual((await self.data("get_device_authorization", {"request_id": request["requestId"]}))["status"], "approved")
        await self.data("get_installed_apps", args)
        reconnect = await websockets.connect(self.ws_url)
        self.sockets.append(reconnect)
        await reconnect.send(json.dumps({"type": "auth", "deviceId": device_id, "clientName": "授权测试手机", "deviceToken": token, "appVersionCode": 34}))
        self.assertTrue(json.loads(await reconnect.recv())["identityVerified"])

    @unittest.skipIf(os.name == "nt", "POSIX integration runs on Linux staging")
    async def test_literal_file_paths_round_trip_without_command_injection(self):
        device_id, _ = await self.pair()
        args = {"password": self.password, "client_name": "测试手机"}
        for filename, content in [("中文 空格/O'Brien ; touch INJECTED ; echo '.txt", "你好，文件"),
                                  ("空内容.txt", ""), ("多块 binary.bin", base64.b64encode(bytes(range(256)) * 300).decode())]:
            path, binary = str(self.root / filename), filename.endswith(".bin")
            await self.data("push_file", {**args, "remotePath": path, "content": content, "isBase64": binary})
            pulled = await self.data("pull_file", {**args, "remotePath": path, "asBase64": binary})
            self.assertEqual(pulled["content"], content)
            self.assertEqual(Path(path).read_bytes(), base64.b64decode(content) if binary else content.encode())
        self.assertFalse((self.root / "INJECTED").exists())
