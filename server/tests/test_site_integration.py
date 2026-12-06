"""Integration checks using isolated test devices and temporary databases."""
import json
import unittest
from pathlib import Path
import secrets
import tempfile

from starlette.testclient import TestClient

import server
from device_auth import DeviceIdentityStore


class RouteIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.previous_devices = server.manager.devices
        self.previous_store = server.manager.identities
        self.previous_outdated = server.manager.outdated
        self.temp = tempfile.TemporaryDirectory()
        server.manager.identities = DeviceIdentityStore(Path(self.temp.name) / "auth.sqlite3")
        server.manager.devices = {}
        server.manager.outdated = {}

    def tearDown(self):
        server.manager.devices = self.previous_devices
        server.manager.identities = self.previous_store
        server.manager.outdated = self.previous_outdated
        self.temp.cleanup()

    def test_public_site_protected_mcp_and_named_websocket_coexist(self):
        with TestClient(server.create_app()) as client:
            self.assertEqual(client.get("/").status_code, 200)
            self.assertEqual(client.get("/api/app/latest").status_code, 200)
            self.assertEqual(client.get("/health").status_code, 401)
            body = {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}}
            self.assertEqual(client.post("/mcp", json=body).status_code, 401)
            headers = {"Authorization": "Bearer " + server.MCP_TOKEN,
                       "Accept": "application/json, text/event-stream"}
            result = client.post("/mcp", json=body, headers=headers)
            self.assertEqual(result.status_code, 200)
            self.assertIn("request_device_authorization", {tool["name"] for tool in result.json()["result"]["tools"]})
            with client.websocket_connect("/ws/device") as first:
                code = server.manager.identities.issue_code("integration-first")["pairingCode"]
                first.send_json({"type": "auth", "deviceId": "integration-first", "clientName": "测试手机",
                                 "appVersionCode": 33, "deviceToken": secrets.token_hex(32), "pairingCode": code})
                self.assertTrue(first.receive_json()["success"])
                with client.websocket_connect("/ws/device") as second:
                    second_code = server.manager.identities.issue_code("integration-second")["pairingCode"]
                    second.send_json({"type": "auth", "deviceId": "integration-second", "clientName": "测试手机", "appVersionCode": 33,
                                      "deviceToken": secrets.token_hex(32), "pairingCode": second_code})
                    self.assertEqual(second.receive_json()["reasonCode"], "CLIENT_NAME_TAKEN")
                first.send_json({"type": "ping"})
                self.assertEqual(first.receive_json()["type"], "pong")
                health = client.get("/health", headers=headers).json()
                self.assertEqual(health["devices"][0]["clientName"], "测试手机")
                self.assertNotIn("password", json.dumps(health))
                self.assertNotIn("deviceId", json.dumps(health))
            self.assertEqual(client.get("/health", headers=headers).json()["devices"], [])


if __name__ == "__main__":
    unittest.main()
