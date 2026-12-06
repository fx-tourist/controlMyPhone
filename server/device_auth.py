"""Administrator-authorized device enrollment; only credential hashes reach disk."""
from __future__ import annotations

from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import hmac
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time
import unicodedata


class IdentityError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def validate_device_id(device_id):
    if not isinstance(device_id, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}", device_id):
        raise IdentityError("INVALID_DEVICE_ID", "设备 ID 格式无效，请更新客户端后重试")


def token_digest(device_token: object) -> str:
    if device_token is None or device_token == "":
        raise IdentityError("DEVICE_TOKEN_REQUIRED", "客户端缺少设备身份凭证，请升级客户端")
    if not isinstance(device_token, str) or not re.fullmatch(r"[a-f0-9]{64}", device_token):
        raise IdentityError("INVALID_DEVICE_TOKEN", "设备身份凭证格式无效，请更新客户端")
    return hashlib.sha256(bytes.fromhex(device_token)).hexdigest()


def canonical_device_id(device_token: object) -> str:
    return "dev_" + token_digest(device_token)[:32]


def normalize_name(value):
    if not isinstance(value, str):
        raise IdentityError("INVALID_CLIENT_NAME", "请在 App 设置客户端名称")
    value = unicodedata.normalize("NFKC", value).strip()
    if not 1 <= len(value) <= 40 or any(unicodedata.category(c) in {"Cc", "Cf", "Cs"} for c in value):
        raise IdentityError("INVALID_CLIENT_NAME", "客户端名称须为1–40个字符，不能包含控制或隐藏字符")
    return value


