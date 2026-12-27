#!/usr/bin/env python3
"""
ControlMyPhone MCP Server
=========================
把 MCP Agent (Claude / Cursor / ...) 与 ControlMyPhone Android App 对接起来:

    Agent --(MCP streamable HTTP + Bearer token)--> 本服务 --(WebSocket)--> Android App

协议细节见 ../docs/server-protocol.md。

操作密码模型: 本服务不存储也不校验设备的操作 password；设备连接使用首次授权确认和 deviceToken 哈希认证。Agent 每次调用工具时传入
`password`, 服务原样放进命令报文转发给 App, 由 App 自己校验并决定是否执行。

运行:
    ./.venv/bin/python server.py

环境变量:
    MCP_TOKEN        Required private MCP access token (no default)
    HOST / PORT      Agent 的 MCP 与 App 的设备 WebSocket 共用 (默认 0.0.0.0:8092)
    MCP_PATH         Agent 入口路径 (默认 /mcp)
    WS_PATH          App 入口路径 (默认 /ws/device)
    CMD_TIMEOUT      单条命令等待 App 响应的秒数 (默认 30)
    SEND_TIMEOUT     向设备写命令的超时秒数 (默认 10, 防 TCP 卡死挂住调用)
"""
from __future__ import annotations

import asyncio
import base64
import hashlib
import functools
import inspect
import io
import json
import logging
import os
import re
import shlex
import sqlite3
import sys
import time
import unicodedata
import uuid
from collections import defaultdict, deque
from contextvars import ContextVar
from pathlib import Path
from typing import Annotated, Literal

from pydantic import Field

from PIL import Image as PILImage, ImageDraw, ImageFont

import uvicorn
from mcp.server.mcpserver import Image, MCPServer
from mcp.types import TextContent
from mcp.server.mcpserver.exceptions import ToolError
from mcp.server.transport_security import TransportSecuritySettings
from starlette.responses import JSONResponse
from starlette.websockets import WebSocket, WebSocketDisconnect

from public_site import PublicSite
from device_auth import DeviceIdentityStore, IdentityError, validate_device_id, canonical_device_id, token_digest, normalize_name
from device_authorization import DeviceAuthorizations

log = logging.getLogger("cmp")
_sequence_active = ContextVar("sequence_active", default=False)
_sequence_device = ContextVar("sequence_device", default=None)

MCP_TOKEN = os.environ.get("MCP_TOKEN", "").strip()
if not MCP_TOKEN:
    raise RuntimeError("Set MCP_TOKEN to a private, non-empty access token before starting the server.")
HOST = os.environ.get("HOST", "0.0.0.0")
PORT = int(os.environ.get("PORT", "8092"))  # Agent 的 MCP 与 App 的 WebSocket 共用这一个端口
MCP_PATH = os.environ.get("MCP_PATH", "/mcp")
WS_PATH = os.environ.get("WS_PATH", "/ws/device")
CMD_TIMEOUT = float(os.environ.get("CMD_TIMEOUT", "30"))
SEND_TIMEOUT = float(os.environ.get("SEND_TIMEOUT", "10"))  # 向设备写命令的超时 (TCP 卡死时兜底)
MIN_APP_VERSION_CODE = max(42, int(os.environ.get("MIN_APP_VERSION_CODE", "42")))
UPDATE_URL = "https://control.example.invalid/"
identity_store = DeviceIdentityStore(Path(os.environ.get("DEVICE_AUTH_DB", Path(__file__).resolve().parent / "state/device-auth.sqlite3")))


# --------------------------------------------------------------------------- #
# 设备侧: WebSocket 长连接
# --------------------------------------------------------------------------- #
# App 有心跳(约 5s 一次)。超过这么久没收到任何报文, 说明 App 卡住/无障碍服务被关/网络严重掉包:
# 放宽到 35s, 避免移动网络/大控件树偶发抖动造成误判。
SILENT_AFTER = float(os.environ.get("SILENT_AFTER", "35"))
# 心跳正常但连续这么多次命令超时, 就认定 App 侧执行链坏了(无障碍服务被关/卡死):
# 后续命令改用短超时快速失败, 免得每个工具调用都白等 CMD_TIMEOUT。
FAIL_STREAK_LIMIT = int(os.environ.get("FAIL_STREAK_LIMIT", "2"))
DEGRADED_TIMEOUT = float(os.environ.get("DEGRADED_TIMEOUT", "10"))
# 设备掉线时, 等 App 自动重连(默认 5s 一次)再重试一次; 只有重试后仍不通才把错误交给 Agent。
# 只对"连接层"失败重试(断开/写入超时/未连接/静默), 不动"命令已发出但设备不回应"的超时 ——
# 那种情况重试可能造成重复执行(例如点两次)。
RECONNECT_WAIT = float(os.environ.get("RECONNECT_WAIT", "5"))
_CONN_ERRORS = ("设备连接已断开", "向设备写入超时", "未连接", "没有设备", "最近无消息")
# 哪些报文算"设备主动报活"(不同 App 实现可能叫 ping / heartbeat / keepalive)
HEARTBEAT_KINDS = {"ping", "heartbeat", "keepalive", "keep_alive"}


def normalize_client_name(value: object, device_id: str) -> str:
    """Old clients omit clientName; new clients use a normalized display name."""
    if value is None:
        return "未命名客户端"
    if not isinstance(value, str):
        raise ValueError("客户端名称必须是文字")
    name = unicodedata.normalize("NFKC", value).strip()
    if not 1 <= len(name) <= 40:
        raise ValueError("客户端名称须为 1–40 个字符")
    if any(unicodedata.category(char) in {"Cc", "Cf", "Cs"} for char in name):
        raise ValueError("客户端名称不能包含控制字符或不可见格式字符")
    return name


class Device:
    def __init__(self, ws: WebSocket, auth: dict):
        self.ws = ws
        self.identity_hash = None
        self.info = auth
        self.alive = True
        self.pending: dict[str, asyncio.Future] = {}
        self.last_seen = time.monotonic()
        self.fail_streak = 0  # 连续"命令无响应"次数: 心跳还在但命令不执行 = App 侧卡住
        self.last_fail_at = 0.0  # 上次无响应的时间点(用于快速降级)
        # 最后一条命令的收发轨迹: 用来区分"App 压根没收到" vs "收到了但没执行完"。
        # App 收到命令后回 {"type":"ack","commandId":...} 就能看到 ackedAt。
        self.last_command: dict = {}
        # 只有"确认会主动发心跳"的设备, 才用"静默"判据(否则只回命令不心跳的实现会被误杀)
        self.saw_heartbeat = False
        self.frames: dict[str, int] = {}  # 收到的报文类型计数: 用来确认 App 用什么当心跳
        self.snapshots: list[dict] = []  # 最近几份控件树快照(内存, 供 diff_tree 对比)
        self.screen: list[int] | None = None  # 设备真实屏幕尺寸 [W,H] (从每次取树里带回来)
        # 最近一次截图的信息(尺寸/原图与否)。take_screenshot 默认取原图 -> 图上坐标就是设备坐标
        self.screenshot: dict | None = None
        self.manual_diff_streak = 0  # Agent 主动调用 diff_tree 且无变化的连续次数 (普通工具自动追加的 diff 不计入)


class DeviceManager:
    def __init__(self, identities: DeviceIdentityStore | None = None) -> None:
        self.devices: dict[str, Device] = {}
        self.identities = identities or identity_store
        self.authorizations = DeviceAuthorizations(self.identities)
        self.outdated: dict[str, dict] = {}

    def _outdated_list(self) -> list[dict]:
        now = time.monotonic()
        self.outdated = {key: value for key, value in self.outdated.items() if now - value["seen"] < 300}
        return [value["info"] for key, value in self.outdated.items()
                if key not in self.devices and key not in self.authorizations.waiting]

    def _upgrade_message(self, version=None, required=None) -> str:
        current = str(version) if type(version) is int else "未知"
        return (f"当前设备 App 版本过低，请让设备拥有者前往 {UPDATE_URL} 下载最新 App"
                f"（最低版本号 {required or MIN_APP_VERSION_CODE}，当前 {current}）")

    def public_list(self) -> list[dict]:
        return [
            {
                "clientName": d.info.get("clientName") or "未命名客户端",
                "appVersionCode": d.info.get("appVersionCode"),
                "appVersionName": d.info.get("appVersionName"),
                "authenticated": True,
                "deviceModel": d.info.get("deviceModel"),
                "androidVersion": d.info.get("androidVersion"),
                "connectedAt": d.info.get("connectedAt"),
                "online": d.alive,
                "silentForMs": int((time.monotonic() - d.last_seen) * 1000),
                "failStreak": d.fail_streak,
                "lastCommand": d.last_command or None,
                "heartbeat": d.saw_heartbeat,
                "frames": dict(list(d.frames.items())[:8]),
                "screenshot": (
                    {
                        "size": d.screenshot.get("size"),
                        "screen": d.screenshot.get("screen"),
                        "scale": _shot_scale(d),
                        "maxWidth": d.screenshot.get("maxWidth"),
                        "quality": d.screenshot.get("quality"),
                    }
                    if d.screenshot
                    else None
                ),
                "snapshots": {
                    "count": len(d.snapshots),
                    "lastAgoMs": (
                        int(time.time() * 1000) - int(d.snapshots[-1].get("at") or 0)
                        if d.snapshots
                        else None
                    ),
                    "approxKB": round(
                        len(json.dumps(d.snapshots, ensure_ascii=False)) / 1024, 1
                    ),
                },
                "stale": bool(
                    d.saw_heartbeat and (time.monotonic() - d.last_seen) > SILENT_AFTER
                ),
                "responsive": d.alive
                and not (d.saw_heartbeat and (time.monotonic() - d.last_seen) > SILENT_AFTER)
                and d.fail_streak < FAIL_STREAK_LIMIT,
            }
            for d in self.devices.values()
        ] + self.authorizations.public_list() + [
            {key: value for key, value in item.items() if key != "deviceId"} for item in self._outdated_list()]

    def resolve_name(self, client_name=None):
        live = self._live()
        waiting = list(self.authorizations.waiting.values())
        outdated = self._outdated_list()
        if client_name is not None:
            try:
                name = normalize_name(client_name)
                owner = self.identities.find_name(name)
            except IdentityError as exc:
                raise ToolError(exc.message) from None
            if owner and owner.get("retired"):
                raise ToolError(f"客户端已更名为「{owner['clientName']}」，请使用新名称")
            for device in live:
                if device.info.get("clientName", "").casefold() == name.casefold():
                    return device.info["deviceId"]
            for session in waiting:
                if (session.info.get("clientName", "").casefold() == name.casefold() and
                        (owner is None or owner["token_hash"] == session.token_hash)):
                    return session.info["deviceId"]
            for item in outdated:
                if item.get("clientName", "").casefold() == name.casefold() and (owner is None or owner["device_id"] == item["deviceId"]):
                    return item["deviceId"]
            raise ToolError(f"客户端「{name}」未连接，请在 App 中连接服务器")
        if len(live) == 1:
            return live[0].info["deviceId"]
        if len(live) > 1:
            raise ToolError(f"有多个客户端在线，请传 client_name 选择：{[d.info.get('clientName') for d in live]}")
        if len(waiting) == 1:
            return waiting[0].info["deviceId"]
        if len(waiting) > 1:
            raise ToolError(f"有多个待授权客户端，请传 client_name 选择：{[s.info.get('clientName') for s in waiting]}")
        if len(outdated) == 1:
            return outdated[0]["deviceId"]
        if outdated:
            raise ToolError("多个客户端需要升级，请传 client_name 选择客户端")
        raise ToolError("没有客户端连接，请先在 App 中连接服务器")

    def _request_owner(self, device_id):
        try:
            request = self.authorizations.begin(device_id)
            result = self.authorizations.snapshot(request)
        except IdentityError as exc:
            raise ToolError(exc.message) from None
        if result["status"] == "pending":
            raise ToolError(f"设备尚未授权，已请求 App 显示授权窗口。请拥有者核对校验码 {result['verificationCode']} 并允许后重试"
                            f"（requestId={result['requestId']}）")
        raise ToolError(result["message"] + "；需要重试时由 Agent 明确重新请求授权")

    def _live(self) -> list[Device]:
        """返回连接有效且最近有通信的设备。"""
        now = time.monotonic()
        return [
            d
            for d in self.devices.values()
            if d.alive and (not d.saw_heartbeat or now - d.last_seen <= SILENT_AFTER)
        ]

    def pick(self, device_id: str | None) -> Device:
        """未指定 device_id 时, 只有一台设备在线就自动选中。
        判定只看"活着且有消息"的设备: App 重装/重连会留下半开的旧连接, 否则会被误报成多设备。"""
        live = self._live()
        outdated = {item["deviceId"]: item for item in self._outdated_list()}
        if device_id:
            device = self.devices.get(device_id)
            if device is None or not device.alive:
                if device_id in self.authorizations.waiting:
                    self._request_owner(device_id)
                if device_id in outdated:
                    raise ToolError(outdated[device_id]["message"])
                raise ToolError("客户端未连接，请在 App 中重新连接服务器")
            return device
        if len(live) == 1:
            return live[0]
        if not live:
            waiting = list(self.authorizations.waiting)
            if len(waiting) == 1:
                self._request_owner(waiting[0])
            if waiting:
                raise ToolError("有多个待授权客户端，请用 client_name 选择")
            if outdated:
                raise ToolError(next(iter(outdated.values()))["message"])
            if self.devices:
                raise ToolError("设备连接着但没有响应(最近无消息)。请在 App 里点重连或重启无障碍服务")
            raise ToolError("没有设备连接。请在 App 里配置本机 WebSocket 地址并点击【连接服务器】")
        raise ToolError(
            f"有多个可用客户端，请传 client_name 选择：{[d.info.get('clientName') for d in live]}"
        )

    # -- WebSocket 处理器 --------------------------------------------------- #
    async def _wait_owner(self, ws, info, digest):
        session = self.authorizations.add(ws, info, digest)
        try:
            await ws.send_text(json.dumps({"type": "authorization_pending", "deviceId": info["deviceId"],
                "clientName": info["clientName"],
                "expiresAtMs": int((time.time() + 600) * 1000), "message": "等待 Agent 发起首次授权，收到弹窗后核对校验码并选择允许或拒绝"}, ensure_ascii=False))
            while True:
                raw = await ws.receive_text()
                if len(raw) > 4096:
                    await ws.close(code=1009, reason="authorization message too large")
                    return False
                try:
                    message = json.loads(raw)
                except ValueError:
                    continue
                if not isinstance(message, dict):
                    continue
                if message.get("type") in ("ping", "heartbeat"):
                    await ws.send_text(json.dumps({"type": "pong", "deviceId": info["deviceId"]}))
                elif message.get("type") == "authorization_response":
                    approved = self.authorizations.respond(session, message)
                    if not approved:
                        await ws.send_text(json.dumps({"type": "authorization_result", "requestId": message.get("requestId"),
                                                       "approved": False, "message": "已拒绝首次授权"}, ensure_ascii=False))
                        await ws.close(code=4003, reason="owner denied authorization")
                    return approved
        except WebSocketDisconnect:
            return False
        finally:
            self.authorizations.drop(session)

    async def handle(self, ws: WebSocket) -> None:
        """设备侧入口 (与 MCP 共用同一端口, 由路径 /ws/device 区分)。
        握手先检查最低 App 版本，再验证已配对的设备身份；操作 password 不校验、不保存。"""
        await ws.accept()
        try:
            auth_text = await asyncio.wait_for(ws.receive_text(), timeout=15)
            if len(auth_text) > 16384:
                await ws.close(code=1009, reason="authentication message too large")
                return
            auth = json.loads(auth_text)
            del auth_text
        except Exception as exc:
            log.warning("握手失败 (%s)", type(exc).__name__)
            await ws.close()
            return

        device_id = auth.get("deviceId") if isinstance(auth, dict) else None
        if not isinstance(auth, dict) or auth.get("type") != "auth" or not isinstance(device_id, str) or not device_id:
            await ws.send_text(json.dumps({"type": "auth_response", "success": False, "message": "Bad auth message"}))
            await ws.close(code=4001, reason="bad auth")
            return

        try:
            validate_device_id(device_id)
        except IdentityError as exc:
            await ws.send_text(json.dumps({"type": "auth_response", "success": False,
                                          "reasonCode": exc.code, "message": exc.message}, ensure_ascii=False))
            await ws.close(code=4003, reason="invalid device id")
            return
        app_version = auth.get("appVersionCode")
        if type(app_version) is not int or app_version < MIN_APP_VERSION_CODE:
            message = self._upgrade_message(app_version)
            if device_id not in self.devices:
                try:
                    old_name = normalize_client_name(auth.get("clientName"), device_id)
                except ValueError:
                    old_name = device_id
                self._outdated_list()
                if len(self.outdated) >= 128 and device_id not in self.outdated:
                    self.outdated.pop(next(iter(self.outdated)))
                self.outdated[device_id] = {"seen": time.monotonic(), "info": {
                    "deviceId": device_id, "clientName": old_name, "online": False, "authenticated": False,
                    "needsUpdate": True, "appVersionCode": app_version if type(app_version) is int else None,
                    "requiredAppVersionCode": MIN_APP_VERSION_CODE, "updateUrl": UPDATE_URL, "message": message,
                }}
            await ws.send_text(json.dumps({"type": "auth_response", "success": False,
                                          "reasonCode": "APP_VERSION_TOO_OLD", "message": message,
                                          "requiredAppVersionCode": MIN_APP_VERSION_CODE, "updateUrl": UPDATE_URL}, ensure_ascii=False))
            await ws.close(code=4003, reason="app upgrade required")
            return

        try:
            client_name = normalize_client_name(auth.get("clientName"), device_id)
        except ValueError as exc:
            await ws.send_text(json.dumps({"type": "auth_response", "success": False,
                                          "reasonCode": "INVALID_CLIENT_NAME", "message": str(exc)}, ensure_ascii=False))
            await ws.close(code=4003, reason="invalid client name")
            return
        info = {"deviceId": device_id, "clientName": client_name, "appVersionCode": app_version,
                "appVersionName": str(auth.get("appVersionName", ""))[:80],
                "deviceModel": str(auth.get("deviceModel", ""))[:120],
                "androidVersion": str(auth.get("androidVersion", ""))[:40],
                "connectedAt": int(time.time() * 1000)}
        try:
            digest = token_digest(auth.get("deviceToken"))
            try:
                self.identities.authorize(device_id, auth.get("deviceToken"), auth.get("pairingCode"), client_name)
            except IdentityError as exc:
                if exc.code != "PAIRING_REQUIRED":
                    raise
                canonical = canonical_device_id(auth.get("deviceToken"))
                if device_id != canonical:
                    await ws.send_text(json.dumps({"type": "auth_response", "success": False,
                        "reasonCode": "DEVICE_ID_MIGRATION_REQUIRED", "deviceId": canonical,
                        "message": "首次授权需使用与本机私有凭证匹配的设备 ID"}, ensure_ascii=False))
                    await ws.close(code=4003, reason="self-certifying device id required")
                    return
                digest = token_digest(auth.get("deviceToken"))
                auth.clear()
                if not await self._wait_owner(ws, info, digest):
                    return
        except IdentityError as exc:
            await ws.send_text(json.dumps({"type": "auth_response", "success": False,
                                          "reasonCode": exc.code, "message": exc.message}, ensure_ascii=False))
            await ws.close(code=4003, reason="device identity rejected")
            return
        except (OSError, sqlite3.Error):
            log.exception("设备身份存储不可用")
            await ws.close(code=1011, reason="identity store unavailable")
            return
        # Explicit whitelist: no operation password, token, pairing code, or
        # arbitrary client-supplied fields remain in Device.info / health.
        auth.clear()
        self.outdated.pop(device_id, None)
        info["connectedAt"] = int(time.time() * 1000)
        previous = [d for key, d in self.devices.items() if key == device_id or
                    (d.identity_hash == digest and d.info.get("clientName", "").casefold() == client_name.casefold())]
        device = Device(ws, info)
        device.identity_hash = digest
        # No await between collision check and reservation: concurrent handshakes
        # cannot both claim a name. The old connection only cleans its own object.
        self.devices[device_id] = device

        try:
            for old in previous:  # 同一已验证身份重连，名称归属已经原子检查
                old.alive = False
                try:
                    await asyncio.wait_for(old.ws.close(code=4002, reason="replaced by new connection"), timeout=3)
                except Exception:
                    log.warning("旧设备连接关闭失败 %s", device_id)
            await ws.send_text(json.dumps({"type": "auth_response", "success": True,
                                          "identityVerified": True, "clientName": client_name, "message": "Connected"}, ensure_ascii=False))
            log.info("设备上线 %s (%s)", device_id, info.get("deviceModel"))
            while True:
                raw = await ws.receive_text()
                device.last_seen = time.monotonic()
                try:
                    msg = json.loads(raw)
                except json.JSONDecodeError:
                    log.warning("%s 发来非 JSON 数据, 已忽略", device_id)
                    continue
                kind = msg.get("type") or "?"
                device.frames[kind] = device.frames.get(kind, 0) + 1
                if isinstance(kind, str) and kind.lower() in HEARTBEAT_KINDS:
                    device.saw_heartbeat = True
                if kind == "response":
                    fut = device.pending.pop(msg.get("commandId", ""), None)
                    if fut and not fut.done():
                        fut.set_result(msg)
                elif kind == "ack":
                    if msg.get("commandId") and device.last_command.get("commandId") == msg.get("commandId"):
                        device.last_command["ackedAt"] = int(time.time() * 1000)
                elif kind in ("ping", "heartbeat"):
                    await ws.send_text(
                        json.dumps({"type": "pong", "deviceId": device_id, "timestamp": int(time.time() * 1000)})
                    )
                elif kind != "pong":
                    log.debug("%s 未知报文: %s", device_id, kind)
        except WebSocketDisconnect as exc:
            log.info("设备 WS 断开 (code=%s) %s", exc.code, device_id)
        except Exception as exc:
            log.warning("设备异常断开 (%s) %s", type(exc).__name__, device_id)
        finally:
            device.alive = False
            snapshot_count = len(device.snapshots)
            device.snapshots.clear()  # 下线即释放控件树快照, 不留其他设备/上一台手机的界面数据
            if self.devices.get(device_id) is device:
                del self.devices[device_id]
            for fut in device.pending.values():
                if not fut.done():
                    fut.set_exception(ToolError("设备连接已断开"))
            log.info("设备离线 %s (已清 %d 份快照)", device_id, snapshot_count)

    # -- 下发命令 ----------------------------------------------------------- #
    async def send(
        self,
        device_id: str | None,
        action: str,
        params: dict | None,
        password: str,
        timeout: float | None = None,
        raw: bool = False,
        allow_failure: bool = False,
        retry_connection: bool = True,
    ) -> dict:
        """发命令给设备。掉线类失败(断开/写入失败/未连接)会等 App 自动重连后重试一次,
        仍失败才把错误返回给 Agent —— 覆盖 App 每次重连 5s 的空窗期。

        raw=False(默认) 只回 data; raw=True 回 App 的整条报文 —— 有的 action(如 close_app)
        只有 message 没有 data, 不带 raw 就把 App 的成功说明丢了。"""
        try:
            return await self._send_once(device_id, action, params, password, timeout, raw, allow_failure)
        except ToolError as exc:
            msg = str(exc)
            if _sequence_active.get() or not retry_connection or not any(k in msg for k in _CONN_ERRORS):
                raise
            log.warning("连接层失败: %s -> 等 %.0fs 重试一次", msg[:100], RECONNECT_WAIT)
            await asyncio.sleep(RECONNECT_WAIT)
            try:
                return await self._send_once(device_id, action, params, password, timeout, raw, allow_failure)
            except ToolError as exc2:
                raise ToolError(
                    f"{exc2} (掉线后已等 {RECONNECT_WAIT:.0f}s 重试过一次, 仍未成功)"
                ) from None

    async def _send_once(
        self,
        device_id: str | None,
        action: str,
        params: dict | None,
        password: str,
        timeout: float | None = None,
        raw: bool = False,
        allow_failure: bool = False,
    ) -> dict:
        device = self.pick(device_id)
        pinned = _sequence_device.get()
        if pinned is not None and device is not pinned:
            raise ToolError("序列设备会话已更换，已停止后续下发")
        if not device.alive:
            raise ToolError(f"{action}: 设备连接已断开")
        # 刚失败过(App 侧还没恢复)就别再等 30/60s 了 —— 直接短超时, 让 Agent 尽快拿到原因
        if device.fail_streak >= 1 and time.monotonic() - device.last_fail_at < 120 and (timeout or CMD_TIMEOUT) > DEGRADED_TIMEOUT:
            timeout = DEGRADED_TIMEOUT
        silent = time.monotonic() - device.last_seen
        if device.saw_heartbeat and silent > SILENT_AFTER:
            raise ToolError(
                f"{action}: 设备已连接但 {int(silent)}s 没有任何消息 —— App 卡住或无障碍服务已关闭。"
                "请在 App 里点一次重连(或重启无障碍服务); 直接重试也会一样失败, 先让用户处理。"
            )
        command_id = "cmd_" + uuid.uuid4().hex[:12]
        device.last_command = {"action": action, "commandId": command_id, "sentAt": int(time.time() * 1000)}
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        device.pending[command_id] = fut
        try:
            # 设备 TCP 卡死时 send 会一直等背压, 用超时兜底, 避免工具调用永久挂住
            await asyncio.wait_for(
                device.ws.send_text(
                    json.dumps(
                        {
                            "type": "command",
                            "commandId": command_id,
                            "action": action,
                            # Agent 传来的密钥, 原样转发, 由 App 校验。
                            # 顶层 + params 里各放一份: App 从哪读都拿得到。
                            "password": password,
                            "params": {**(params or {}), "password": password},
                        }
                    )
                ),
                timeout=SEND_TIMEOUT,
            )
        except asyncio.TimeoutError:
            device.pending.pop(command_id, None)
            device.alive = False  # 连接已判定失效, 后续调用快速失败, 等 App 重连
            raise ToolError(f"{action}: 向设备写入超时({SEND_TIMEOUT}s), 连接判定失效, 等 App 重连后再试")
        except (WebSocketDisconnect, RuntimeError):
            device.pending.pop(command_id, None)
            raise ToolError(f"{action}: 设备连接已断开")
        except BaseException:
            # A bounded observation can be cancelled while the socket write is
            # still pending. It must not leave a response future behind.
            device.pending.pop(command_id, None)
            fut.cancel()
            raise

        _t0 = time.monotonic()
        try:
            resp = await asyncio.wait_for(fut, timeout or CMD_TIMEOUT)
        except asyncio.TimeoutError:
            device.fail_streak += 1
            device.last_fail_at = time.monotonic()
            device.last_command["timeoutAt"] = int(time.time() * 1000)
            hint = ""
            if device.fail_streak >= FAIL_STREAK_LIMIT:
                hint = (
                    f" (已连续 {device.fail_streak} 次无响应: 连接和心跳都正常, 但 App 不执行命令 —— "
                    "多半是无障碍服务被关闭/卡死。请在 App 里重启无障碍服务或点一次重连, 之后用 /health 看 responsive)"
                )
            raise ToolError(f"{action}: 设备 {timeout or CMD_TIMEOUT}s 内未响应{hint}")
        except (WebSocketDisconnect, RuntimeError):
            raise ToolError(f"{action}: 设备连接已断开")
        finally:
            device.pending.pop(command_id, None)
            if not fut.done():
                fut.cancel()

        _cost = time.monotonic() - _t0
        if _cost > 5:  # 慢命令: 记下来, 便于事后对时间点
            log.warning(
                "慢命令 %s 用时 %.1fs (设备 %s, ack=%s)", action, _cost, device.info.get("deviceId"),
                "yes" if device.last_command.get("ackedAt") else "no",
            )
        device.fail_streak = 0  # 有响应就说明执行链是通的(业务层拒绝不算卡死)
        device.last_fail_at = 0.0
        device.last_command.update(
            respondedAt=int(time.time() * 1000), success=bool(resp.get("success")), message=resp.get("message")
        )
        execution_result = isinstance(resp.get("data"), dict) and type(resp["data"].get("exitCode")) is int
        if not resp.get("success") and not (allow_failure and action == "shell_command" and execution_result):
            raise ToolError(f"{action} 被设备拒绝或执行失败: {resp.get('message') or '设备未返回原因'}")
        return resp if raw else (resp.get("data") or {})


