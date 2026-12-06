"""Read-only smoke check for an explicitly configured MCP deployment.

Set MCP_TOKEN and DEVICE_KEY; optional CLIENT_NAME / MCP_URL / SHOT.
Use --contract-only to verify only tools/list, without contacting any phone.
"""
import argparse
import base64
import json
import os
from pathlib import Path
import urllib.request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--contract-only", action="store_true")
    args = parser.parse_args()
    token = os.environ.get("MCP_TOKEN")
    if not token:
        parser.error("MCP_TOKEN is required")
    url = os.environ.get("MCP_URL")
    if not url:
        parser.error("MCP_URL is required; specify your own deployment explicitly")
    sequence = 0

    def rpc(method, params):
        nonlocal sequence
        sequence += 1
        body = {"jsonrpc": "2.0", "id": sequence, "method": method, "params": params}
        request = urllib.request.Request(url, data=json.dumps(body).encode(), headers={
            "Authorization": "Bearer " + token, "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream"})
        with urllib.request.urlopen(request, timeout=45) as response:
            result = json.load(response)
        if "error" in result:
            raise RuntimeError(result["error"].get("message", "MCP request failed"))
        return result["result"]

    expected = json.loads((Path(__file__).resolve().parents[1] / "tool_contract.json").read_text(encoding="utf-8"))["tools"]
    tools = rpc("tools/list", {})["tools"]
    actual = {tool["name"]: tool["inputSchema"] for tool in tools}
    if actual != expected:
        raise RuntimeError("Deployed tool names or schemas differ from tool_contract.json")
    print("PASS deployed tool names and schemas:", len(tools))
    if args.contract_only:
        return
    password = os.environ.get("DEVICE_KEY")
    if not password:
        parser.error("DEVICE_KEY is required for read-only phone checks")

    def call(name, arguments):
        result = rpc("tools/call", {"name": name, "arguments": arguments})
        if result.get("isError"):
            raise RuntimeError(" ".join(part.get("text", "") for part in result.get("content", [])))
        return result

    def data(name, arguments):
        result = call(name, arguments)
        return json.loads(next(part["text"] for part in result["content"] if part["type"] == "text"))

    devices = data("list_devices", {})
    client_name = os.environ.get("CLIENT_NAME")
    available = [device for device in devices if device.get("online") and device.get("authenticated")]
    if not client_name:
        if len(available) != 1:
            raise RuntimeError("Set CLIENT_NAME explicitly; exactly one authenticated phone is required")
        client_name = available[0]["clientName"]
    parameters = {"password": password, "client_name": client_name}
    tree = data("diff_tree", {**parameters, "full": True})
    if not tree.get("fullUiTree") or not tree.get("packageName"):
        raise RuntimeError("No readable foreground UI; check accessibility permission")
    print("PASS current full UI tree:", tree["packageName"])
    apps = data("get_installed_apps", parameters)
    if not apps:
        raise RuntimeError("Installed app list is empty")
    print("PASS installed apps")
    screenshot = call("take_screenshot", parameters)
    image = next(part for part in screenshot["content"] if part["type"] == "image")
    target = Path(os.environ.get("SHOT", "artifacts/phone-screen.jpg"))
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(base64.b64decode(image["data"]))
    print("PASS screenshot:", target.resolve())


if __name__ == "__main__":
    main()
