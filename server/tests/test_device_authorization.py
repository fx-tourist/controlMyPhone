import asyncio
from pathlib import Path
import secrets
import sqlite3
import tempfile
import time
import unittest

from device_auth import DeviceIdentityStore, IdentityError, canonical_device_id, token_digest
from device_authorization import DeviceAuthorizations
from test_client_names import Socket


class OwnerAuthorizationTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.store = DeviceIdentityStore(Path(self.temp.name) / "auth.sqlite3")
        self.authorizations = DeviceAuthorizations(self.store)
        self.token = secrets.token_hex(32)
        self.device_id = canonical_device_id(self.token)
        self.ws = Socket(self.device_id)
        self.session = self.authorizations.add(self.ws, {"deviceId": self.device_id}, token_digest(self.token))

    async def asyncTearDown(self):
        for session in list(self.authorizations.waiting.values()):
            self.authorizations.drop(session)
        await asyncio.sleep(0)
        self.temp.cleanup()

    def response(self, request, **extra):
        return {"requestId": request.request_id, "verificationCode": request.verification_code,
                "approved": True, **extra}

    def assert_not_bound(self):
        with self.assertRaises(IdentityError) as error:
            self.store.authorize(self.device_id, self.token)
        self.assertEqual(error.exception.code, "PAIRING_REQUIRED")

    async def test_pending_is_not_trusted_until_agent_request_and_owner_approval(self):
        self.assert_not_bound()
        with self.assertRaises(IdentityError):
            self.authorizations.respond(self.session, {"approved": True})
        request = self.authorizations.begin(self.device_id)
        self.assertIs(self.authorizations.begin(self.device_id), request)
        self.assertRegex(request.verification_code, r"^\d{8}$")
        self.assertTrue(self.authorizations.respond(self.session, self.response(request)))
        self.store.authorize(self.device_id, self.token)
        self.assertEqual((await self.authorizations.query(request.request_id))["status"], "approved")
        self.authorizations.drop(self.session)
        self.assertEqual(request.status, "approved")

    async def test_denied_expired_wrong_request_code_and_session_never_bind(self):
        request = self.authorizations.begin(self.device_id)
        for changed in ({"requestId": "other"}, {"verificationCode": "wrong"}, {"approved": "true"}):
            with self.assertRaises(IdentityError):
                self.authorizations.respond(self.session, self.response(request, **changed))
        self.assert_not_bound()
        request.deadline = time.time() - 1
        with self.assertRaises(IdentityError):
            self.authorizations.respond(self.session, self.response(request))
        self.assertEqual((await self.authorizations.query(request.request_id))["status"], "expired")
        self.assertIs(self.authorizations.begin(self.device_id), request)
        replacement = self.authorizations.begin(self.device_id, retry=True)
        self.assertIsNot(replacement, request)
        self.assertFalse(self.authorizations.respond(self.session, self.response(replacement, approved=False)))
        self.assertEqual(replacement.status, "denied")
        self.assert_not_bound()

    async def test_reconnect_invalidates_old_request_and_cannot_be_replayed(self):
        request = self.authorizations.begin(self.device_id)
        new_ws = Socket(self.device_id)
        current = self.authorizations.add(new_ws, {"deviceId": self.device_id}, token_digest(self.token))
        self.assertEqual(request.status, "disconnected")
        with self.assertRaises(IdentityError):
            self.authorizations.respond(self.session, self.response(request))
        self.assertIs(self.authorizations.waiting[self.device_id], current)
        with self.assertRaises(IdentityError):
            self.authorizations.add(Socket(self.device_id), {"deviceId": self.device_id}, "0" * 64)
        self.assertIs(self.authorizations.waiting[self.device_id], current)
        self.assert_not_bound()

    async def test_poll_waits_for_owner_and_public_info_has_no_code_or_hash(self):
        request = self.authorizations.begin(self.device_id)
        waiter = asyncio.create_task(self.authorizations.query(request.request_id, 1000))
        await asyncio.sleep(0)
        self.assertFalse(waiter.done())
        self.authorizations.respond(self.session, self.response(request))
        self.assertEqual((await waiter)["status"], "approved")
        public = str(self.authorizations.public_list())
        for secret in (self.token, token_digest(self.token), request.verification_code):
            self.assertNotIn(secret, public)

    async def test_expiry_notifies_closes_and_releases_waiting_session(self):
        request = self.authorizations.begin(self.device_id)
        await self.authorizations._expire(self.session, 0)
        self.assertEqual(request.status, "expired")
        self.assertNotIn(self.device_id, self.authorizations.waiting)
        self.assertEqual(self.ws.closed, 4003)
        frames = []
        while not self.ws.outgoing.empty():
            frames.append(self.ws.outgoing.get_nowait()["type"])
        self.assertIn("authorization_expired", frames)
        self.assert_not_bound()

    async def test_distinct_untrusted_clients_with_same_name_are_both_rejected(self):
        other_token = secrets.token_hex(32)
        other_id = canonical_device_id(other_token)
        with self.assertRaises(IdentityError) as error:
            self.authorizations.add(Socket(other_id), {"deviceId": other_id}, token_digest(other_token))
        self.assertEqual(error.exception.code, "CLIENT_NAME_AMBIGUOUS")
        self.assertFalse(self.authorizations.waiting)
        await asyncio.sleep(0)
        self.assertEqual(self.ws.closed, 4003)
        self.assert_not_bound()