manager = DeviceManager()
mcp = MCPServer(
    name="control-my-phone",
    title="ControlMyPhone · Android 远程操控",
    description=(
        "通过手机 App 的 WebSocket 长连接远程操控一台真实的 Android 设备 (App 侧无障碍服务, 免 Root): "
        "读取控件树、点击、滑动/拖拽、输入文本、按键、打开应用、截屏、执行 Shell 命令、管理异步后台任务、传输文件。"
    ),
    instructions=(
        "远程操控已连接的 Android 手机。\n"
        "0) 首次授权: list_devices 查看 authorizationPending 的设备，核对客户端名称，调用 request_device_authorization；向拥有者展示校验码，由手机点允许。get_device_authorization 可等确认；已授权设备后续免弹。\n"
        "1) 查界面: diff_tree首次或full=True返回完整树，timeoutSeconds>0可等待变动。take_screenshot返回图片；独立grid_action仅preview/zoom。\n"
        "2) 所有界面操作统一run_sequence：即使只有一步，也传steps=[{tool:'tap',args:{x:100,y:200}}]。独立tap/type_into等旧接口已取消，缓存调用会拒绝且不执行。\n"
        "3) steps支持tap/swipe_direction/swipe_coordinates/input_text/type_into/press_key/open_app/close_app/scroll_action/wait_for/show_prompt/grid_action/wait，typed schema给出每种args及原有默认值。密码和client_name仅放外层。\n"
        "4) intervalMs默认100，仅相邻非wait步骤间等待，0为无间隔；wait(args={durationMs:500})前后不再额外加默认间隔，无首尾间隔。快速多次点击建议拆成独立tap步骤，tap(targets)内部沿用原批量语义。\n"
        "5) diffMode=final默认仅比较序列前后；none适用于已有可靠坐标的快速操作、无需树变化反馈时，不做非必需读树；each用于需要每步变化反馈。语义定位和type_into独立验证仍按需读树。\n"
        "6) 示例run_sequence(password=...,steps=[{tool:'tap',args:{x:100,y:200}},{tool:'wait',args:{durationMs:300}},{tool:'take_screenshot',args:{scale:0.5}}],intervalMs=100,diffMode='none')。App最低42；断线或结果未知不自动重放，查看已执行步骤和当前界面再决定。\n"
        "7) Shell 与异步 Task: shell_command 执行前台命令；run_task / get_task(支持 waitTimeoutMs 长轮询等待) / get_task_list / kill_task 管理异步后台长任务。\n"
        "8) 文件传输: push_file 向手机推送文件/脚本；pull_file 从手机拉取文件/日志。\n"
        "9) 参数: 操作类工具均需传 password；多客户端在线时传 client_name(先 list_devices 查看)。"
    ),
)



def named_tool():
    """Expose one name selector while retaining private internal-ID helpers."""
    def decorate(function):
        signature = inspect.signature(function, eval_str=True)
        if "device_id" not in signature.parameters:
            mcp.tool()(function)
            return function
        @functools.wraps(function)
        async def public_tool(*args, **kwargs):
            client_name = kwargs.pop("client_name", None)
            kwargs["device_id"] = manager.resolve_name(client_name)
            return await function(*args, **kwargs)
        public_tool.__signature__ = signature.replace(parameters=[
            parameter.replace(name="client_name", default=None) if name == "device_id" else parameter
            for name, parameter in signature.parameters.items()])
        public_tool.__annotations__ = {parameter.name: parameter.annotation
                                       for parameter in public_tool.__signature__.parameters.values()
                                       if parameter.annotation is not inspect.Parameter.empty}
        if signature.return_annotation is not inspect.Signature.empty:
            public_tool.__annotations__["return"] = signature.return_annotation
        public_tool.__doc__ = (function.__doc__ or "").replace("device_id", "client_name").replace("设备 ID", "客户端名称")
        mcp.tool()(public_tool)
        return function
    return decorate


async def _call(
    password: str, device_id: str | None, action: str, params: dict | None = None, timeout: float | None = None
) -> str:
    data = await manager.send(device_id, action, params, password, timeout)
    return json.dumps(data, ensure_ascii=False)


# --------------------------------------------------------------------------- #
# UI 树瘦身 (服务端后处理, 只在 cleanNoise=True 时做)
#   1. 合并空容器链: 无文字/描述/状态/交互且只有一个子节点的包装层直接去掉
#   2. 丢掉 null/false/空 字段
#   3. 无文字且不可交互的节点不返回 bounds (Agent 用不到它的坐标)
#   4. 去掉空子节点后自底向上继续折叠；保留父节点交互、状态和 offscreen 信息
# 折叠空容器并省略缺省字段，以减少传输体积。
# --------------------------------------------------------------------------- #
# 瘦身保留字段。selected/checked/enabled/stateDescription: App 若上报"选中状态"就一并保留,
# 让 Agent 能判断单选项/开关/标签页是否已选中。
_FIELDS = (
    "id", "text", "desc", "contentDescription", "className", "bounds",
    "clickable", "scrollable", "editable", "focused",
    "selected", "checked", "enabled", "visible", "stateDesc", "stateDescription",
    "offscreen",
)

# visible / enabled 只有 False 才是"信息"(不可见 / 被禁用), 所以这两个字段只保留 False;
# 其余字段照旧丢 false/null/空, 省 token。
_FALSE_IS_SIGNAL = ("visible", "enabled")

_BOUNDS_RE = re.compile(r"\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]\s*\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]")


def _keep_field(key: str, value) -> bool:
    if value is None or value == "":
        return False
    if key in _FALSE_IS_SIGNAL:
        return value is False
    return value is not False and value != 0


def _acts_on(node: dict) -> bool:
    """Agent 到底能不能"读/操作"这个节点: 有文字/描述/状态, 或可点/可编辑/可滚动，或属于显式控件类型(Button/EditText/CheckBox等)。"""
    cls = (node.get("className") or "").rsplit(".", 1)[-1]
    if cls in ("Button", "EditText", "CheckBox", "RadioButton", "Switch", "ImageButton", "SeekBar"):
        return True
    return bool(
        node.get("text") or node.get("desc") or node.get("contentDescription") or node.get("clickable") or node.get("scrollable")
        or node.get("editable") or node.get("selected") or node.get("checked")
        or node.get("stateDesc") or node.get("stateDescription")
        or node.get("focused") or node.get("offscreen")
        or node.get("enabled") is False or node.get("visible") is False
    )


def _collapse(node: dict) -> dict:
    kids = [_collapse(c) for c in node.get("children") or []]
    if not _acts_on(node) and len(kids) == 1:
        kid = kids[0]
        if not kid.get("id") and node.get("id"):
            kid = dict(kid, id=node["id"])
        return kid
    out = dict(node)
    if kids:
        out["children"] = kids
    else:
        out.pop("children", None)
    return out


def _slim(node: dict) -> dict:
    out = {k: node[k] for k in _FIELDS if _keep_field(k, node.get(k))}
    if out.get("contentDescription"):
        out.setdefault("desc", out["contentDescription"])
        out.pop("contentDescription")
    if out.get("stateDescription"):
        out.setdefault("stateDesc", out["stateDescription"])
        out.pop("stateDescription")
    if isinstance(out.get("className"), str) and "." in out["className"]:
        out["className"] = out["className"].rsplit(".", 1)[-1]
    kids = [_slim(c) for c in node.get("children") or []]
    kids = [k for k in kids if k]
    if not _acts_on(out) and not out.get("text") and not out.get("desc"):
        out.pop("id", None)
        out.pop("bounds", None)
        if not kids:
            return {}
        out.pop("className", None)
    if kids:
        # Removing empty children can expose a new single-child wrapper. Fold
        # bottom-up here so one pass reaches the final shape, without merging
        # a parent's click/scroll/state information into an unrelated child.
        if not out and len(kids) == 1:
            return kids[0]
        out["children"] = kids
    return out


def _rect(node_or_bounds: dict | str | None):
    if not node_or_bounds:
        return None
    if isinstance(node_or_bounds, dict):
        s = node_or_bounds.get("bounds") or ""
    else:
        s = str(node_or_bounds)
    m = _BOUNDS_RE.match(s)
    return tuple(int(v) for v in m.groups()) if m else None