class DeviceIdentityStore:
    def __init__(self, path: Path, clock=time.time):
        self.path = Path(path)
        self.clock = clock

    @contextmanager
    def transaction(self):
        self.path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        connection = sqlite3.connect(self.path, timeout=5, isolation_level=None)
        try:
            os.chmod(self.path, 0o600)
            connection.execute("PRAGMA journal_mode=WAL")
            connection.executescript("""
                CREATE TABLE IF NOT EXISTS device_credentials (
                    device_id TEXT PRIMARY KEY, token_hash TEXT NOT NULL, paired_at REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS pairing_codes (
                    code_hash TEXT PRIMARY KEY, device_id TEXT NOT NULL,
                    expires_at REAL NOT NULL, used_at REAL
                );
                CREATE INDEX IF NOT EXISTS pairing_device ON pairing_codes(device_id);
                CREATE TABLE IF NOT EXISTS client_names (
                    name_key TEXT PRIMARY KEY, client_name TEXT NOT NULL,
                    token_hash TEXT NOT NULL UNIQUE, device_id TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS name_reservations (
                    name_key TEXT PRIMARY KEY, token_hash TEXT NOT NULL
                );
            """)
            connection.execute("BEGIN IMMEDIATE")
            try:
                yield connection
                connection.commit()
            except BaseException:
                connection.rollback()
                raise
        finally:
            connection.close()

    def issue_code(self, device_id: str, ttl_seconds: int = 600) -> dict:
        validate_device_id(device_id)
        if type(ttl_seconds) is not int or not 60 <= ttl_seconds <= 900:
            raise IdentityError("INVALID_PAIRING_TTL", "配对码有效期须为 60–900 秒")
        raw = secrets.token_hex(12).upper()
        code = "-".join(raw[index:index + 4] for index in range(0, len(raw), 4))
        expires = self.clock() + ttl_seconds
        with self.transaction() as connection:
            if connection.execute("SELECT 1 FROM device_credentials WHERE device_id=?", (device_id,)).fetchone():
                raise IdentityError("DEVICE_ALREADY_PAIRED", "该设备已配对，请使用设备原有身份凭证连接；重置请联系管理员")
            connection.execute("DELETE FROM pairing_codes WHERE expires_at < ?", (self.clock() - 86400,))
            connection.execute("DELETE FROM pairing_codes WHERE device_id=? AND used_at IS NULL", (device_id,))
            connection.execute("INSERT INTO pairing_codes(code_hash,device_id,expires_at) VALUES(?,?,?)",
                               (hashlib.sha256(raw.encode("ascii")).hexdigest(), device_id, expires))
        return {"deviceId": device_id, "pairingCode": code,
                "expiresAt": datetime.fromtimestamp(expires, timezone.utc).isoformat().replace("+00:00", "Z")}

    def _check_name(self, connection, client_name, digest, block_unmapped=False):
        name = normalize_name(client_name)
        row = connection.execute("SELECT token_hash FROM name_reservations WHERE name_key=?", (name.casefold(),)).fetchone()
        if row and not hmac.compare_digest(row[0], digest):
            raise IdentityError("CLIENT_NAME_TAKEN", f"客户端名称「{name}」已归属于其他设备，请修改名称后重试")
        if block_unmapped and row is None:
            missing = connection.execute("SELECT 1 FROM device_credentials d LEFT JOIN client_names n ON d.token_hash=n.token_hash WHERE n.token_hash IS NULL AND d.token_hash<>? LIMIT 1", (digest,)).fetchone()
            if missing:
                raise IdentityError("NAME_REGISTRATION_REQUIRED", "既有客户端需先完成名称登记，请联系管理员")
        return name

    def _claim_name(self, connection, device_id, digest, client_name):
        name = self._check_name(connection, client_name, digest)
        connection.execute("DELETE FROM client_names WHERE token_hash=?", (digest,))
        connection.execute("INSERT INTO client_names VALUES(?,?,?,?)", (name.casefold(), name, digest, device_id))
        connection.execute("INSERT OR IGNORE INTO name_reservations VALUES(?,?)", (name.casefold(), digest))

    def check_name(self, client_name, digest):
        with self.transaction() as connection:
            self._check_name(connection, client_name, digest, block_unmapped=True)

    def claim_name(self, device_id, digest, client_name):
        with self.transaction() as connection:
            row = connection.execute("SELECT token_hash FROM device_credentials WHERE device_id=?", (device_id,)).fetchone()
            if not row or not hmac.compare_digest(row[0], digest):
                raise IdentityError("DEVICE_TOKEN_INVALID", "只有已验证的设备才能保存或修改客户端名称")
            self._claim_name(connection, device_id, digest, client_name)

    def find_name(self, client_name):
        name = normalize_name(client_name)
        with self.transaction() as connection:
            row = connection.execute("SELECT client_name,token_hash,device_id FROM client_names WHERE name_key=?", (name.casefold(),)).fetchone()
            retired = False
            if row is None:
                row = connection.execute("SELECT n.client_name,n.token_hash,n.device_id FROM name_reservations r JOIN client_names n ON r.token_hash=n.token_hash WHERE r.name_key=?", (name.casefold(),)).fetchone()
                retired = row is not None
            return {"clientName": row[0], "token_hash": row[1], "device_id": row[2], "retired": retired} if row else None

    def bind_owner_approved(self, device_id: str, digest: str, client_name: str):
        """Internal only: called after an Agent request + original WS approval."""
        validate_device_id(device_id)
        if not re.fullmatch(r"[a-f0-9]{64}", digest) or device_id != "dev_" + digest[:32]:
            raise IdentityError("DEVICE_ID_MISMATCH", "设备 ID 与身份凭证不匹配")
        with self.transaction() as connection:
            self._check_name(connection, client_name, digest, block_unmapped=True)
            row = connection.execute("SELECT token_hash FROM device_credentials WHERE device_id=?", (device_id,)).fetchone()
            if row and not hmac.compare_digest(row[0], digest):
                raise IdentityError("DEVICE_TOKEN_INVALID", "设备身份凭证不匹配，不能覆盖已授权设备")
            if not row:
                connection.execute("INSERT INTO device_credentials VALUES(?,?,?)", (device_id, digest, self.clock()))
            self._claim_name(connection, device_id, digest, client_name)

    def authorize(self, device_id: str, device_token: object, pairing_code: object = None, client_name: str | None = None):
        validate_device_id(device_id)
        token_hash = token_digest(device_token)
        with self.transaction() as connection:
            bound = connection.execute("SELECT token_hash FROM device_credentials WHERE device_id=?", (device_id,)).fetchone()
            if bound:
                if not hmac.compare_digest(bound[0], token_hash):
                    raise IdentityError("DEVICE_TOKEN_INVALID", "设备身份凭证不匹配，已拒绝替换现有设备连接，请联系管理员")
                if client_name is not None:
                    self._claim_name(connection, device_id, token_hash, client_name)
                return
            if not pairing_code:
                raise IdentityError("PAIRING_REQUIRED", "设备尚未配对，请让管理员或 Agent 为本机设备 ID 生成配对码后填入 App")
            if not isinstance(pairing_code, str) or len(pairing_code) > 80:
                raise IdentityError("PAIRING_CODE_INVALID", "配对码无效、已使用或不属于此设备，请重新获取")
            code = pairing_code.replace("-", "").replace(" ", "").upper()
            if not re.fullmatch(r"[A-F0-9]{24}", code):
                raise IdentityError("PAIRING_CODE_INVALID", "配对码无效、已使用或不属于此设备，请重新获取")
            row = connection.execute("SELECT device_id,expires_at,used_at FROM pairing_codes WHERE code_hash=?",
                                     (hashlib.sha256(code.encode("ascii")).hexdigest(),)).fetchone()
            if row is None or row[0] != device_id or row[2] is not None:
                raise IdentityError("PAIRING_CODE_INVALID", "配对码无效、已使用或不属于此设备，请重新获取")
            if row[1] <= self.clock():
                raise IdentityError("PAIRING_CODE_EXPIRED", "配对码已过期，请重新获取后再试")
            if client_name is not None:
                self._check_name(connection, client_name, token_hash)
            connection.execute("INSERT INTO device_credentials VALUES(?,?,?)", (device_id, token_hash, self.clock()))
            connection.execute("UPDATE pairing_codes SET used_at=? WHERE code_hash=?",
                               (self.clock(), hashlib.sha256(code.encode("ascii")).hexdigest()))
            if client_name is not None:
                self._claim_name(connection, device_id, token_hash, client_name)
