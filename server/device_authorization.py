"""Untrusted waiting sockets are separate from command-capable device sessions."""
from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
import hmac
import json
import secrets
import time

from device_auth import IdentityError, normalize_name


@dataclass
class AuthorizationRequest:
    request_id: str
    session: object
    verification_code: str
    deadline: float
    status: str = "pending"
    changed: asyncio.Event = field(default_factory=asyncio.Event)


@dataclass
class WaitingDevice:
    ws: object
    info: dict
    token_hash: str
    request: AuthorizationRequest | None = None
    timer: asyncio.Task | None = None


class DeviceAuthorizations:
    def __init__(self, identities):
        self.identities = identities
        self.waiting: dict[str, WaitingDevice] = {}
        self.requests: dict[str, AuthorizationRequest] = {}
        self.name_conflicts: dict[str, float] = {}

    def add(self, ws, info, digest):
        device_id = info["deviceId"]
        existing = self.waiting.get(device_id)
        if existing and not hmac.compare_digest(existing.token_hash, digest):
            raise IdentityError("AUTHORIZATION_ID_CONFLICT", "待授权客户端身份冲突，请重新连接")
        name = normalize_name(info.get("clientName", "未命名客户端"))
        self.identities.check_name(name, digest)
        now = time.time()
        self.name_conflicts = {key: expiry for key, expiry in self.name_conflicts.items() if expiry > now}
        if name.casefold() in self.name_conflicts:
            raise IdentityError("CLIENT_NAME_AMBIGUOUS", "同名待授权客户端存在冲突，请修改名称后重连")
        for candidate in list(self.waiting.values()):
            if (normalize_name(candidate.info.get("clientName", "未命名客户端")).casefold() == name.casefold()
                    and not hmac.compare_digest(candidate.token_hash, digest)):
                self.drop(candidate, "ambiguous")
                asyncio.create_task(self._reject_name(candidate))
                if len(self.name_conflicts) >= 128:
                    self.name_conflicts.pop(next(iter(self.name_conflicts)))
                self.name_conflicts[name.casefold()] = now + 120
                raise IdentityError("CLIENT_NAME_AMBIGUOUS", "同名待授权客户端存在冲突，请修改名称后重连")
        old = self.waiting.get(device_id)
        if old and not hmac.compare_digest(old.token_hash, digest):
            raise IdentityError("AUTHORIZATION_ID_CONFLICT", "待授权设备身份冲突，请核对手机显示的设备 ID")
        if old:
            self.drop(old, "disconnected")
            asyncio.create_task(old.ws.close(code=4002, reason="waiting connection replaced"))
        if len(self.waiting) >= 64:
            raise IdentityError("AUTHORIZATION_BUSY", "待授权设备过多，请稍后重试")
        session = WaitingDevice(ws, info, digest)
        self.waiting[device_id] = session
        session.timer = asyncio.create_task(self._expire(session, 600))
        return session

    async def _reject_name(self, session):
        try:
            await session.ws.send_text(json.dumps({"type": "auth_response", "success": False,
                "reasonCode": "CLIENT_NAME_AMBIGUOUS", "message": "同名待授权客户端存在冲突，请修改名称后重连"}, ensure_ascii=False))
            await session.ws.close(code=4003, reason="client name conflict")
        except Exception:
            pass

    def _set_status(self, request, status):
        if request and request.status == "pending":
            request.status = status
            request.changed.set()

    def drop(self, session, status="disconnected"):
        device_id = session.info["deviceId"]
        if self.waiting.get(device_id) is session:
            del self.waiting[device_id]
        self._set_status(session.request, status)
        if session.timer and session.timer is not asyncio.current_task():
            session.timer.cancel()

    async def _expire(self, session, seconds):
        await asyncio.sleep(seconds)
        if self.waiting.get(session.info["deviceId"]) is not session:
            return
        self._set_status(session.request, "expired")
        try:
            await session.ws.send_text(json.dumps({"type": "authorization_expired", "requestId": session.request.request_id if session.request else None,
                                                  "message": "首次授权已过期，请重新连接后重试"}, ensure_ascii=False))
        except Exception:
            pass
        try:
            await session.ws.close(code=4003, reason="authorization expired")
        except Exception:
            pass
        self.drop(session, "expired")

    def public_list(self):
        return [{**{key: value for key, value in session.info.items() if key != "deviceId"}, "online": False, "authenticated": False, "authorizationPending": True,
                 "authorizationStatus": session.request.status if session.request else "waiting"}
                for session in self.waiting.values()]

    def begin(self, device_id, ttl_seconds=120, retry=False):
        if type(ttl_seconds) is not int or not 30 <= ttl_seconds <= 300:
            raise IdentityError("INVALID_AUTHORIZATION_TTL", "授权有效期须为 30–300 秒")
        session = self.waiting.get(device_id)
        if session is None:
            raise IdentityError("DEVICE_NOT_WAITING", "设备不在待授权列表，请先在手机 App 连接服务器")
        current = session.request
        if current and current.status == "pending" and current.deadline <= time.time():
            self._set_status(current, "expired")
        if current and (current.status == "pending" or not retry):
            return current
        for key, request in list(self.requests.items()):
            if request.deadline + 900 < time.time():
                del self.requests[key]
        if len(self.requests) >= 256:
            raise IdentityError("AUTHORIZATION_BUSY", "授权请求过多，请稍后重试")
        request = AuthorizationRequest(secrets.token_urlsafe(18), session, f"{secrets.randbelow(100000000):08d}", time.time() + ttl_seconds)
        session.request = request
        self.requests[request.request_id] = request
        if session.timer:
            session.timer.cancel()
        session.timer = asyncio.create_task(self._expire(session, ttl_seconds))
        asyncio.create_task(self._deliver(request))
        return request

    async def _deliver(self, request):
        if (request.status != "pending" or self.waiting.get(request.session.info["deviceId"]) is not request.session or
                request.session.request is not request):
            return
        try:
            await request.session.ws.send_text(json.dumps({"type": "authorization_request", "requestId": request.request_id,
                "deviceId": request.session.info["deviceId"], "verificationCode": request.verification_code,
                "clientName": request.session.info.get("clientName", "未命名客户端"),
                "expiresAtMs": int(request.deadline * 1000), "agentName": "Agent",
                "message": "请核对手机与 Agent 显示的校验码，确认后允许首次授权"}, ensure_ascii=False))
        except Exception:
            self.drop(request.session)
            try:
                await request.session.ws.close(code=1011, reason="authorization delivery failed")
            except Exception:
                pass

    def snapshot(self, request):
        if request.status == "pending" and request.deadline <= time.time():
            self._set_status(request, "expired")
        result = {"requestId": request.request_id, "clientName": request.session.info.get("clientName", "未命名客户端"),
                  "status": request.status, "expiresAtMs": int(request.deadline * 1000)}
        if request.status == "pending":
            result["verificationCode"] = request.verification_code
            result["message"] = "请设备拥有者核对 App 与 Agent 的校验码，允许后重试操作"
        else:
            result["message"] = {"approved": "设备拥有者已允许，后续凭设备身份自动连接", "denied": "设备拥有者已拒绝授权",
                                 "expired": "授权请求已过期", "disconnected": "待授权连接已断开"}.get(request.status, "授权未完成")
        return result

    async def query(self, request_id, wait_ms=0):
        request = self.requests.get(request_id)
        if not request:
            raise IdentityError("UNKNOWN_AUTHORIZATION", "授权请求不存在或已清理")
        if request.status == "pending" and wait_ms > 0:
            timeout = min(max(0, request.deadline - time.time()), min(wait_ms, 30000) / 1000)
            if timeout:
                try:
                    await asyncio.wait_for(request.changed.wait(), timeout)
                except asyncio.TimeoutError:
                    pass
        return self.snapshot(request)

    def respond(self, session, message):
        request = session.request
        if (self.waiting.get(session.info["deviceId"]) is not session or not request or request.status != "pending" or
                request.deadline <= time.time() or message.get("requestId") != request.request_id or
                not isinstance(message.get("verificationCode"), str) or
                not hmac.compare_digest(message["verificationCode"], request.verification_code) or
                type(message.get("approved")) is not bool):
            raise IdentityError("INVALID_AUTHORIZATION_RESPONSE", "授权响应已失效或不属于当前手机连接")
        if message["approved"]:
            self.identities.bind_owner_approved(session.info["deviceId"], session.token_hash, session.info.get("clientName", "未命名客户端"))
            self._set_status(request, "approved")
            return True
        self._set_status(request, "denied")
        return False