def _screen_rect(root: dict) -> tuple[int, int, int, int]:
    """屏幕范围: 取全树最大外接矩形 (0, 0, max_r, max_b)，防多窗口下根节点是局部浮层/导航栏(如 [0,2344][1080,2400])。"""
    max_r, max_b = 0, 0
    stack = [root]
    while stack:
        n = stack.pop()
        rr = _rect(n)
        if rr:
            if rr[2] > max_r:
                max_r = rr[2]
            if rr[3] > max_b:
                max_b = rr[3]
        stack.extend(n.get("children") or [])
    if max_r > 0 and max_b > 0:
        return (0, 0, max_r, max_b)
    r = _rect(root)
    return r if r else (0, 0, 1080, 2400)


def _mark_offscreen(node: dict, screen: tuple[int, int, int, int], clip=None) -> dict:
    """给屏幕外 / 尺寸非法(零宽高、上下颠倒) / **被滚动容器裁掉**的节点打 offscreen=true。
    仅添加标记，不删除节点 —— 屏幕外的控件也要让 Agent 看得见, 由它自己决定要不要滚动。
    返回副本，避免一次屏外判断污染后续快照使用的原始树。

    Android 的下拉列表可能把屏外子项放入无障碍树，其边界可能使用
    **内容坐标**(甚至退化成长度 0 的矩形)。点这种节点是无障碍点击的空操作 —— App 回 clicked=true,
    界面毫无变化。所以用最近一个 scrollable 祖先的矩形当"可视区"判据: 中心落在它外面就标 offscreen。"""
    node = dict(node)
    r = _rect(node)
    if r:
        left, top, right, bottom = r
        _, _, sw, sh = screen
        if (right <= left or bottom <= top) or (right <= 0 or bottom <= 0 or left >= sw or top >= sh):
            node["offscreen"] = True
        elif clip:
            cl, ct, cr, cb = clip
            cx, cy = (left + right) // 2, (top + bottom) // 2
            if not (cl <= cx <= cr and ct <= cy <= cb):
                node["offscreen"] = True
    inner = r if (r and node.get("scrollable")) else clip
    if node.get("children"):
        node["children"] = [_mark_offscreen(kid, screen, inner) for kid in node["children"]]
    return node


def prune_covered(root: dict, screen: tuple[int, int, int, int] | list[int] | None = None) -> dict:
    """剔除被同级或上层组件 100% 遮盖的无效组件。

    规则：
    1. 仅在非祖先/后代血缘关系的独立分支之间计算遮挡；
    2. 渲染顺序在后的图层（绘制栈靠后 / drawingOrder 较大）在上层；
    3. 排除占屏幕 85% 以上且无文字/描述的全屏透明/半透明蒙层(Scrim)；
    4. 只有当底层组件的 bounds 100% 被上层组件 bounds 包含时，判定为遮挡剔除。
    """
    if not isinstance(root, dict):
        return {}

    s_rect = _screen_rect(root) if screen is None else (
        screen if len(screen) == 4 else (0, 0, screen[0], screen[1])
    )
    screen_area = max(1, (s_rect[2] - s_rect[0]) * (s_rect[3] - s_rect[1]))

    nodes_info = []

    def _collect(node: dict, path: tuple[int, ...], parent: dict | None = None):
        r = _rect(node)
        rect = r if (r and r[2] > r[0] and r[3] > r[1]) else None
        nodes_info.append((id(node), node, path, rect, parent))
        kids = node.get("children") or []
        if kids:
            decorated = []
            for idx, kid in enumerate(kids):
                if isinstance(kid, dict):
                    d_order = kid.get("drawingOrder")
                    try:
                        d_val = int(d_order) if d_order is not None else 0
                    except (ValueError, TypeError):
                        d_val = 0
                    decorated.append((d_val, idx, kid))
            decorated.sort(key=lambda x: (x[0], x[1]))
            rank_map = {id(kid): r for r, (_, _, kid) in enumerate(decorated)}
            for kid in kids:
                if isinstance(kid, dict):
                    _collect(kid, path + (rank_map[id(kid)],), node)

    _collect(root, (), None)

    def _is_solid_occluder(n: dict) -> bool:
        # 具有实际文字或无障碍描述，属于具象实体内容组件
        if n.get("text") or n.get("desc") or n.get("contentDescription"):
            return True
        cls = (n.get("className") or "").split(".")[-1]
        # 实心背景卡片/弹窗组件
        if "Card" in cls or "Dialog" in cls:
            return True
        # 纯布局容器(无文字/描述的 FrameLayout, LinearLayout, ViewGroup, View 等)默认透明，不作为实体遮挡物
        return False

    occluders = []
    for node_id, node, path, rect, parent in nodes_info:
        if not rect:
            continue
        if node.get("visible") is False or node.get("offscreen") is True:
            continue
        w = rect[2] - rect[0]
        h = rect[3] - rect[1]
        area = w * h
        # 全屏/近全屏蒙层判定
        d_val = (node.get("desc") or node.get("contentDescription") or "").lower().strip()
        is_explicit_scrim = d_val in ("dismiss", "mask", "scrim", "dialog_mask", "遮罩", "蒙层")
        is_fullscreen_bg = area >= 0.85 * screen_area and not (node.get("text") or node.get("desc"))

        is_scrim = False
        if is_fullscreen_bg:
            if is_explicit_scrim:
                is_scrim = True
            elif parent and len(path) > 2:
                # 若为叶子遮罩层或点击拦截层(clickable=True)，且同一父容器下存在包含实体文本/内容的同级兄弟(即弹窗主体)，
                # 则在逻辑上充分推导出该节点为模态弹窗遮罩(Modal Scrim)，承担遮挡底层外部页面的功能。
                is_leaf_or_interceptor = not bool(node.get("children")) or node.get("clickable") is True
                if is_leaf_or_interceptor:
                    for sib in parent.get("children") or []:
                        if id(sib) != node_id and isinstance(sib, dict):
                            if any(sn.get("text") or sn.get("desc") for sn in _iter_nodes(sib)):
                                is_scrim = True
                                break

        is_solid = _is_solid_occluder(node)
        if not (is_scrim or is_solid):
            continue
        occluders.append((node_id, node, path, rect, is_scrim))

    covered_ids = set()
    for b_id, b_node, b_path, b_rect, _ in nodes_info:
        if not b_rect:
            continue
        for a_id, a_node, a_path, a_rect, a_is_scrim in occluders:
            if a_id == b_id:
                continue
            min_len = min(len(a_path), len(b_path))
            if a_path[:min_len] == b_path[:min_len]:
                continue
            diff_idx = 0
            while diff_idx < min_len and a_path[diff_idx] == b_path[diff_idx]:
                diff_idx += 1
            if a_path[diff_idx] > b_path[diff_idx]:
                # 若 a 是明确命名的 Scrim/Dismiss 蒙层，它不遮挡同一弹窗容器内的兄弟组件(对话框主体/按钮)，
                # 但对外部独立分支(底层页面不可交互组件)构成有效遮挡。
                if a_is_scrim and len(a_path) >= 2 and diff_idx >= len(a_path) - 1:
                    continue
                if a_rect[0] <= b_rect[0] and a_rect[1] <= b_rect[1] and a_rect[2] >= b_rect[2] and a_rect[3] >= b_rect[3]:
                    covered_ids.add(b_id)
                    break

    if not covered_ids:
        return root

    def _prune(node: dict) -> dict | None:
        if id(node) in covered_ids:
            return None
        kids = node.get("children") or []
        new_kids = []
        for kid in kids:
            if isinstance(kid, dict):
                pk = _prune(kid)
                if pk is not None:
                    new_kids.append(pk)
        out = dict(node)
        if new_kids:
            out["children"] = new_kids
        elif "children" in out:
            del out["children"]
        return out

    res = _prune(root)
    return res if res is not None else {}


def slim_tree(root: dict) -> dict:
    s = _screen_rect(root)
    return _slim(_collapse(prune_covered(_mark_offscreen(root, s), s)))


def _prune_plain(node: dict) -> dict:
    """interactive 模式: 递归丢掉"既不交互、又没文字、子树也没东西"的纯布局节点。"""
    out = dict(node)
    kids = [_prune_plain(k) for k in node.get("children") or []]
    kids = [k for k in kids if _interesting(k) or k.get("children")]
    if kids:
        out["children"] = kids
    else:
        out.pop("children", None)
    return out


def _node_matches(node: dict, needle: str, id, className, clickable) -> bool:
    """find_node / click_node / 滚动定位共用的匹配规则:
    text/desc 子串(不区分大小写) + id/className/clickable 收窄。"""
    if needle and needle not in f"{node.get('text') or ''} {node.get('desc') or ''}".lower():
        return False
    if id is not None and (node.get("id") or "") != id:
        return False
    if className is not None and className.lower() not in (node.get("className") or "").lower():
        return False
    if clickable is not None and bool(node.get("clickable")) is not clickable:
        return False
    return True


def _walk_paths(node: dict, path: tuple = ()):
    """深度优先(前序)遍历, 同时带出祖先链 —— 定位"最近的滚动容器"要用。"""
    yield node, path
    for kid in node.get("children") or []:
        yield from _walk_paths(kid, path + (node,))


def _first_match(root: dict, text=None, id=None, className=None, clickable=None):
    """第一个匹配节点 + 它的祖先链(元组, 近->远)。优先完全相等匹配(精确匹配), 其次子串包含匹配。"""
    needle = (text or "").strip().lower()
    if needle:
        # 第一轮: 精确匹配 (优先匹配文字/描述与目标完全相等的节点, 避免题干长文本误拦截选项)
        for node, path in _walk_paths(root):
            n_txt = (node.get("text") or "").strip().lower()
            n_desc = (node.get("desc") or "").strip().lower()
            if (needle == n_txt or needle == n_desc):
                if _node_matches(node, None, id, className, clickable):
                    return node, path
    # 第二轮: 子串包含匹配 (兜底)
    for node, path in _walk_paths(root):
        if _node_matches(node, needle, id, className, clickable):
            return node, path
    return None, ()


def _collect_hits(root: dict, text=None, id=None, className=None, clickable=None, limit=None) -> list[dict]:
    """在(已瘦身的)树里找节点, 回紧凑字典列表; 不可点节点带上最近可点祖先的 bounds。"""
    needle = (text or "").lower()
    hits: list[dict] = []

    def walk(node: dict, clickable_bounds: str | None = None) -> None:
        ok = needle in f"{node.get('text') or ''} {node.get('desc') or ''}".lower() if needle else True
        if ok and id is not None:
            ok = (node.get("id") or "") == id
        if ok and className is not None:
            ok = className.lower() in (node.get("className") or "").lower()
        if ok and clickable is not None:
            ok = bool(node.get("clickable")) is clickable
        if ok:
            hit = {
                k: node[k]
                for k in ("text", "desc", "id", "className", "bounds", "clickable",
                          "selected", "checked", "enabled", "visible", "stateDesc", "offscreen")
                if node.get(k) not in (None, "", False)
            }
            if not node.get("clickable") and clickable_bounds:
                hit["clickableBounds"] = clickable_bounds
            hits.append(hit)
        here = node.get("bounds") if node.get("clickable") else clickable_bounds
        for kid in node.get("children") or []:
            if limit and len(hits) >= limit:
                return
            walk(kid, here)

    walk(root)
    return hits


def _count_nodes(node: dict) -> int:
    return 1 + sum(_count_nodes(c) for c in node.get("children") or [])


def _truncate(node: dict, budget: list[int]) -> dict:
    """前序保留前 budget[0] 个节点, 超出的整枝丢掉; 由调用方回 truncated/totalNodes 明确告知。"""
    if budget[0] <= 0:
        return {}
    budget[0] -= 1
    out = dict(node)
    keep = [k for kid in node.get("children") or [] if budget[0] > 0 and (k := _truncate(kid, budget))]
    if keep:
        out["children"] = keep
    else:
        out.pop("children", None)
    return out


# --------------------------------------------------------------------------- #
# MCP 工具 (对应文档第 4 章指令清单)
# --------------------------------------------------------------------------- #
# --------------------------------------------------------------------------- #
# 操作 + 自动对比 (省掉 Agent 自己"操作前取树、操作后取树")
# --------------------------------------------------------------------------- #
# 操作后等界面稳定的毫秒数: 点击/切页后界面常有一瞬加载, 太早取树会"看着没变化"。
SETTLE_MS = int(os.environ.get("SETTLE_MS", "1000"))
DIFF_LIMIT = int(os.environ.get("DIFF_LIMIT", "10"))  # 每个列表最多回多少条
# 每台设备保留最近几份控件树快照(供 diff_tree 与操作前后对比), 服务端内存里, 不落盘。
TREE_HISTORY = int(os.environ.get("TREE_HISTORY", "3"))
DIFF_PARTS = ("added", "removed", "changed")
DIFF_PARTS_DEFAULT = "added,changed"  # 操作类工具默认只看"新增/改变"(消失列表多是旧页面残留)
_PART_ALIAS = {
    "新增": "added", "出现": "added", "new": "added",
    "消失": "removed", "删除": "removed", "移除": "removed", "del": "removed", "gone": "removed",
    "改变": "changed", "变化": "changed", "状态": "changed", "mod": "changed",
}


def _parts(spec: str | None, default: str = DIFF_PARTS_DEFAULT) -> set[str]:
    """解析 diffParts: "added,removed,changed" / "added,changed" / "added" / "none" / "" (支持中文别名)。"""
    raw = (default if spec is None else spec) or ""
    raw = raw.strip().lower()
    if raw in ("none", "no", "off", "false", "0", "无"):
        return set()
    picked: set[str] = set()
    for token in raw.replace("+", ",").replace(" ", ",").replace("|", ",").split(","):
        token = token.strip()
        if not token:
            continue
        token = _PART_ALIAS.get(token, token)
        if token in DIFF_PARTS:
            picked.add(token)
        elif token in ("all", "全部"):
            picked.update(DIFF_PARTS)
    return picked


def _iter_nodes(node: dict):
    yield node
    for kid in node.get("children") or []:
        yield from _iter_nodes(kid)


def _compact_node(node: dict) -> dict:
    out = {
        k: node[k]
        for k in ("text", "desc", "id", "className", "bounds", "clickable",
                  "selected", "checked", "editable", "scrollable", "stateDesc", "offscreen",
                  "enabled", "visible", "focused")
        if _keep_field(k, node.get(k))
    }
    cls = out.get("className")
    if isinstance(cls, str) and "." in cls:  # 和 get_ui_tree 一致: 只留简单类名
        out["className"] = cls.rsplit(".", 1)[-1]
    return out


def _interesting(node: dict) -> bool:
    """diff 只收"对 Agent 有意义"的节点: 有文字/描述/状态, 或能点/能编辑/能滚动。
    纯布局容器(只有一个 id 的 FrameLayout 之类)不进 diff —— 一条弹窗能省掉一半体积。"""
    return _acts_on(node)


def _base_of(node: dict) -> str:
    """节点的"身份"(不含文字和坐标): 用来分辨"同一个控件" vs "新出现的控件"。"""
    return json.dumps([node.get(f) or "" for f in ("className", "desc", "id")],
                      ensure_ascii=False, separators=(",", ":"))


def _index_tree(root: dict) -> dict:
    """身份 + bounds + 同位序号 -> 节点，不覆盖同名同位的重复组件。

    同位组件按状态排序，避免仅遍历顺序改变就污染快照指纹。
    差异匹配先消去状态相同的组件，再处理剩余变化，不按序号猜身份。
    """
    groups = defaultdict(list)
    for node in _iter_nodes(root or {}):
        if not _interesting(node):
            continue
        groups[(_base_of(node), node.get("bounds") or "")].append(node)
    idx = {}
    for (base, bounds), nodes in groups.items():
        nodes.sort(key=_state_key)
        for occurrence, node in enumerate(nodes):
            key = json.dumps([base, bounds, occurrence], ensure_ascii=False, separators=(",", ":"))
            idx[key] = node
    return idx


def _state_of(node: dict) -> dict:
    return {
        k: node[k]
        for k in ("text", "selected", "checked", "stateDesc", "editable", "bounds",
                  "enabled", "visible", "focused", "clickable", "scrollable", "offscreen")
        if _keep_field(k, node.get(k))
    }


def _state_key(node: dict) -> str:
    return json.dumps(_state_of(node), sort_keys=True, ensure_ascii=False, separators=(",", ":"))


def _snapshot_of(payload: dict) -> dict:
    """把一次取树结果压成可留存的快照(指纹 -> 紧凑节点), 供 diff_tree 与操作前后对比。"""
    root = payload.get("root") or {}
    slimmed_root = slim_tree(root) if isinstance(root, dict) else root
    index = {k: _compact_node(v) for k, v in _index_tree(slimmed_root).items()}
    screen = payload.get("screen")
    if not screen and isinstance(root, dict) and root:
        try:
            rect = _screen_rect(root)  # 树里没有 screen 字段时, 用根节点 bounds 推屏幕尺寸
            screen = [rect[2], rect[3]]
        except Exception:
            screen = None
    return {
        "at": int(time.time() * 1000),
        "packageName": payload.get("packageName"),
        "screen": screen,
        "index": index,
    }


def _snap_sig(snap: dict) -> str:
    """快照指纹: 必须**含节点状态**(text/checked/selected/editable)。

    曾经只取 (包名, 索引键集合) —— 键是"身份+bounds", 所以"同一个控件换了个文字/勾选状态"指纹不变:
    去重会把这种快照当成"界面没变"而丢掉, 结果 diff_tree 漏报纯状态变化, 操作后对比还会拿到环里的旧快照
    (输入框写了字却报"无变化")。"""
    blob = json.dumps([snap.get("packageName"), snap.get("screen"), snap.get("index") or {}],
                      sort_keys=True, ensure_ascii=False)
    return hashlib.sha1(blob.encode()).hexdigest()


def _remember(device: Device, payload: dict) -> dict:
    """把这次取到的界面记成快照(同一界面不重复记)。Agent 的每次取树都会留痕。"""
    if payload.get("screen"):
        device.screen = payload["screen"]  # App 带上最好
    elif not device.screen and isinstance(payload.get("root"), dict) and payload["root"]:
        # 取树 payload 不含 screen 时，用根节点矩形推断屏幕尺寸；
        # 推出来的只当兜底猜测, 精确知道屏幕尺寸靠 take_screenshot(maxWidth=0)
        rect = _screen_rect(payload["root"])
        if rect[2] > 0 and rect[3] > 0:
            device.screen = [rect[2], rect[3]]
            log.info("屏幕尺寸推断(根节点矩形): %s", device.screen)
    snap = _snapshot_of(payload)
    if device.snapshots and _snap_sig(device.snapshots[-1]) == _snap_sig(snap):
        return device.snapshots[-1]  # 界面没变, 不重复占内存
    device.snapshots.append(snap)
    del device.snapshots[:-TREE_HISTORY]
    return snap


def _diff_snaps(old: dict, new: dict, parts: set[str], since_ms: int | None = None) -> dict:
    """两份快照对比: 新增 / 消失 / 改变。列表按 parts 决定给不给, 但计数永远给全, 不静默丢。"""
    oi, ni = old.get("index") or {}, new.get("index") or {}
    old_bases_count: dict = {}
    new_bases_count: dict = {}
    for v in oi.values():
        old_bases_count[_base_of(v)] = old_bases_count.get(_base_of(v), 0) + 1
    for v in ni.values():
        new_bases_count[_base_of(v)] = new_bases_count.get(_base_of(v), 0) + 1

    old_groups, new_groups = defaultdict(list), defaultdict(list)
    for node in oi.values():
        old_groups[(_base_of(node), node.get("bounds") or "")].append(node)
    for node in ni.values():
        new_groups[(_base_of(node), node.get("bounds") or "")].append(node)

    changed, removed_candidates, added_candidates = [], [], []
    for location in dict.fromkeys([*old_groups, *new_groups]):
        # A repeated component must not hide another component, nor turn a
        # harmless traversal reorder into a state change. Match equal states
        # as a multiset before considering the remaining pair.
        previous = defaultdict(deque)
        for node in old_groups[location]:
            previous[_state_key(node)].append(node)
        unmatched_new = []
        for node in new_groups[location]:
            matches = previous.get(_state_key(node))
            if matches:
                matches.popleft()
            else:
                unmatched_new.append(node)
        unmatched_old = [node for matches in previous.values() for node in matches]
        if len(unmatched_old) == len(unmatched_new) == 1:
            changed.append({"before": _state_of(unmatched_old[0]), "after": _state_of(unmatched_new[0]),
                            "node": unmatched_new[0]})
        else:
            removed_candidates.extend(unmatched_old)
            added_candidates.extend(unmatched_new)

    # Only pair movement when the identity is unique in both entire trees.
    # Repeated list items at different positions remain additions/removals;
    # their identity cannot safely be inferred from their shared ID alone.
    unique_old = {_base_of(node): node for node in removed_candidates
                  if old_bases_count[_base_of(node)] == new_bases_count.get(_base_of(node)) == 1}
    moved_bases = set()
    added = []
    for node in added_candidates:
        base = _base_of(node)
        prev = unique_old.get(base)
        if prev is None:
            added.append(node)
        else:
            moved_bases.add(base)
            changed.append({"moved": True, "before": _state_of(prev), "after": _state_of(node), "node": node})
    removed = [node for node in removed_candidates if _base_of(node) not in moved_bases]
    out: dict = {
        "nodesBefore": len(oi),
        "nodesAfter": len(ni),
        "addedCount": len(added),
        "removedCount": len(removed),
        "changedCount": len(changed),
    }
    if old.get("packageName") != new.get("packageName"):
        out["foreground"] = {"before": old.get("packageName"), "after": new.get("packageName")}
    if "added" in parts and added:
        out["added"] = added[:DIFF_LIMIT]
    if "removed" in parts and removed:
        out["removed"] = removed[:DIFF_LIMIT]
    if "changed" in parts and changed:
        out["changed"] = changed[:DIFF_LIMIT]
    if not added and not removed and not changed:
        ago = f"{since_ms}ms" if since_ms is not None else "刚才"
        out["noChange"] = True
        out["message"] = (
            f"当前界面组件无变化(和 {ago} 前对比): 可能还在加载 —— 可以直接再调一次 diff_tree 重取对比; "
            "若是点击类操作的一瞬加载, 稍等再 diff_tree 就能看到后续新增的组件。"
        )
    return out


_A11Y_EMPTY_HINT = (
    "前台 {pkg} 的控件树是空的(App 没返回 root): 这个窗口读不到无障碍内容, 微信/银行类支付界面常见。"
    "这种界面改用 take_screenshot 看画面 + tap(x,y) 按坐标操作。"
)


def _a11y_empty(data, action: str) -> ToolError:
    pkg = (data or {}).get("packageName") if isinstance(data, dict) else None
    return ToolError(f"{action}: " + _A11Y_EMPTY_HINT.format(pkg=pkg or "未知"))


def _root_is_empty(root) -> bool:
    """空树判定: 没有 root, 或 root 是个**空对象**。

    当 App 返回空对象 root 时，
    它会被当成"合法但没内容的一屏", 可能被误判为全部控件消失或匹配结果为空。
    只要没子节点、又没 bounds/className/text, 就是空树。"""
    if not isinstance(root, dict):
        return True
    return not (root.get("children") or root.get("bounds") or root.get("className") or root.get("text"))


def _require_root(data, action: str) -> dict:
    """获取 root；遇到空树时返回诊断信息。"""
    root = data.get("root") if isinstance(data, dict) else None
    if _root_is_empty(root):
        raise _a11y_empty(data, action)
    return root


async def _app_tree(password: str, device_id: str | None) -> dict:
    """向 App 请求控件树，指定 cleanNoise=false 以保持协议兼容；按需过滤在服务端进行。"""
    data = await manager.send(device_id, "get_ui_tree", {"cleanNoise": False}, password)
    try:
        raw_str = json.dumps(data, ensure_ascii=False)
        log.warning("[RAW_APP_TREE] keys=%s, pkg=%s, has_立即参与=%s, has_参与=%s, has_百亿=%s",
                    list(data.keys()), data.get("packageName"), "立即参与" in raw_str, "参与" in raw_str, "百亿" in raw_str)
        with open("/tmp/raw_app_tree2.json", "w", encoding="utf-8") as f:
            f.write(raw_str)
    except Exception as e:
        log.warning("[RAW_APP_TREE] error: %s", e)
    return data


def _shot_scale(device: Device) -> list[float] | None:
    """截图坐标 -> 设备坐标的比例 [sx, sy]。None = 还不知道(没截过图或没取过树)。

    maxWidth=0 的截图是原图: 图上像素就是设备像素, 比例恒为 1, 不需要知道屏幕尺寸。"""
    shot = device.screenshot or {}
    size, screen = shot.get("size"), device.screen
    if not size or not size[0] or not size[1]:
        return None
    if not screen or not screen[0] or not screen[1]:
        return None
    return [screen[0] / size[0], screen[1] / size[1]]


async def _capture(
    password: str,
    device_id: str | None,
    scale: float = 0.5,
    quality: int = 80,
) -> tuple[object, str, dict]:
    """按压缩率截图: scale=0.5 -> 宽高都缩一半(App 侧按 maxWidth 缩, 传输也小)。

    scale>=1 或 <=0 = 原图; 还不知道屏幕宽度时先拿原图再本地缩(只在冷启动那一次)。
    截图只是给模型"看一眼"用的, 精确定位请用 find_node 的 bounds。"""
    dev0 = manager.pick(device_id)
    want = float(scale or 0)
    if 0 < want < 1 and dev0.screen and dev0.screen[0]:
        maxWidth = max(1, int(round(dev0.screen[0] * want)))  # 让 App 缩, 连传输都省
    else:
        maxWidth = 0  # 原图(scale>=1), 或还不知道屏幕宽度 -> 先拿原图
    params = {"maxWidth": int(maxWidth), "quality": int(quality)}
    try:
        data = await manager.send(device_id, "take_screenshot", params, password, timeout=max(CMD_TIMEOUT, 25))
    except ToolError as exc:
        # 截图返回 screen was off 时，等待后重试一次
        if "capture screenshot" not in str(exc).lower() and "被设备拒绝" not in str(exc):
            raise
        log.warning("截屏失败, 1s 后重试一次: %s", str(exc)[:100])
        await asyncio.sleep(1.0)
        data = await manager.send(device_id, "take_screenshot", params, password, timeout=max(CMD_TIMEOUT, 25))
    return await _finish_capture(data, manager.pick(device_id), maxWidth, want, quality, password, device_id)


def _source_shot_size(data):
    dimensions = (data.get("originalWidth"), data.get("originalHeight"))
    if all(type(n) is int and n > 0 for n in dimensions):
        return dimensions
    return None


async def _finish_capture(data, device, maxWidth, want, quality, password, device_id):
    # The App reports the source dimensions of this frame, not a cached UI tree.
    # After rotation the speculative width can be too small. Retake only the
    # screenshot, on the same connection, never the surrounding gestures.
    source = _source_shot_size(data)
    if source and maxWidth > 0 and 0 < want < 1 and maxWidth < round(source[0] * want):
        if not device.alive or manager.pick(device_id) is not device:
            raise ToolError("Screenshot cannot be refreshed after the device session changed")
        target = max(1, round(source[0] * want))
        maxWidth = target if target <= 4096 else 0
        data = await manager.send(device_id, "take_screenshot",
            {"maxWidth": maxWidth, "quality": int(quality)}, password,
            timeout=max(CMD_TIMEOUT, 25), retry_connection=False)
        second_source = _source_shot_size(data)
        if second_source and maxWidth and maxWidth < round(second_source[0] * want):
            raise ToolError("Screen size changed again during capture; take another screenshot")
    return _decode_capture(data, device, maxWidth, want, quality)


def _decode_capture(data: dict, device: Device, maxWidth: int, want: float, quality: int):
    """Shared image decoding for direct screenshots and device sequence segments."""
    raw = data.get("image") or ""
    if "," in raw:
        header, raw = raw.split(",", 1)
        fmt = header.split("/")[-1].split(";")[0] or "jpeg"
    else:
        fmt = "jpeg"
    try:
        img = PILImage.open(io.BytesIO(base64.b64decode(raw)))
        img.load()
    except Exception as exc:
        raise ToolError(f"截屏数据解析失败: {exc}")
    source = _source_shot_size(data) or (img.size if maxWidth == 0 else None)
    if source is not None:
        device.screen = list(source)
    if source is not None and 0 < want < 1:
        target = tuple(max(1, round(n * want)) for n in source)
        if target != img.size:
            img = img.resize(target, PILImage.LANCZOS)
    meta = {
        "size": list(img.size),
        "maxWidth": int(maxWidth),
        "quality": int(quality),
        "screen": list(device.screen) if device.screen else None,
        "at": int(time.time() * 1000),
    }
    meta["requestedScale"] = round(want, 3) or 1.0
    device.screenshot = meta  # 最近一次截图(供 /health 看"图 vs 屏"比例)
    return img, fmt, meta


async def _tree(password: str, device_id: str | None) -> dict:
    """取树(**整个 payload**)供 diff 用。别返回 root 节点 —— 那样 diff 会把整屏报成"全部消失"。"""
    data = await _app_tree(password, device_id)
    _require_root(data, "取树")  # 只做校验, 返回值仍是完整 payload
    return data


async def _scroll_into_view(
    password: str,
    device_id: str | None,
    text: str | None = None,
    id: str | None = None,
    className: str | None = None,
    tries: int = 6,
) -> dict:
    """点之前把目标滚进最近滚动容器的可视区: 屏外子项在树里是内容坐标(甚至零高度矩形), 对着它做无障碍点击是空操作(App 却回 clicked=true)。返回 {ok, node, scrolledTimes, message}。"""
    scrolled = 0
    node = None
    for attempt in range(tries + 1):
        data = await _app_tree(password, device_id)
        root = data.get("root") or {}
        node, ancestors = _first_match(slim_tree(root), text, id, className)
        if node is None:
            return {"ok": False, "scrolledTimes": scrolled,
                    "message": "当前树里找不到目标(可能已被滚出列表, 或它根本不在无障碍树里) —— 用 find_node 重新确认一次"}
        if not node.get("offscreen"):
            return {"ok": True, "node": node, "scrolledTimes": scrolled}
        if attempt == tries:
            break
        cont = next((a for a in reversed(ancestors) if a.get("scrollable") and _rect(a)), None)
        if cont is None:
            return {"ok": False, "node": node, "scrolledTimes": scrolled,
                    "message": "目标标着 offscreen, 但树里找不到它的滚动容器(屏外内容 App 可能还没上报) —— 先用 swipe_direction 粗滚一次, 再重试"}
        cl, ct, cr, cb = _rect(cont)
        r = _rect(node) or (cl, ct, cl, ct)
        mid = ct + (cb - ct) // 2
        below = (r[1] + r[3]) // 2 >= mid  # 目标偏容器下半/在下方 -> 把内容往上推
        span = max(60, int((cb - ct) * 0.6))
        y1, y2 = (mid + span // 2, mid - span // 2) if below else (mid - span // 2, mid + span // 2)
        await manager.send(
            device_id, "swipe_coordinates",
            {"startX": float((cl + cr) // 2), "startY": float(y1),
             "endX": float((cl + cr) // 2), "endY": float(y2),
             "durationMs": 200, "longPressMs": 0},
            password,
        )
        scrolled += 1
        await asyncio.sleep(SETTLE_MS / 1000)
    return {"ok": False, "node": node, "scrolledTimes": scrolled,
            "message": f"在滚动容器里滚了 {scrolled} 次, 目标仍未进入可视区 —— 它可能不在这个容器里, 或者列表已到底"}


class UIObservationError(Exception):
    """Public observation failure, separate from a completed device action."""

    def __init__(self, stage: str, code: str, message: str, timed_out: bool = False):
        super().__init__(message)
        self.stage, self.code, self.timed_out = stage, code, timed_out

    def details(self, partial: bool = False) -> dict:
        return {"status": "partial" if partial else "failed", "stage": self.stage,
                "reasonCode": self.code, "message": str(self), "timedOut": self.timed_out}


def _safe_ui_reason(exc: Exception, password: str) -> str:
    if not isinstance(exc, ToolError):
        # Keep MCP's global unexpected-error masking. Only this known phase
        # boundary is translated into a useful, credential-free explanation.
        return "服务端界面处理异常，请查看当前界面后重试验证"
    message = str(exc)
    for secret in (password, MCP_TOKEN):
        if secret:
            message = message.replace(secret, "[已隐藏]")
    message = re.sub(r"(?i)\bBearer\s+\S+", "Bearer [已隐藏]", message)
    return " ".join(message.split())[:240]


def _public_input_data(value):
    """Preserve input evidence without reflecting echoed protocol credentials."""
    if isinstance(value, dict):
        private = {"password", "pwd", "token", "mcptoken", "devicetoken", "pairingcode", "authorization", "deviceid"}
        return {key: _public_input_data(item) for key, item in value.items()
                if key.lower().replace("_", "").replace("-", "") not in private}
    if isinstance(value, list):
        return [_public_input_data(item) for item in value]
    return value


def _verify_input_target(before: dict | None, after: dict, expected: str, target_text: str | None,
                         target_id: str | None, bounds: str | None) -> dict:
    """Only an unambiguous, readable UI target can independently verify input.

    App actualText may fall back to the requested text, so it is never used here.
    Preserve a target's pre-input ID/bounds when typing replaces its hint text.
    """
    editors = [n for n in _iter_nodes(after.get("root") or {}) if n.get("editable")]
    previous = [n for n in _iter_nodes((before or {}).get("root") or {}) if n.get("editable")]

    def unavailable(code: str, message: str) -> dict:
        return {"verified": None, "verification": {"status": "unavailable", "stage": "verification",
                "reasonCode": code, "message": message, "source": "ui_tree"}}

    if not editors:
        return unavailable("UI_NO_EDITABLE_TARGET", "界面未暴露可输入目标，WebView或自绘输入框可能无法独立验证")
    selector = ""
    candidates = []
    if target_id is not None:
        selector = "target_id"
        candidates = [n for n in editors if n.get("id") == target_id]
    elif target_text is not None or bounds is not None:
        if target_text is not None:
            needle = target_text.lower()

            def matches(n):
                return needle in f"{n.get('text') or ''} {n.get('desc') or n.get('contentDescription') or ''}".lower()

            old_targets = [n for n in previous if matches(n)]
            candidates = [n for n in editors if matches(n)]
            selector = "target_text"
        else:
            old_targets = [n for n in previous if n.get("bounds") == bounds]
            candidates = [n for n in editors if n.get("bounds") == bounds]
            selector = "target_bounds"
        if len(old_targets) > 1:
            return unavailable("UI_TARGET_AMBIGUOUS", "输入目标不唯一，不能用其他输入框的内容确认此次输入")
        if old_targets:
            old = old_targets[0]
            if old.get("id"):
                selector = "target_id"
                candidates = [n for n in editors if n.get("id") == old["id"]]
            elif old.get("bounds"):
                selector = "target_bounds"
                candidates = [n for n in editors if n.get("bounds") == old["bounds"]]
    else:
        candidates = [n for n in editors if n.get("focused")]
        selector = "focused_editable"
        if not candidates:
            candidates = editors
            selector = "unique_editable"
    if len(candidates) != 1:
        return unavailable("UI_TARGET_AMBIGUOUS" if candidates else "UI_TARGET_NOT_FOUND",
                           "无法唯一确认输入目标，不能据其他输入框的内容判断成功或失败")
    actual = candidates[0].get("text")
    if not isinstance(actual, str):
        return unavailable("UI_TARGET_TEXT_UNAVAILABLE", "已找到输入目标，但无障碍未暴露其文本，无法独立验证")
    matched = actual == expected
    return {"verified": matched, "valueInBox": [actual], "verification": {
        "status": "completed", "source": "ui_tree", "selector": selector,
        "reasonCode": "UI_TARGET_VALUE_MATCH" if matched else "UI_TARGET_VALUE_MISMATCH"}}


async def _observe_tree(password: str, device_id: str | None, deadline: float) -> dict:
    """Bound the whole read, including socket writes and reconnect waiting."""
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise UIObservationError("read_tree", "UI_TREE_TIMEOUT", "界面取树超时：验证预算已用尽", True)
    try:
        data = await asyncio.wait_for(_tree(password, device_id), remaining)
        _require_root(data, "验证取树")
        return data
    except asyncio.TimeoutError:
        raise UIObservationError("read_tree", "UI_TREE_TIMEOUT", "界面取树超时：已达到验证预算", True) from None
    except Exception as exc:
        if not isinstance(exc, ToolError):
            log.error("UI observation failed at read_tree (%s)", type(exc).__name__)
        raise UIObservationError("read_tree", "UI_TREE_UNAVAILABLE",
                                 "界面取树失败：" + _safe_ui_reason(exc, password)) from None


async def _poll_stable_tree(
    password: str,
    device_id: str | None,
    before_sig: str | None,
    t0: float,
    timeoutMs: float,
    poll_interval: float = 0.15,
    first_delay: float = 0.1,
) -> tuple[dict | None, int, UIObservationError | None]:
    """操作后短轮询 UI 树: 严格防抖收敛检查, 直到界面完全稳定无变化或超时。

    防抖策略:
    - 首次观察约100ms；未变化立即返回，变化后每约150ms检测稳定。
    - 所有取树、设备写入、等待重连和轮询间隔共享 deadline，不额外等待设备默认30秒。
    - 若 UI 发生变化，直到连续两次抓取一致或预算用尽；未收敛时保留最后有效树并明确标记。
    """
    deadline = t0 + max(0.0, timeoutMs / 1000.0)
    after = None
    last_sig = before_sig
    has_changed = False
    initial_wait = min(max(0, first_delay), max(0, deadline - time.monotonic()))
    if initial_wait:
        await asyncio.sleep(initial_wait)

    while True:
        if time.monotonic() >= deadline:
            err = None
            if after is None:
                err = UIObservationError("read_tree", "UI_TREE_TIMEOUT", "界面取树超时：验证预算已用尽", True)
            elif has_changed:
                err = UIObservationError("stability", "UI_NOT_STABLE", "验证预算内界面持续变化，返回最后一次有效界面", True)
            return after, int((time.monotonic() - t0) * 1000), err
        try:
            candidate = await _observe_tree(password, device_id, deadline)
        except UIObservationError as exc:
            return after, int((time.monotonic() - t0) * 1000), exc

        try:
            after_sig = _snap_sig(_snapshot_of(candidate))
        except Exception as exc:
            log.error("UI observation failed at snapshot (%s)", type(exc).__name__)
            err = UIObservationError("snapshot", "UI_SNAPSHOT_FAILED", "界面已读取，但验证快照生成失败")
            return after, int((time.monotonic() - t0) * 1000), err
        after = candidate

        if before_sig is None:
            return after, int((time.monotonic() - t0) * 1000), None

        if after_sig != last_sig:
            # 界面相比上一次轮询仍在发生变动 (可能在转场或加载中)
            has_changed = True
            last_sig = after_sig
        else:
            # 界面相比上一次轮询没有变化
            # 首次与操作前相同，或变化后的连续两次相同，都可以立即返回。
            return after, int((time.monotonic() - t0) * 1000), None
        remaining = deadline - time.monotonic()
        if remaining > 0:
            await asyncio.sleep(min(max(0.001, poll_interval), remaining))


async def _act(
    password: str,
    device_id: str | None,
    action: str,
    params: dict,
    diff_parts: str | None = DIFF_PARTS_DEFAULT,
    settle_ms: int | None = None,
    timeout: float | None = None,
    label: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """执行操作; diff_parts 非空时自动"操作前取树 -> 操作 -> 轮询等变动并附 diff"。

    label: 对 Agent 呈现的 action 名(如 tap)。
    timeoutMs: 操作后等待界面变动的超时毫秒数(默认 2000ms; 变动立即返回, 超时未变返回无变化)。
    """
    parts = _parts(diff_parts)
    before = None
    if parts:
        try:
            before = await _tree(password, device_id)
        except ToolError:
            before = None
    resp = await manager.send(device_id, action, params, password, timeout=timeout, raw=True)
    data = resp.get("data") or {}
    wired = bool(label) and label != action
    result: dict = {"ok": True, "action": label or action}
    if isinstance(data, dict) and data:
        result["data"] = data
    msg = resp.get("message")
    if wired:
        sx, sy = params.get("startX"), params.get("startY")
        if sx is not None and sy is not None:
            result["message"] = f"已点击 ({float(sx):.0f}, {float(sy):.0f})"
        else:
            result["message"] = f"{label} 完成"
    elif msg:
        result["message"] = msg
    if parts and before is not None:
        device = manager.pick(device_id)
        before_snap = _snapshot_of(before)
        before_sig = _snap_sig(before_snap)
        _remember(device, before)

        if settle_ms and settle_ms > 0:
            await asyncio.sleep(settle_ms / 1000)

        t0 = time.monotonic()
        after, waited_ms, err = await _poll_stable_tree(password, device_id, before_sig, t0, float(timeoutMs))
        if err:
            result["diffError"] = str(err)

        if after is not None:
            _remember(device, after)
            diff = _diff_snaps(before_snap, _snapshot_of(after), parts, max(waited_ms, 1))
            result["diff"] = diff
            if waited_ms > 0:
                result["waitedMs"] = waited_ms
            if diff.get("noChange"):
                result["hint"] = "当前界面组件无变化。可调 diff_tree(timeoutSeconds=3.0) 等待或 take_screenshot 复核。"
    return json.dumps(result, ensure_ascii=False)


@named_tool()
async def list_devices() -> str:
    """按客户端名称列出在线、待授权和需升级状态；多台时用 client_name 选择。"""
    return json.dumps(manager.public_list(), ensure_ascii=False)


async def create_pairing_code(device_id: str, ttlSeconds: int = 600) -> str:
    """兼容管理员恢复入口：为旧客户端设备 ID 签发一次性配对码，默认10分钟有效。

    App42正常使用 request_device_authorization，由手机拥有者核对并允许，无需手填码。

    配对码仅适用于此 device_id；请核对手机上的 ID。已配对设备使用私有身份凭证重连，不重新配对。
    此工具与其他 MCP 工具一样受管理员 Bearer 令牌保护。
    """
    try:
        return json.dumps(manager.identities.issue_code(device_id, ttlSeconds), ensure_ascii=False)
    except IdentityError as exc:
        raise ToolError(exc.message) from None


@named_tool()
async def request_device_authorization(device_id: str | None = None, ttlSeconds: int = 120, retry: bool = False) -> str:
    """首次连接时请求手机弹出授权窗口。向拥有者展示返回的8位校验码，核对一致后在手机点允许。

    已记住的设备后续不重复授权；有效请求重复调用会复用，不反复弹窗。
    拒绝/过期后仅在拥有者明确希望重新授权时传 retry=True；Agent不能替代手机批准。
    """
    if device_id in manager.devices and manager.devices[device_id].alive:
        return json.dumps({"clientName": manager.devices[device_id].info.get("clientName"), "status": "approved", "alreadyAuthorized": True,
                           "message": "设备已授权，无需重复确认"}, ensure_ascii=False)
    try:
        request = manager.authorizations.begin(device_id, ttlSeconds, retry)
        return json.dumps(manager.authorizations.snapshot(request), ensure_ascii=False)
    except IdentityError as exc:
        raise ToolError(exc.message) from None


@named_tool()
async def get_device_authorization(request_id: str, waitTimeoutMs: int = 0) -> str:
    """查询首次授权状态，可等待最多30秒；pending/approved/denied/expired/disconnected。"""
    try:
        return json.dumps(await manager.authorizations.query(request_id, max(0, waitTimeoutMs)), ensure_ascii=False)
    except IdentityError as exc:
        raise ToolError(exc.message) from None


async def _get_ui_tree(
    password: str,
    cleanNoise: bool = True,
    maxNodes: int = 0,
    mode: str = "full",
    device_id: str | None = None,
) -> str:
    """取前台包名 + 完整控件树(内部使用)。"""
    data = await _app_tree(password, device_id)
    if _root_is_empty(data.get("root")):
        data["a11yEmpty"] = True
        data["hint"] = _A11Y_EMPTY_HINT.format(pkg=data.get("packageName") or "未知")
        return json.dumps(data, ensure_ascii=False)
    if isinstance(data.get("root"), dict):
        _remember(manager.pick(device_id), data)
    if cleanNoise and isinstance(data.get("root"), dict):
        data["root"] = slim_tree(data["root"])
    if mode == "interactive" and isinstance(data.get("root"), dict):
        before = _count_nodes(data["root"])
        data["root"] = _prune_plain(data["root"])
        data["nodesBeforePrune"] = before
        data["nodes"] = _count_nodes(data["root"])
    if maxNodes > 0 and isinstance(data.get("root"), dict):
        total = _count_nodes(data["root"])
        if total > maxNodes:
            data["root"] = _truncate(data["root"], [maxNodes])
            data["totalNodes"] = total
            data["truncated"] = True
    return json.dumps(data, ensure_ascii=False)


@named_tool()
async def diff_tree(
    password: str,
    timeoutSeconds: float = 0,
    full: bool = False,
    diffParts: str = "added,removed,changed",
    limit: int = 0,
    device_id: str | None = None,
) -> str:
    """获取/对比界面控件树: 首次调用或传 full=True 返回完整控件树(fullUiTree); 后续操作后对比变动(added/removed/changed)。

    - 初次使用: 直接调 diff_tree() 返回当前界面控件树(fullUiTree)；
    - 操作后对比: 传 timeoutSeconds>0(如 3.0) 等待界面变动并返回 diff；
    - 界面动态变化/需看全景: 传 full=True 强制在返回中附带当前界面完整控件树(fullUiTree)；
    - 连续 2 次无变化也会自动附带 fullUiTree。
    """
    parts = _parts(diffParts, "added,removed,changed")
    device = manager.pick(device_id)
    old = device.snapshots[-1] if device.snapshots else None
    t0 = time.monotonic()
    waited_ms = 0

    if timeoutSeconds > 0 and old is not None:
        old_sig = _snap_sig(old)
        while True:
            data = await _tree(password, device_id)
            snap = _snapshot_of(data)
            if _snap_sig(snap) != old_sig:
                waited_ms = int((time.monotonic() - t0) * 1000)
                break
            if time.monotonic() - t0 >= timeoutSeconds:
                waited_ms = int((time.monotonic() - t0) * 1000)
                break
            await asyncio.sleep(0.2)
    else:
        data = await _tree(password, device_id)
        snap = _snapshot_of(data)

    # Agent 主动调用计数累加 (其它工具内部追加的 diff 不会碰这个计数器)
    device.manual_diff_streak += 1

    if old is None:
        root = data.get("root") or {}
        _remember(device, data)
        return json.dumps(
            {
                "ok": True,
                "comparedAgoMs": None,
                "packageName": snap.get("packageName"),
                "screen": snap.get("screen"),
                "fullUiTree": slim_tree(root),
                "message": (
                    "已获取当前界面控件树(fullUiTree)。"
                    "从中读取目标组件的 text / desc / bounds，使用 tap(text=...) 或 type_into(...) 操作；"
                    "操作完成后调用 diff_tree(timeoutSeconds=3.0) 查看界面变动。"
                ),
            },
            ensure_ascii=False,
        )
    since = int(time.time() * 1000) - int(old.get("at") or 0)
    diff = _diff_snaps(old, snap, parts, since)
    if limit > 0:
        for key in ("added", "removed", "changed"):
            if isinstance(diff.get(key), list):
                diff[key] = diff[key][:limit]
    _remember(device, data)

    out = {
        "ok": True,
        "comparedAgoMs": since,
        "packageName": snap.get("packageName"),
        "screen": snap.get("screen"),
        "diff": diff,
    }
    if waited_ms > 0:
        out["waitedMs"] = waited_ms

    if not diff.get("noChange"):
        # 界面有变化：清零连续无变化计数器
        device.manual_diff_streak = 0
    else:
        # 界面无变化
        if not full and device.manual_diff_streak < 2:
            out["hint"] = "当前界面组件无变化。若需获取当前完整树可传 full=True。"

    if full or (diff.get("noChange") and device.manual_diff_streak >= 2):
        root = data.get("root") or {}
        out["fullUiTree"] = slim_tree(root)
        if full:
            out["hint"] = "已按 full=True 附带完整控件树(fullUiTree)。"
        else:
            out["hint"] = "连续 2 次检查界面无变化，已附带完整控件树(fullUiTree)。"
        device.manual_diff_streak = 0

    return json.dumps(out, ensure_ascii=False)


async def _find_node(
    password: str,
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    className: str | None = None,
    clickable: bool | None = None,
    limit: int = 30,
    device_id: str | None = None,
) -> str:
    """按关键字查控件, 只回紧凑匹配列表(查控件首选, 减少返回完整控件树所需的数据量)。text/desc 同时匹配 text/desc(子串); 也可用 id/className/clickable。节点不可点时用 clickableBounds 去 tap; 屏外匹配也列出并带 offscreen=true。"""
    target_text = text if text is not None else desc
    if all(v is None for v in (target_text, id, className, clickable)):
        raise ToolError("至少提供 text / desc / id / className / clickable 之一")
    data = await _app_tree(password, device_id)
    root = _require_root(data, "find_node")
    _remember(manager.pick(device_id), data)
    screen = _screen_rect(root)
    hits = _collect_hits(slim_tree(root), target_text, id, className, clickable)
    out = {
        "packageName": data.get("packageName"),
        "screen": [screen[2], screen[3]],
        "matched": len(hits),
        "returned": min(len(hits), limit),
        "nodes": hits[:limit],
    }
    if len(hits) > limit:
        out["truncated"] = True
    off = sum(1 for h in hits if h.get("offscreen"))
    if off:
        out["offscreenMatched"] = off
        out["tip"] = (
            f"{off} 个匹配在屏幕外(被屏幕或滚动容器裁掉、或尺寸非法): 对着它点是无障碍点击的空操作。"
            "直接 click_node(text=...) 即可 —— 它会自己把目标滚进可视区再点(结果里有 scrolledTimes); "
            "也可以用 swipe_direction 自己滚, 然后重新 find_node 取新坐标。"
        )
    return json.dumps(out, ensure_ascii=False)


async def wait_for(
    password: str,
    text: str | None = None,
    id: str | None = None,
    className: str | None = None,
    timeoutMs: int = 6000,
    pollMs: int = 500,
    device_id: str | None = None,
) -> str:
    """轮询等待指定控件出现(text/id/className)。"""
    if all(v is None for v in (text, id, className)):
        raise ToolError("至少提供 text / id / className 之一")
    t0 = time.monotonic()
    deadline = t0 + max(0.5, timeoutMs / 1000)
    last_pkg = None
    first = True
    while True:
        data = await _app_tree(password, device_id)
        root = data.get("root") if isinstance(data, dict) else None
        if first and not isinstance(root, dict):
            raise _a11y_empty(data, "wait_for")  # 空树不是"还没出现", 直接说清原因
        first = False
        if isinstance(root, dict):
            last_pkg = data.get("packageName")
            hits = _collect_hits(slim_tree(root), text, id, className, limit=1)
            if hits:
                _remember(manager.pick(device_id), data)
                return json.dumps(
                    {"found": True, "waitedMs": int((time.monotonic() - t0) * 1000),
                     "packageName": last_pkg, "node": hits[0]},
                    ensure_ascii=False,
                )
        if time.monotonic() >= deadline:
            return json.dumps(
                {"found": False, "waitedMs": int((time.monotonic() - t0) * 1000), "packageName": last_pkg,
                 "hint": "超时未出现。可用 diff_tree(full=True) 或 take_screenshot 查看当前界面"},
                ensure_ascii=False,
            )
        await asyncio.sleep(max(0.15, pollMs / 1000))


async def _click_node(
    password: str,
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    className: str | None = None,
    bounds: str | None = None,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
) -> str:
    """无障碍点击控件(text/desc/id/className/bounds 定位, 推荐先 find_node 拿 bounds)。默认回 diff; noChange=true 说明没生效(部分自定义控件不响应无障碍点击) -> 换 tap。目标在滚动容器外会先自动滚进来(scrolledTimes), 滚不进来回 ok=false。"""
    eff_text = text if text is not None else desc
    params = {k: v for k, v in {"text": eff_text, "desc": desc, "id": id, "className": className, "bounds": bounds}.items() if v is not None}
    if not params:
        raise ToolError("至少提供 text / desc / id / className / bounds 之一")
    scrolled = 0
    note = None
    if bounds is None:
        view = await _scroll_into_view(password, device_id, eff_text, id, className)
        scrolled = view["scrolledTimes"]
        if not view["ok"]:
            if view.get("node") is not None:
                # 树里找到了、但滚不进可视区: 硬点必然是空操作(界面不变却回 clicked=true), 直接说清
                return json.dumps(
                    {"ok": False, "action": "click_node", "params": params, "scrolledTimes": scrolled,
                     "node": view["node"], "message": view["message"]},
                    ensure_ascii=False,
                )
            # 树里压根没有这个目标: 不拦, 交给 App 自己匹配(它的树可能比服务端这份更全)
            note = "目标不在服务端这份树里, 已直接交给 App 点(它自己的匹配可能更全)"
    out = await _act(password, device_id, "click_node", params, diffParts)
    if scrolled or note:
        payload = json.loads(out)
        if scrolled:
            payload["scrolledTimes"] = scrolled
            payload["scrolledNote"] = f"目标原先在滚动容器的可视区外, 已先滚动 {scrolled} 次再点"
        if note:
            payload["scrollNote"] = note
        out = json.dumps(payload, ensure_ascii=False)
    return out


def _start_end(prefix: str, text: str | None, id: str | None, bounds: str | None) -> dict:
    """组装文档里的 startText/startId/startBounds (或 end*) 三件套。"""
    out = {}
    if text is not None:
        out[f"{prefix}Text"] = text
    if id is not None:
        out[f"{prefix}Id"] = id
    if bounds is not None:
        out[f"{prefix}Bounds"] = bounds
    return out


async def swipe_direction(
    password: str,
    direction: str = "up",
    distanceRatio: float = 0.5,
    durationMs: int = 300,
    longPressMs: int = 0,
    pauseMs: int = 100,
    startText: str | None = None,
    startId: str | None = None,
    startBounds: str | None = None,
    endText: str | None = None,
    endId: str | None = None,
    endBounds: str | None = None,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """按方向滑动(默认向上)，可限定在控件内(text/id/bounds)。timeoutMs 为操作后等待界面变动的超时毫秒数(默认 2000ms，发现变动立即返回)。"""
    if direction not in ("up", "down", "left", "right"):
        raise ToolError("direction 必须是 up / down / left / right")
    params = {
        "direction": direction,
        "distanceRatio": distanceRatio,
        "durationMs": durationMs,
        "longPressMs": longPressMs,
        "pauseMs": pauseMs,
    }
    params.update(_start_end("start", startText, startId, startBounds))
    params.update(_start_end("end", endText, endId, endBounds))
    return await _act(password, device_id, "swipe_direction", params, diffParts, timeoutMs=timeoutMs)


async def swipe_coordinates(
    password: str,
    startX: float | None = None,
    startY: float | None = None,
    endX: float | None = None,
    endY: float | None = None,
    startText: str | None = None,
    startId: str | None = None,
    startBounds: str | None = None,
    endText: str | None = None,
    endId: str | None = None,
    endBounds: str | None = None,
    durationMs: int = 300,
    longPressMs: int = 0,
    pauseMs: int = 100,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """按坐标滑动 / 控件间拖拽 / 长按拖动。timeoutMs 为操作后等待界面变动的超时毫秒数(默认 2000ms，发现变动立即返回)。"""
    params = {"durationMs": durationMs, "longPressMs": longPressMs, "pauseMs": pauseMs}
    coords = (startX, startY, endX, endY)
    if all(v is not None for v in coords):
        params.update({"startX": startX, "startY": startY, "endX": endX, "endY": endY})
    elif any(v is not None for v in coords):
        raise ToolError("startX/startY/endX/endY 要么都给, 要么都不给 (不给时用 start*/end* 指定控件)")
    if startText is None and startId is None and startBounds is None and "startX" not in params:
        raise ToolError("请给出起点: startX/startY 或 startText/startId/startBounds")
    if endText is None and endId is None and endBounds is None and "endX" not in params:
        raise ToolError("请给出终点: endX/endY 或 endText/endId/endBounds")
    params.update(_start_end("start", startText, startId, startBounds))
    params.update(_start_end("end", endText, endId, endBounds))
    return await _act(password, device_id, "swipe_coordinates", params, diffParts, timeoutMs=timeoutMs)


def _center(bounds: str) -> tuple[float, float]:
    """把 "[left,top][right,bottom]" 解析成中心点。"""
    m = re.match(r"\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]\s*\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]", bounds or "")
    if not m:
        raise ToolError(f'bounds 格式应为 "[left,top][right,bottom]", 收到: {bounds!r}')
    left, top, right, bottom = (int(v) for v in m.groups())
    return (left + right) / 2, (top + bottom) / 2


def _parse_tap_target(item) -> dict:
    """将批量点击 targets 中的元素标准化为 {text/desc/id/bounds/x/y} 字典。"""
    if isinstance(item, dict):
        return item
    if isinstance(item, (list, tuple)):
        if len(item) == 2 and all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in item):
            return {"x": float(item[0]), "y": float(item[1])}
        raise ToolError(f"targets 中的坐标数组应为 [x, y] 两个数字, 收到: {item!r}")
    if isinstance(item, str):
        s = item.strip()
        if not s:
            raise ToolError("targets 中不能包含空字符串")
        if _BOUNDS_RE.match(s):
            return {"bounds": s}
        return {"text": s}
    raise ToolError(f"targets 元素格式不支持: {item!r} (支持 dict / [x, y] / bounds或text字符串)")


async def _resolve_tap_coords(
    password: str,
    device_id: str | None,
    *,
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    bounds: str | None = None,
    x: float | None = None,
    y: float | None = None,
    cached_tree: dict | None = None,
) -> tuple[float, float, dict | None]:
    """解析单个点击目标的物理中心坐标 (x, y), 并返回复用的树缓存。"""
    if x is not None and y is not None:
        return float(x), float(y), cached_tree

    target_bounds = bounds
    eff_text = text if text is not None else desc
    tree_payload = cached_tree

    if not target_bounds and (eff_text or id):
        if tree_payload is None:
            tree_payload = await _tree(password, device_id)
        root = tree_payload.get("root") or {}
        node, _ = _first_match(slim_tree(root), eff_text, id)
        if node is None:
            raise ToolError(f"在当前屏幕控件树中未找到匹配的组件 (text/desc={eff_text!r}, id={id!r})")
        target_bounds = node.get("bounds") or node.get("clickableBounds")
        if not target_bounds:
            raise ToolError("目标组件找到了，但未提供有效的 bounds 坐标")

    if target_bounds:
        cx, cy = _center(target_bounds)
        return float(cx), float(cy), tree_payload

    raise ToolError("请提供点击目标: text/desc/id、bounds(\"[l,t][r,b]\") 或绝对坐标 x/y")


async def _tap_batch(
    password: str,
    targets: list,
    durationMs: int,
    diffParts: str,
    device_id: str | None,
    timeoutMs: int,
) -> str:
    """依次点击多个目标，每次点击后调用 _poll_stable_tree 等待组件不再变化再继续下一步。"""
    if not targets:
        raise ToolError("targets 不能为空")

    parts = _parts(diffParts)
    device = manager.pick(device_id)
    initial_before = None
    if parts:
        try:
            initial_before = await _tree(password, device_id)
        except ToolError:
            pass

    if initial_before is not None:
        _remember(device, initial_before)

    current_tree = initial_before
    steps_info: list[dict] = []
    t_batch_start = time.monotonic()

    for idx, raw_item in enumerate(targets, 1):
        spec = _parse_tap_target(raw_item)
        try:
            tx, ty, current_tree = await _resolve_tap_coords(
                password,
                device_id,
                text=spec.get("text"),
                desc=spec.get("desc"),
                id=spec.get("id"),
                bounds=spec.get("bounds"),
                x=spec.get("x"),
                y=spec.get("y"),
                cached_tree=current_tree,
            )
            params = {
                "startX": tx,
                "startY": ty,
                "endX": tx,
                "endY": ty,
                "durationMs": durationMs,
                "longPressMs": 0,
                "pauseMs": 0,
            }
            await manager.send(device_id, "swipe_coordinates", params, password, raw=True)
        except ToolError as exc:
            if idx == 1:
                raise
            raise ToolError(f"批量点击第 {idx}/{len(targets)} 步失败 (前 {idx - 1} 步已完成): {exc}") from exc

        before_sig = _snap_sig(_snapshot_of(current_tree)) if parts and current_tree is not None else None
        after, waited_ms, err = None, 0, None
        if parts:
            t0 = time.monotonic()
            after, waited_ms, err = await _poll_stable_tree(password, device_id, before_sig, t0, float(timeoutMs))
        else:
            # Semantic targets are resolved against the current page when
            # needed; do not reuse a tree from before the previous click.
            current_tree = None

        step_entry: dict = {
            "step": idx,
            "x": round(tx, 1),
            "y": round(ty, 1),
            "waitedMs": waited_ms,
        }
        if err:
            step_entry["diffError"] = str(err)
        if after is not None:
            _remember(device, after)
            after_sig = _snap_sig(_snapshot_of(after))
            step_entry["noChange"] = bool(before_sig is not None and after_sig == before_sig)
            current_tree = after
        steps_info.append(step_entry)

    total_waited_ms = int((time.monotonic() - t_batch_start) * 1000)
    result: dict = {
        "ok": True,
        "action": "tap",
        "batch": True,
        "totalSteps": len(targets),
        "completedSteps": len(steps_info),
        "totalWaitedMs": total_waited_ms,
        "steps": steps_info,
        "message": f"已完成连续 {len(steps_info)} 次点击",
    }
    if parts and initial_before is not None and current_tree is not None:
        result["diff"] = _diff_snaps(
            _snapshot_of(initial_before),
            _snapshot_of(current_tree),
            parts,
            max(total_waited_ms, 1),
        )
    return json.dumps(result, ensure_ascii=False)


async def tap(
    password: str,
    text: str | None = None,
    desc: str | None = None,
    id: str | None = None,
    bounds: str | None = None,
    x: float | None = None,
    y: float | None = None,
    targets: list | None = None,
    durationMs: int = 60,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """点击屏幕控件或指定坐标；支持传 targets 列表依次连续点击并自动等待每次点击后界面稳定不再变化。

    - text/desc/id: 定位组件并点击其中心点
    - bounds: 目标区域 "[left,top][right,bottom]"，点击其中心点
    - x, y: 屏幕绝对物理坐标
    - targets: 批量连续点击目标列表 (可选)，每项支持 {"text"/"desc"/"id"/"bounds"/"x"/"y"}、[x, y] 或 text/bounds 字符串；
      每次点击后通过 _poll_stable_tree 等待组件不再变化再执行下一次点击
    - timeoutMs: 单次点击后等待界面变动并收敛稳定的超时毫秒数(默认 2000ms)
    """
    if targets is not None:
        return await _tap_batch(password, targets, durationMs, diffParts, device_id, timeoutMs)

    tx, ty, _ = await _resolve_tap_coords(
        password, device_id, text=text, desc=desc, id=id, bounds=bounds, x=x, y=y
    )
    params = {
        "startX": tx,
        "startY": ty,
        "endX": tx,
        "endY": ty,
        "durationMs": durationMs,
        "longPressMs": 0,
        "pauseMs": 0,
    }
    return await _act(password, device_id, "swipe_coordinates", params, diffParts, label="tap", timeoutMs=timeoutMs)


async def scroll_action(
    password: str,
    direction: str = "up",
    targetText: str | None = None,
    targetDesc: str | None = None,
    targetId: str | None = None,
    targetClassName: str | None = None,
    clickOnFound: bool = True,
    clickMethod: str = "auto",
    collectContent: bool = False,
    collectFilter: str = "all",
    containerBounds: str | None = None,
    timeoutSeconds: float = 5.0,
    distanceRatio: float = 0.4,
    durationMs: int = 300,
    pauseMs: int = 150,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
) -> str:
    """滑动查找并点击 / 纯滑动遍历 / 长表单内容收集。

    - direction: "up"(手势向上/内容向下滚动, 默认), "down", "left", "right"
    - targetText/targetDesc/targetId: 查找目标组件(命中后按 clickOnFound 动作)
    - clickOnFound: 找到后是否点击(默认 True; 为 False 则滑动直到超时或触底)
    - clickMethod: "auto"(默认), "tap", "click"
    - collectContent: 滑动过程中是否收集出现的全部内容(默认 False)
    - collectFilter: "all"(默认, 归类 inputs/options/texts), "inputs", "options", "texts"
    - containerBounds: 限定滑动区域(如 "[32,400][401,2516]")
    - timeoutSeconds: 滑动超时秒数(默认 5.0 秒)
    - pauseMs: 终点停顿时间(默认 150ms)
    """
    if direction not in ("up", "down", "left", "right"):
        raise ToolError("direction 必须是 up / down / left / right")
    if clickMethod not in ("auto", "tap", "click"):
        raise ToolError("clickMethod 必须是 auto / tap / click")
    if collectFilter not in ("all", "inputs", "options", "texts"):
        raise ToolError("collectFilter 必须是 all / inputs / options / texts")

    start_time = time.monotonic()
    collected_map: dict[tuple, dict] = {}
    steps = 0
    boundary_reached = False
    found = False
    clicked = False
    target_node = None
    applied_method = None
    last_sig = None

    has_target = bool(targetText or targetDesc or targetId or targetClassName)

    # 确定滑动容器矩形
    if containerBounds:
        cl, ct, cr, cb = _rect(containerBounds)
    else:
        dev = manager.pick(device_id)
        sw, sh = (dev.screen if dev.screen and dev.screen[0] else [1080, 2400])
        cl, ct, cr, cb = 0, int(sh * 0.15), sw, int(sh * 0.85)

    span_x = max(30, int((cr - cl) * distanceRatio))
    span_y = max(30, int((cb - ct) * distanceRatio))
    cx = (cl + cr) // 2
    cy = (ct + cb) // 2

    if direction == "up":
        s_x, s_y = cx, cy + span_y // 2
        e_x, e_y = cx, cy - span_y // 2
    elif direction == "down":
        s_x, s_y = cx, cy - span_y // 2
        e_x, e_y = cx, cy + span_y // 2
    elif direction == "left":
        s_x, s_y = cx + span_x // 2, cy
        e_x, e_y = cx - span_x // 2, cy
    else:  # right
        s_x, s_y = cx - span_x // 2, cy
        e_x, e_y = cx + span_x // 2, cy

    def _collect_from(node: dict):
        if not collectContent or not isinstance(node, dict):
            return
        cls = node.get("className") or ""
        txt = node.get("text")
        desc = node.get("desc")
        nid = node.get("id")
        bounds = node.get("bounds")
        is_input = "edittext" in cls.lower() or bool(node.get("editable"))
        is_option = any(w in cls.lower() for w in ("checkbox", "radiobutton", "switch", "checkedtextview"))
        has_text = bool(txt or desc)

        key = (nid or "", cls, txt or "", desc or "")
        if is_input and collectFilter in ("inputs", "all"):
            collected_map[key] = {
                "type": "input", "id": nid, "className": cls,
                "text": txt or "", "hint": node.get("hint") or desc or "", "bounds": bounds
            }
        elif is_option and collectFilter in ("options", "all"):
            collected_map[key] = {
                "type": "option", "id": nid, "className": cls,
                "text": txt or desc or "", "checked": bool(node.get("checked")), "bounds": bounds
            }
        elif has_text and collectFilter in ("texts", "all") and not is_input and not is_option:
            collected_map[key] = {
                "type": "text", "id": nid, "className": cls,
                "text": txt or "", "desc": desc or "", "bounds": bounds
            }
        for kid in node.get("children") or []:
            _collect_from(kid)

    def _find_target_in(node: dict) -> dict | None:
        if not isinstance(node, dict):
            return None
        ok = True
        if targetText:
            tt = targetText.lower()
            t_txt = (node.get("text") or "").lower()
            t_desc = (node.get("desc") or "").lower()
            if tt not in t_txt and tt not in t_desc:
                ok = False
        if ok and targetDesc:
            if targetDesc.lower() not in (node.get("desc") or "").lower():
                ok = False
        if ok and targetId:
            if (node.get("id") or "") != targetId:
                ok = False
        if ok and targetClassName:
            if targetClassName.lower() not in (node.get("className") or "").lower():
                ok = False

        if ok and not node.get("offscreen") and node.get("bounds"):
            r = _rect(node)
            if r and (r[2] - r[0]) > 0 and (r[3] - r[1]) > 0:
                return node

        for kid in node.get("children") or []:
            m = _find_target_in(kid)
            if m is not None:
                return m
        return None

    def _get_sig(node: dict) -> list[str]:
        if not isinstance(node, dict):
            return []
        items = []
        if not node.get("offscreen") and node.get("bounds"):
            items.append(f"{node.get('id')}|{node.get('text')}|{node.get('desc')}|{node.get('bounds')}")
        for kid in node.get("children") or []:
            items.extend(_get_sig(kid))
        return items

    while True:
        # 1. 获取当前树
        tree_payload = await _tree(password, device_id)
        root = tree_payload.get("root") or {}
        slim = slim_tree(root)

        # 2. 收集内容
        if collectContent:
            _collect_from(slim)

        # 3. 检测目标
        if has_target and not found:
            hit = _find_target_in(slim)
            if hit is not None:
                found = True
                target_node = _compact_node(hit)
                if clickOnFound:
                    click_target = hit
                    for kid in hit.get("children") or []:
                        k_cls = (kid.get("className") or "").lower()
                        if any(w in k_cls for w in ("radiobutton", "checkbox", "switch", "button")):
                            if kid.get("bounds"):
                                click_target = kid
                                break
                    nb = click_target.get("bounds") or hit.get("bounds")
                    tcx, tcy = _center(nb)
                    await manager.send(
                        device_id, "swipe_coordinates",
                        {"startX": tcx, "startY": tcy, "endX": tcx, "endY": tcy,
                         "durationMs": 60, "longPressMs": 0, "pauseMs": 0},
                        password,
                    )
                    clicked = True
                    applied_method = "tap"

                    if not collectContent:
                        break
                else:
                    if not collectContent:
                        break

        # 4. 触底/到顶检测
        current_sig = hashlib.sha1(",".join(_get_sig(slim)).encode()).hexdigest()
        if steps > 0 and current_sig == last_sig:
            boundary_reached = True
            break
        last_sig = current_sig

        # 5. 检查是否超时
        now = time.monotonic()
        cost_per_swipe = (durationMs + pauseMs + 100) / 1000
        if (now - start_time) + cost_per_swipe >= timeoutSeconds:
            break

        # 6. 执行单步平稳滑动
        await manager.send(
            device_id, "swipe_coordinates",
            {
                "startX": float(s_x), "startY": float(s_y),
                "endX": float(e_x), "endY": float(e_y),
                "durationMs": durationMs, "longPressMs": 0, "pauseMs": pauseMs,
            },
            password,
        )
        steps += 1
        await asyncio.sleep(0.3)

    elapsed = round(time.monotonic() - start_time, 2)

    # 汇总收集内容
    collected_result = None
    if collectContent:
        raw_list = list(collected_map.values())
        if collectFilter == "all":
            collected_result = {
                "inputs": [x for x in raw_list if x["type"] == "input"],
                "options": [x for x in raw_list if x["type"] == "option"],
                "texts": [x for x in raw_list if x["type"] == "text"],
                "totalCount": len(raw_list),
            }
        else:
            collected_result = raw_list

    res: dict = {
        "ok": True,
        "action": "scroll_action",
        "direction": direction,
        "scrolledTimes": steps,
        "elapsedSeconds": elapsed,
        "boundaryReached": boundary_reached,
    }
    if has_target:
        res["found"] = found
        res["targetNode"] = target_node
        if found:
            res["clicked"] = clicked
            if clicked:
                res["clickMethod"] = applied_method
    if collectContent:
        res["collected"] = collected_result

    if found and clicked:
        res["message"] = f"滑动 {steps} 次后命中目标组件，已通过 {applied_method} 触发单次点击"
    elif found and not clicked:
        res["message"] = f"滑动 {steps} 次后命中目标组件(clickOnFound=False 未触发点击)"
    elif boundary_reached:
        res["message"] = f"滑动 {steps} 次后检测到内容已不再变动(列表已触底或到达边界)"
    else:
        res["message"] = f"滑动 {steps} 次(耗时 {elapsed}s)，达到超时退出"

    return json.dumps(res, ensure_ascii=False)


async def input_text(
    password: str,
    text: str,
    targetText: str | None = None,
    targetId: str | None = None,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
) -> str:
    """把文字写进当前焦点输入框(或 targetText/targetId 指定的目标)。"""
    params = {"text": text}
    if targetText is not None:
        params["targetText"] = targetText
    if targetId is not None:
        params["targetId"] = targetId
    return await _act(password, device_id, "input_text", params, diffParts)


async def type_into(
    password: str,
    text: str,
    bounds: str | None = None,
    targetText: str | None = None,
    targetId: str | None = None,
    clickFirst: bool = True,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """聚焦输入框并输入文本，返回输入结果 (valueInBox/verified)。timeoutMs 为等待界面变动的超时毫秒数(默认 2000ms)。"""
    started = time.monotonic()
    parts = _parts(diffParts)
    verify_input = bool(parts) or _sequence_active.get()
    device = manager.pick(device_id)
    warnings = []
    before = None
    before_snap = None
    target_bounds = bounds
    if parts or (clickFirst and target_bounds is None):
        try:
            before = await _observe_tree(password, device_id, time.monotonic() + max(0, timeoutMs) / 1000)
            if parts:
                before_snap = _snapshot_of(before)
        except Exception as exc:
            issue = exc if isinstance(exc, UIObservationError) else UIObservationError(
                "snapshot", "UI_SNAPSHOT_FAILED", "输入前界面快照生成失败")
            warnings.append({**issue.details(), "stage": "before_tree"})
            before = None
            before_snap = None
    if clickFirst and target_bounds is None and before is not None and (targetText or targetId):
        hits = _collect_hits(before.get("root") or {}, text=targetText, id=targetId, limit=1)
        if hits:
            target_bounds = hits[0].get("bounds") or hits[0].get("clickableBounds")
    if clickFirst and target_bounds:
        cx, cy = _center(target_bounds)
        try:
            await manager.send(
                device_id,
                "swipe_coordinates",
                {"startX": cx, "startY": cy, "endX": cx, "endY": cy, "durationMs": 60, "longPressMs": 0},
                password, retry_connection=False,
            )
        except Exception as exc:
            raise ToolError("type_into 聚焦阶段失败，未发送输入：" + _safe_ui_reason(exc, password)) from None
        await asyncio.sleep(0.25)  # 等聚焦/键盘弹出
    params: dict = {"text": text}
    if targetText is not None:
        params["targetText"] = targetText
    if targetId is not None:
        params["targetId"] = targetId
    input_started = time.monotonic()
    try:
        # A disconnect after sending can mean the input was already applied.
        # Never replay either the focus gesture or the input automatically.
        response = await manager.send(device_id, "input_text", params, password, raw=True, retry_connection=False)
    except Exception as exc:
        raise ToolError("type_into 输入阶段未获成功确认：" + _safe_ui_reason(exc, password) +
                        "；未自动重试，请先检查输入框，避免重复输入") from None
    result: dict = {"ok": True, "action": "type_into", "typed": text, "targetBounds": target_bounds,
                    "inputCompleted": True, "message": "设备报告输入动作执行成功", "verified": None,
                    "verification": {"status": "not_requested"}, "timings": {
                        "preparationMs": int((input_started - started) * 1000),
                        "inputMs": int((time.monotonic() - input_started) * 1000), "verificationMs": 0}}
    if isinstance(response.get("data"), dict):
        result["data"] = _public_input_data(response["data"])
    if warnings:
        result["warnings"] = warnings
    if verify_input:
        t0 = time.monotonic()
        stage = "verification"
        try:
            before_sig = _snap_sig(before_snap) if before_snap else None
            after, waited_ms, err = await _poll_stable_tree(password, device_id, before_sig, t0, float(timeoutMs))
            result["waitedMs"] = waited_ms
            result["verification"] = err.details(partial=after is not None) if err else {"status": "completed"}
            result["verification"]["baselineAvailable"] = before_snap is not None
            if err:
                result["diffError"] = str(err)
            if after is not None:
                check = _verify_input_target(before, after, text, targetText, targetId,
                                             target_bounds if clickFirst else None)
                result["verified"] = check["verified"]
                if "valueInBox" in check:
                    result["valueInBox"] = check["valueInBox"]
                if err:
                    result["verification"]["valueStatus"] = check["verification"]["status"]
                    result["verification"]["valueReasonCode"] = check["verification"]["reasonCode"]
                else:
                    result["verification"].update(check["verification"])
                stage = "diff"
                after_snap = _snapshot_of(after)
                if parts and before_snap is not None:
                    result["diff"] = _diff_snaps(before_snap, after_snap, parts, max(waited_ms, 1))
                elif parts:
                    result["diffError"] = result.get("diffError") or "未取得输入前界面，无法生成前后差异"
                stage = "history"
                _remember(device, after)
        except Exception as exc:
            # The device has already confirmed input. An observation failure
            # must not turn it into a generic tool failure and prompt a replay.
            log.error("type_into post-input processing failed at %s (%s)", stage, type(exc).__name__)
            issue = UIObservationError(stage, "UI_POST_INPUT_FAILED", "输入已完成，但后续" +
                                       {"verification": "验证", "diff": "差异计算", "history": "快照记录"}[stage] + "失败")
            result["diffError"] = str(issue)
            if stage == "verification":
                result["verification"] = issue.details()
            else:
                result["diffStatus"] = issue.details()
        result["waitedMs"] = int((time.monotonic() - t0) * 1000)
        result["timings"]["verificationMs"] = result["waitedMs"]
        if result["verified"] is False:
            result["hint"] = "输入框内容与请求文本不一致，请检查当前内容。"
        elif result["verified"] is None:
            result["hint"] = "无法独立读取输入结果，请先检查当前输入框，勿自动重复输入。"
    result["timings"]["totalMs"] = int((time.monotonic() - started) * 1000)
    return json.dumps(result, ensure_ascii=False)


async def press_key(
    password: str,
    key: str,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """按系统键: back / home / recents / notifications / quick_settings / power / enter。timeoutMs 为等待界面变动的超时毫秒数(默认 2000ms)。"""
    if key not in ("back", "home", "recents", "notifications", "quick_settings", "power", "enter"):
        raise ToolError("key 必须是 back / home / recents / notifications / quick_settings / power / enter")
    return await _act(password, device_id, "press_key", {"key": key}, diffParts, timeoutMs=timeoutMs)


async def open_app(
    password: str,
    packageName: str,
    wait: bool = True,
    device_id: str | None = None,
) -> str:
    """按包名启动应用并切到前台(包名可用 get_installed_apps 查); wait=true 等前台真的切过去。"""
    await manager.send(device_id, "open_app", {"packageName": packageName}, password)
    if not wait:
        return json.dumps({"ok": True, "waited": False}, ensure_ascii=False)
    t0 = time.monotonic()
    deadline = t0 + 8.0
    last = None
    while time.monotonic() < deadline:
        await asyncio.sleep(0.4)
        try:
            data = await _app_tree(password, device_id)
        except Exception:  # 瞬时掉线/超时 -> 继续等
            continue
        last = (data or {}).get("packageName")
        if last == packageName:
            return json.dumps(
                {"ok": True, "foreground": last, "waitedMs": int((time.monotonic() - t0) * 1000)},
                ensure_ascii=False,
            )
    return json.dumps(
        {
            "ok": False,
            "foreground": last,
            "waitedMs": int((time.monotonic() - t0) * 1000),
            "warning": f"前台仍是 {last}, 不是 {packageName} (可能有权限弹窗/启动页挡着, 先看树再决定)",
        },
        ensure_ascii=False,
    )


async def close_app(
    password: str,
    packageName: str,
    force: bool = True,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
    timeoutMs: int = 2000,
) -> str:
    """关闭应用。force=true(默认)强杀；false 软关闭。timeoutMs 为等待界面变动的超时毫秒数(默认 2000ms)。"""
    params = {"packageName": packageName, "force": bool(force)}
    return await _act(
        password,
        device_id,
        "close_app",
        params,
        diffParts,
        settle_ms=1500 if force else None,  # 强杀要走设置页+回桌面, 多等一点再取树
        timeout=max(CMD_TIMEOUT, 45) if force else None,
        timeoutMs=timeoutMs,
    )


async def show_prompt(password: str, message: str, device_id: str | None = None) -> str:
    """在手机上弹一条提示。"""
    return await _call(password, device_id, "show_prompt", {"message": message})


@named_tool()
async def take_screenshot(
    password: str,
    bounds: str | None = None,
    scale: float = 0.5,
    quality: int = 80,
    device_id: str | None = None,
) -> Image:
    """截取当前屏幕图片。传 bounds (如 "[622,484][922,584]") 截局部区域；不传则截整屏。scale 为缩放比例(0.1-1.0)，quality 为 JPEG 质量(1-100)。"""
    eff_scale = 1.0 if bounds else scale
    img, fmt, _meta = await _capture(password, device_id, scale=eff_scale, quality=quality)
    return _screenshot_result(img, bounds, quality)


def _screenshot_result(img, bounds: str | None, quality: int) -> Image:
    if bounds:
        r = _rect(bounds)
        if r:
            cl, ct, cr, cb = r
            w, h = img.size
            cl = max(0, min(w - 1, cl))
            ct = max(0, min(h - 1, ct))
            cr = max(cl + 1, min(w, cr))
            cb = max(ct + 1, min(h, cb))
            img = img.crop((cl, ct, cr, cb))
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=max(1, min(100, int(quality))))
    return Image(data=buf.getvalue(), format="jpeg")


def _get_font(size: int) -> ImageFont.ImageFont | ImageFont.FreeTypeFont:
    for path in (
        "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf",
        "/usr/share/fonts/truetype/freefont/FreeSansBold.ttf",
        "/usr/share/fonts/truetype/liberation/LiberationSans-Bold.ttf",
    ):
        try:
            return ImageFont.truetype(path, size)
        except Exception:
            pass
    return ImageFont.load_default()


def _parse_region(region, w: float, h: float) -> list[float]:
    """解析 region (设备坐标, [l,t,r,b] 或 "[l,t][r,b]"), 并夹到屏幕范围内。"""
    if not region:
        return [0.0, 0.0, float(w), float(h)]
    if isinstance(region, (list, tuple)) and len(region) == 4:
        vals = [float(v) for v in region]
    else:
        txt = str(region).replace("[", " ").replace("]", " ").replace(",", " ")
        try:
            vals = [float(p) for p in txt.split() if p]
        except ValueError:
            vals = []
    if len(vals) != 4:
        raise ToolError("region 需要 4 个数字 [left, top, right, bottom] (设备坐标)")
    l, r = sorted((vals[0], vals[2]))
    t, b = sorted((vals[1], vals[3]))
    l = max(0.0, min(float(w) - 1, l))
    t = max(0.0, min(float(h) - 1, t))
    r = max(l + 1.0, min(float(w), r))
    b = max(t + 1.0, min(float(h), b))
    return [round(l, 1), round(t, 1), round(r, 1), round(b, 1)]


def _draw_grid_overlay(
    img: PILImage.Image,
    rows: int,
    cols: int,
    highlight_block: int | None = None,
    region: list[float] | None = None,
) -> PILImage.Image:
    """画半透明灰网格 + 每块右上角编号; 左下角标出该图对应的设备坐标区域。

    标签放在左下角并先绘制，避免覆盖左上角的网格编号。"""
    w, h = img.size
    block_w = w / cols
    block_h = h / rows
    overlay = PILImage.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)

    line_w = max(2, int(min(w, h) * 0.003))
    for c in range(1, cols):
        x = c * block_w
        draw.line([(x, 0), (x, h)], fill=(128, 128, 128, 150), width=line_w)
    for r in range(1, rows):
        y = r * block_h
        draw.line([(0, y), (w, y)], fill=(128, 128, 128, 150), width=line_w)

    font_size = max(13, int(min(block_w, block_h) * 0.16))
    font = _get_font(font_size)

    if region and len(region) == 4:
        # 设备坐标标签放在左下角并先绘制，随后绘制网格编号
        txt = f"screen-area [{int(region[0])},{int(region[1])},{int(region[2])},{int(region[3])}]"
        bf = _get_font(max(12, int(font_size * 0.62)))
        bl, bt, br, bb = draw.textbbox((0, 0), txt, font=bf)
        bw_, bh_ = (br - bl) + 12, (bb - bt) + 8
        badge = [6, h - bh_ - 6, 6 + bw_, h - 6]
        draw.rectangle(badge, fill=(40, 40, 40, 190), outline=(200, 200, 200, 200), width=1)
        draw.text((12 - bl, badge[1] + 4 - bt), txt, fill=(255, 255, 255, 240), font=bf)

    for b in range(1, rows * cols + 1):
        r, c = divmod(b - 1, cols)
        x_right, y_top = int((c + 1) * block_w), int(r * block_h)
        label = str(b)
        left, top, right, bottom = draw.textbbox((0, 0), label, font=font)
        pad_x = max(5, int(font_size * 0.25))
        pad_y = max(3, int(font_size * 0.15))
        box_w, box_h = (right - left) + pad_x * 2, (bottom - top) + pad_y * 2
        rect = [x_right - box_w - 6, y_top + 6, x_right - 6, y_top + box_h + 6]
        if highlight_block == b:
            fill, border = (70, 130, 180, 200), (255, 255, 255, 240)
        else:
            fill, border = (128, 128, 128, 170), (230, 230, 230, 210)
        draw.rectangle(rect, fill=fill, outline=border, width=1)
        draw.text((rect[0] + pad_x - left, rect[1] + pad_y - top), label, fill=(255, 255, 255, 245), font=font)

    return PILImage.alpha_composite(img.convert("RGBA"), overlay).convert("RGB")


def _jpeg_bytes(img: PILImage.Image, quality: int = 90) -> bytes:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format="JPEG", quality=quality)
    return buf.getvalue()


async def grid_action(
    password: str,
    action: str,
    block_id: int | None = None,
    region: str | list[float] | None = None,
    rows: int = 4,
    cols: int = 4,
    maxWidth: int = 1280,
    diffParts: str = DIFF_PARTS_DEFAULT,
    device_id: str | None = None,
):
    """网格辅助定位操作。action: preview(查看网格) | zoom(放大指定块) | tap(点击指定块中心)。region 为区域坐标 [l,t,r,b]，rows/cols 默认 4x4。"""
    rows = max(1, min(20, int(rows)))
    cols = max(1, min(20, int(cols)))
    total = rows * cols
    act = (action or "").strip().lower()
    device = manager.pick(device_id)

    # 用原图(maxWidth=0)拿基准: App 不缩放时, 图上像素坐标就是设备坐标
    raw_img, _fmt, _meta = await _capture(password, device_id, scale=1.0, quality=95)  # 网格一律用原图算坐标
    iw, ih = float(raw_img.width), float(raw_img.height)
    if device.screen and device.screen[0] and device.screen[1]:
        W, H = float(device.screen[0]), float(device.screen[1])
    else:
        W, H = iw, ih
        device.screen = [int(W), int(H)]
    sx, sy = iw / W, ih / H  # 设备坐标 -> 原图像素

    L, T, R, B = _parse_region(region, W, H)
    bw, bh = (R - L) / cols, (B - T) / rows

    def _crop_box(reg: list[float]) -> tuple[int, int, int, int]:
        return (
            max(0, int(reg[0] * sx)),
            max(0, int(reg[1] * sy)),
            min(int(iw), max(1, int(reg[2] * sx))),
            min(int(ih), max(1, int(reg[3] * sy))),
        )

    def _preview(reg: list[float], highlight: int | None = None) -> PILImage.Image:
        img = raw_img.crop(_crop_box(reg)).convert("RGB")
        if maxWidth and img.width > maxWidth:
            ratio = maxWidth / img.width
            img = img.resize((maxWidth, max(1, int(round(img.height * ratio)))), PILImage.LANCZOS)
        return _draw_grid_overlay(img, rows, cols, highlight_block=highlight, region=reg)

    def _grid_meta(reg: list[float], kind: str) -> str:
        cell_width = (reg[2] - reg[0]) / cols
        cell_height = (reg[3] - reg[1]) / rows
        centers = []
        for b in range(1, total + 1):
            r, c = divmod(b - 1, cols)
            centers.append(
                {
                    "id": b,
                    "deviceCenter": [round(reg[0] + (c + 0.5) * cell_width, 1), round(reg[1] + (r + 0.5) * cell_height, 1)],
                }
            )
        return json.dumps(
            {
                "kind": kind,
                "region": reg,
                "screen": [int(W), int(H)],
                "grid": f"{rows}x{cols}",
                "blocks": centers,
                "hint": "使用 run_sequence 的 grid_action 步骤传 action=tap 与 block_id；更精细定位可先 zoom",
            },
            ensure_ascii=False,
        )

    if act in ("tap", "click"):
        if block_id is None or not (1 <= block_id <= total):
            raise ToolError(f"action='tap' 需要 block_id, 范围 1~{total}")
        r, c = divmod(int(block_id) - 1, cols)
        cx, cy = round(L + (c + 0.5) * bw, 1), round(T + (r + 0.5) * bh, 1)
        res = await _act(
            password,
            device_id,
            "swipe_coordinates",
            {"startX": cx, "startY": cy, "endX": cx, "endY": cy, "durationMs": 60, "longPressMs": 0},
            diffParts,
            label="tap",
        )
        try:
            obj = json.loads(res)
        except Exception:
            return res
        obj["gridAction"] = {
            "action": "tap",
            "blockId": int(block_id),
            "row": r + 1,
            "col": c + 1,
            "grid": f"{rows}x{cols}",
            "regionUsed": [L, T, R, B],
            "deviceCenter": [cx, cy],
        }
        return json.dumps(obj, ensure_ascii=False)

    if block_id is not None and not (1 <= block_id <= total):
        raise ToolError(f"block_id 要在 1~{total} 之间")

    if act in ("zoom", "crop", "magnify"):
        if block_id is None:
            raise ToolError(f"action='zoom' 需要 block_id, 范围 1~{total}")
        r, c = divmod(int(block_id) - 1, cols)
        nxt = [round(L + c * bw, 1), round(T + r * bh, 1), round(L + (c + 1) * bw, 1), round(T + (r + 1) * bh, 1)]
        img = _preview(nxt)
        return [
            Image(data=_jpeg_bytes(img, 92), format="jpeg"),
            TextContent(type="text", text=_grid_meta(nxt, "zoom")),
        ]

    if act in ("preview", "grid", "show"):
        img = _preview([L, T, R, B], highlight=block_id)
        return [
            Image(data=_jpeg_bytes(img, 90), format="jpeg"),
            TextContent(type="text", text=_grid_meta([L, T, R, B], "preview")),
        ]

    raise ToolError(f"未知 action '{action}': 用 preview / zoom / tap")


@named_tool()
async def get_installed_apps(password: str, device_id: str | None = None) -> str:
    """获取设备上已安装应用列表(appName / packageName / isSystemApp), 用来拿包名给 open_app。"""
    return await _call(password, device_id, "get_installed_apps", {}, timeout=max(CMD_TIMEOUT, 25))


# --------------------------------------------------------------------------- #
# Shell 命令、异步后台任务 (Task) 与文件传输
# --------------------------------------------------------------------------- #
def _truncate_output_str(s: str, max_chars: int = 100000) -> str:
    """防止巨量终端输出冲垮 MCP 传输或 Agent 上下文。"""
    if not isinstance(s, str) or len(s) <= max_chars:
        return s
    half = max_chars // 2
    omitted = len(s) - max_chars
    return f"{s[:half]}\n\n[... 服务端保护性截断: 忽略中间 {omitted} 字符以防溢出 ...]\n\n{s[-half:]}"


@named_tool()
async def shell_command(
    password: str,
    command: str,
    useRoot: bool = False,
    timeoutMs: int = 10000,
    isBackground: bool = False,
    device_id: str | None = None,
) -> str:
    """在前台以普通 Shell 或 Root(su) 权限在设备上执行命令行。

    - command: 要执行的 Linux/ADB Shell 命令行字符串
    - useRoot: 是否使用 su (Root 提权) 执行(默认 False)
    - timeoutMs: 超时毫秒数(默认 10000ms；设为 0 或负数表示不设超时，硬超时放宽至 1 小时)
    - isBackground: 是否开启后台 nohup 离线派发(日志写入 /sdcard/control_shell.log 并立刻回包)
    """
    params = {
        "command": command,
        "useRoot": useRoot,
        "timeoutMs": timeoutMs,
        "isBackground": isBackground,
    }
    if isBackground:
        ws_timeout = CMD_TIMEOUT
    elif timeoutMs > 0:
        ws_timeout = max(CMD_TIMEOUT, (timeoutMs / 1000.0) + 5.0)
    else:
        ws_timeout = 3600.0

    resp = await manager.send(device_id, "shell_command", params, password, timeout=ws_timeout, raw=True, allow_failure=True)
    out = {"ok": bool(resp.get("success")), "action": "shell_command"}
    if "message" in resp:
        out["message"] = resp["message"]
    data = resp.get("data")
    if isinstance(data, dict):
        out.update(data)
    out["ok"] = bool(resp.get("success"))
    if isinstance(out.get("stdout"), str):
        out["stdout"] = _truncate_output_str(out["stdout"])
    if isinstance(out.get("stderr"), str):
        out["stderr"] = _truncate_output_str(out["stderr"])
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def run_task(
    password: str,
    command: str,
    taskName: str | None = None,
    useRoot: bool = False,
    device_id: str | None = None,
) -> str:
    """启动一个异步后台任务在设备上执行 Shell / Root 命令。

    - command: 要在后台执行的 Shell/Root 指令
    - taskName: 任务自定义唯一名称(可选，不传则由 App 自动生成)
    - useRoot: 是否使用 su (Root 提权) 执行(默认 False)
    """
    params: dict = {"command": command, "useRoot": useRoot}
    if taskName is not None:
        params["taskName"] = taskName
    resp = await manager.send(device_id, "run_task", params, password, raw=True)
    out = {"ok": True, "action": "run_task"}
    if "message" in resp:
        out["message"] = resp["message"]
    data = resp.get("data")
    if isinstance(data, dict):
        out.update(data)
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def get_task(
    password: str,
    taskName: str,
    waitTimeoutMs: int = 0,
    device_id: str | None = None,
) -> str:
    """获取异步后台任务的状态与输出。

    - waitTimeoutMs: 可选等待超时毫秒数(默认 0 表示立即查询返回)。
      若大于 0 且任务仍在 RUNNING，服务端会在后台每隔 1s 轮询，直到任务完成(COMPLETED/FAILED/KILLED)
      或达到 waitTimeoutMs 超时后返回。极大减少 Agent 端反复轮询与调用开销。

    即读即销特性:
    - 任务运行中 (RUNNING): 返回当前状态及已累积的 stdout/stderr，保留任务。
    - 任务已结束 (COMPLETED / FAILED / KILLED): 返回完整结果与 exitCode，读取后 App 会自动销毁删除该任务及输出存储。
    """
    params = {"taskName": taskName}
    max_wait = max(0.0, float(waitTimeoutMs) / 1000.0)
    start_t = time.monotonic()

    while True:
        resp = await manager.send(device_id, "get_task", params, password, raw=True)
        out = {"ok": True, "action": "get_task"}
        if "message" in resp:
            out["message"] = resp["message"]
        data = resp.get("data")
        if isinstance(data, dict):
            out.update(data)

        status = out.get("status")
        if max_wait <= 0 or status != "RUNNING":
            break

        elapsed = time.monotonic() - start_t
        if elapsed >= max_wait:
            break

        sleep_time = min(1.0, max_wait - elapsed)
        await asyncio.sleep(sleep_time)

    if isinstance(out.get("stdout"), str):
        out["stdout"] = _truncate_output_str(out["stdout"])
    if isinstance(out.get("stderr"), str):
        out["stderr"] = _truncate_output_str(out["stderr"])
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def get_task_list(
    password: str,
    device_id: str | None = None,
) -> str:
    """查询设备上所有正在运行或尚未读取销毁的后台任务列表。"""
    resp = await manager.send(device_id, "get_task_list", {}, password, raw=True)
    out = {"ok": True, "action": "get_task_list"}
    if "message" in resp:
        out["message"] = resp["message"]
    data = resp.get("data")
    if isinstance(data, dict):
        out.update(data)
    elif isinstance(data, list):
        out["tasks"] = data
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def kill_task(
    password: str,
    taskName: str,
    device_id: str | None = None,
) -> str:
    """中止/杀死指定的后台任务。"""
    params = {"taskName": taskName}
    resp = await manager.send(device_id, "kill_task", params, password, raw=True)
    out = {"ok": True, "action": "kill_task", "taskName": taskName}
    if "message" in resp:
        out["message"] = resp["message"]
    data = resp.get("data")
    if isinstance(data, dict):
        out.update(data)
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def push_file(
    password: str,
    remotePath: str,
    content: str,
    isBase64: bool = False,
    device_id: str | None = None,
) -> str:
    """向设备写入/推送文件(支持文本或 Base64 编码的二进制，底层通过分块安全 Shell 写入)。

    - remotePath: 设备上的目标完整绝对路径，例如 /sdcard/Download/script.sh 或 /sdcard/test.txt
    - content: 文件内容字符串(普通文本直接传入；若为二进制/图片请先 Base64 编码并将 isBase64 设为 True)
    - isBase64: 传入的 content 是否已经是 Base64 编码字符串(默认 False)
    """
    if not remotePath.startswith("/"):
        raise ToolError("remotePath 必须是绝对路径(以 / 开头)")

    if isBase64:
        b64_data = content.strip().replace("\n", "").replace("\r", "")
        try:
            raw_len = len(base64.b64decode(b64_data))
        except Exception as e:
            raise ToolError(f"无效的 Base64 内容: {e}")
    else:
        raw_bytes = content.encode("utf-8")
        raw_len = len(raw_bytes)
        b64_data = base64.b64encode(raw_bytes).decode("ascii")

    # 创建目标目录(若需要)
    parent_dir = os.path.dirname(remotePath)
    if parent_dir and parent_dir != "/":
        mkdir_cmd = f"mkdir -p -- {shlex.quote(parent_dir)}"
        await manager.send(
            device_id, "shell_command", {"command": mkdir_cmd, "useRoot": False, "timeoutMs": 5000}, password, raw=True
        )

    chunk_size = 32768
    total_chunks = (len(b64_data) + chunk_size - 1) // chunk_size if b64_data else 1

    if not b64_data:
        cmd = f"> {shlex.quote(remotePath)}"
        await manager.send(
            device_id, "shell_command", {"command": cmd, "useRoot": False, "timeoutMs": 5000}, password, raw=True
        )
    else:
        for i in range(total_chunks):
            chunk = b64_data[i * chunk_size : (i + 1) * chunk_size]
            op = ">" if i == 0 else ">>"
            cmd = f"printf '%s' {shlex.quote(chunk)} | base64 -d {op} {shlex.quote(remotePath)}"
            res = await manager.send(
                device_id, "shell_command", {"command": cmd, "useRoot": False, "timeoutMs": 10000}, password, raw=True
            )
            data = res.get("data", {})
            if data.get("exitCode", 0) != 0:
                err = data.get("stderr") or res.get("message") or "写入失败"
                raise ToolError(f"写入文件第 {i+1}/{total_chunks} 块失败: {err}")

    verify_res = await manager.send(
        device_id, "shell_command", {"command": f"ls -l -- {shlex.quote(remotePath)}", "useRoot": False, "timeoutMs": 5000}, password, raw=True
    )
    v_data = verify_res.get("data", {})
    ls_out = v_data.get("stdout", "").strip()

    out = {
        "ok": True,
        "action": "push_file",
        "remotePath": remotePath,
        "bytesWritten": raw_len,
        "details": ls_out,
        "message": f"成功写入 {raw_len} 字节到 {remotePath}",
    }
    return json.dumps(out, ensure_ascii=False)


@named_tool()
async def pull_file(
    password: str,
    remotePath: str,
    asBase64: bool = False,
    maxBytes: int = 1048576,
    device_id: str | None = None,
) -> str:
    """从设备读取/拉取文件内容(底层通过安全 Shell 实现)。

    - remotePath: 设备上的文件完整绝对路径，例如 /sdcard/Download/test.txt
    - asBase64: 是否强制以 Base64 编码返回内容(默认 False 会尝试解析为 UTF-8 文本；若是二进制或包含非文本字符则自动转为 Base64)
    - maxBytes: 允许拉取的最大字节数(默认 1MB，防止大文件爆显存/上下文)
    """
    if not remotePath.startswith("/"):
        raise ToolError("remotePath 必须是绝对路径(以 / 开头)")

    size_res = await manager.send(
        device_id, "shell_command", {"command": f"wc -c < {shlex.quote(remotePath)}", "useRoot": False, "timeoutMs": 5000}, password, raw=True
    )
    s_data = size_res.get("data", {})
    if s_data.get("exitCode", 0) != 0:
        err = s_data.get("stderr") or "文件不存在或无权访问"
        raise ToolError(f"读取文件失败: {err}")

    try:
        file_size = int(s_data.get("stdout", "0").strip())
    except ValueError:
        file_size = 0

    if file_size > maxBytes:
        raise ToolError(f"文件大小 ({file_size} 字节) 超过了限制 maxBytes ({maxBytes} 字节)")

    read_res = await manager.send(
        device_id, "shell_command", {"command": f"base64 < {shlex.quote(remotePath)}", "useRoot": False, "timeoutMs": 15000}, password, raw=True
    )
    r_data = read_res.get("data", {})
    if r_data.get("exitCode", 0) != 0:
        err = r_data.get("stderr") or "base64 读取失败"
        raise ToolError(f"读取内容失败: {err}")

    b64_raw = r_data.get("stdout", "").strip().replace("\n", "").replace("\r", "")
    try:
        raw_bytes = base64.b64decode(b64_raw)
    except Exception as e:
        raise ToolError(f"解析 Base64 失败: {e}")

    is_b64_result = asBase64
    content_str = ""
    if not asBase64:
        try:
            content_str = raw_bytes.decode("utf-8")
        except UnicodeDecodeError:
            is_b64_result = True
            content_str = b64_raw
    else:
        content_str = b64_raw

    out = {
        "ok": True,
        "action": "pull_file",
        "remotePath": remotePath,
        "size": len(raw_bytes),
        "content": content_str,
        "isBase64": is_b64_result,
        "message": f"成功拉取文件 {remotePath} ({len(raw_bytes)} 字节)",
    }
    return json.dumps(out, ensure_ascii=False)



_sequence_tool_functions = {name: globals()[name] for name in (
    "tap", "swipe_direction", "swipe_coordinates", "input_text", "press_key", "open_app", "close_app",
    "take_screenshot", "type_into", "scroll_action", "wait_for", "show_prompt", "grid_action")}

from sequence_runner import create_step_type
SequenceStep = create_step_type(_sequence_tool_functions)


def _register_grid_query():
    signature = inspect.signature(grid_action, eval_str=True)

    @functools.wraps(grid_action)
    async def query(*args, **kwargs):
        bound = signature.bind(*args, **kwargs)
        bound.apply_defaults()
        if bound.arguments.get("action") not in {"preview", "zoom"}:
            raise ToolError("grid_action 仅支持 preview/zoom；点击请使用 run_sequence 的 grid_action 步骤")
        return await grid_action(*args, **kwargs)

    query.__signature__ = signature.replace(parameters=[p.replace(annotation=Literal["preview", "zoom"])
        if p.name == "action" else p for p in signature.parameters.values()])
    query.__annotations__ = {p.name: p.annotation for p in query.__signature__.parameters.values()}
    query.__doc__ = "查看网格或放大区域，仅支持preview/zoom。点击请放入run_sequence的grid_action步骤。"
    named_tool()(query)


_register_grid_query()


@named_tool()
async def run_sequence(
    password: str,
    steps: Annotated[list[SequenceStep], Field(min_length=1, max_length=50)],
    device_id: str | None = None,
    intervalMs: Annotated[int, Field(ge=0, le=5000, strict=True)] = 100,
    diffMode: Literal["final", "none", "each"] = "final",
    stopOnError: Annotated[bool, Field(strict=True)] = True,
) -> list:
    """串行执行1–50步。steps=[{tool:"tap",args:{x:100,y:200}},...]，参数与直接工具一致。

    密码/客户端名称仅由外层提供；执行前完整校验。支持 tap、swipe_direction、swipe_coordinates、
    input_text、type_into、press_key、open_app、close_app、take_screenshot、scroll_action、wait_for，
    show_prompt、grid_action，以及 wait(args={durationMs:0..15000})。intervalMs=0..5000，默认100，仅相邻非wait步骤间等待。
    diffMode=final/none/each，分别在序列前后/不额外/每步观察；type_into保留独立验证。
    最低App42，兼容的连续操作合并下发；断线或结果未知绝不重放操作。
    返回JSON汇总和截图image内容，失败保留已确认执行结果；stopOnError=false可继续业务失败步骤。
    """
    from sequence_runner import execute
    steps = [step.model_dump() if hasattr(step, "model_dump") else step for step in steps]
    return await execute(sys.modules[__name__], password, steps, device_id, intervalMs, diffMode, stopOnError)


@mcp.custom_route("/health", methods=["GET"])
async def health(_request):
    return JSONResponse({"status": "ok", "devices": manager.public_list()})


@mcp.custom_route("/api/devices/pairing-code", methods=["POST"])
async def pairing_code_endpoint(request):
    try:
        body = await request.json()
        if not isinstance(body, dict):
            raise ValueError("JSON object required")
        result = manager.identities.issue_code(body.get("deviceId"), body.get("ttlSeconds", 600))
        return JSONResponse(result, headers={"Cache-Control": "no-store"})
    except IdentityError as exc:
        return JSONResponse({"success": False, "reasonCode": exc.code, "message": exc.message},
                            status_code=409 if exc.code == "DEVICE_ALREADY_PAIRED" else 400,
                            headers={"Cache-Control": "no-store"})
    except (ValueError, TypeError):
        return JSONResponse({"success": False, "message": "请求须为含 deviceId 的 JSON 对象"},
                            status_code=400, headers={"Cache-Control": "no-store"})


# --------------------------------------------------------------------------- #
# Agent 侧: MCP streamable HTTP + 固定 Bearer 令牌
# --------------------------------------------------------------------------- #
class BearerAuth:
    """为受保护的 HTTP 接口校验 Authorization: Bearer <MCP_TOKEN>。"""

    def __init__(self, app, token: str):
        self.app = app
        self.token = token

    async def __call__(self, scope, receive, send):
        if scope["type"] == "http":
            headers = {k.lower(): v for k, v in scope.get("headers", [])}
            if headers.get(b"authorization", b"").decode() != f"Bearer {self.token}":
                await JSONResponse({"error": "unauthorized"}, status_code=401)(scope, receive, send)
                return
        await self.app(scope, receive, send)


class NameSelectorGuard:
    """Reject cached ID-based calls instead of silently defaulting to another client."""
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope.get("path") != MCP_PATH or scope.get("method") != "POST":
            await self.app(scope, receive, send)
            return
        messages = []
        while True:
            message = await receive()
            messages.append(message)
            if message["type"] != "http.request" or not message.get("more_body", False):
                break
        try:
            body = json.loads(b"".join(message.get("body", b"") for message in messages))
        except (ValueError, TypeError):
            body = None
        if isinstance(body, dict) and body.get("method") == "tools/call":
            parameters = body.get("params")
            arguments = parameters.get("arguments") or {} if isinstance(parameters, dict) else {}
            if isinstance(arguments, dict) and {"device_id", "deviceId"}.intersection(arguments):
                await JSONResponse({"jsonrpc": "2.0", "id": body.get("id"), "error": {
                    "code": -32602, "message": "请选择客户端名称并传 client_name；请刷新 MCP 工具配置后重试"}})(scope, receive, send)
                return
        async def replay():
            return messages.pop(0) if messages else await receive()
        await self.app(scope, replay, send)


def create_app():
    """Build the ASGI app for production and isolated integration checks."""
    inner = mcp.streamable_http_app(
        streamable_http_path=MCP_PATH,
        host=HOST,
        # 允许手机/Agent 从局域网/公网访问
        transport_security=TransportSecuritySettings(enable_dns_rebinding_protection=False),
        # 无状态 + 纯 JSON 响应:
        #   1) 服务重启后客户端手里的旧 mcp-session-id 会 404 "Session not found", 而客户端
        #      往往不重建会话, 于是一直显示"执行中"(请求永远等不到响应) —— 无状态就没有会话可失效;
        #   2) 每次 POST 自成一次请求/响应, 不再有 SSE 长流挂着不收尾的问题。
        # 本服务不需要服务端主动推送通知, 所以这两种简化没有代价。
        stateless_http=True,
        json_response=True,
    )
    inner.router.add_websocket_route(WS_PATH, manager.handle)  # App 的设备 WS 与 MCP 共用同一端口
    return PublicSite(BearerAuth(NameSelectorGuard(inner), MCP_TOKEN))


async def main() -> None:
    logging.basicConfig(
        level=os.environ.get("LOG_LEVEL", "INFO"), format="%(asctime)s %(levelname)s %(name)s %(message)s"
    )
    app = create_app()
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host=HOST,
            port=PORT,
            log_level="warning",
            # App 自己有 JSON 心跳, 协议级 ping 超时放宽, 避免误杀长连接
            ws_ping_interval=20,
            ws_ping_timeout=60,
        )
    )

    log.info("Agent MCP 入口     : http://%s:%d%s  (Bearer 令牌)", HOST, PORT, MCP_PATH)
    log.info("App  设备 WS 入口  : ws://%s:%d%s", HOST, PORT, WS_PATH)
    log.info("设备密钥不落库: 由 Agent 每次调用传入 password, 转发给 App 校验")
    await server.serve()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
