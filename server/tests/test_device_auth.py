import concurrent.futures
from contextlib import closing
import hashlib
from pathlib import Path
import secrets
import sqlite3
import tempfile
import unittest

from device_auth import DeviceIdentityStore, IdentityError, canonical_device_id, token_digest


class DeviceIdentityTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.now = 1000.0
        self.path = Path(self.temp.name) / "identity.sqlite3"
        self.store = DeviceIdentityStore(self.path, clock=lambda: self.now)
        self.token = secrets.token_hex(32)

    def tearDown(self):
        self.temp.cleanup()

    def assert_code(self, code, callback):
        with self.assertRaises(IdentityError) as caught:
            callback()
        self.assertEqual(caught.exception.code, code)

    def test_first_binding_needs_admin_code_and_reconnect_needs_same_token(self):
        self.assert_code("DEVICE_TOKEN_REQUIRED", lambda: self.store.authorize("phone", None))
        self.assert_code("INVALID_DEVICE_TOKEN", lambda: self.store.authorize("phone", "123"))
        self.assert_code("PAIRING_REQUIRED", lambda: self.store.authorize("phone", self.token))
        code = self.store.issue_code("phone")["pairingCode"]
        self.store.authorize("phone", self.token, code.lower().replace("-", " "))
        self.store.authorize("phone", self.token)
        self.assert_code("DEVICE_TOKEN_INVALID", lambda: self.store.authorize("phone", "0" * 64, code))
        self.assert_code("DEVICE_ALREADY_PAIRED", lambda: self.store.issue_code("phone"))
        self.assert_code("PAIRING_CODE_INVALID", lambda: self.store.authorize("other", self.token, code))
        DeviceIdentityStore(self.path).authorize("phone", self.token)

    def test_codes_expire_are_bound_to_id_and_reissue_invalidates_old(self):
        code = self.store.issue_code("phone", 60)["pairingCode"]
        self.assert_code("PAIRING_CODE_INVALID", lambda: self.store.authorize("other", self.token, code))
        self.now += 61
        self.assert_code("PAIRING_CODE_EXPIRED", lambda: self.store.authorize("phone", self.token, code))
        new = self.store.issue_code("phone")["pairingCode"]
        newer = self.store.issue_code("phone")["pairingCode"]
        self.assert_code("PAIRING_CODE_INVALID", lambda: self.store.authorize("phone", self.token, new))
        self.store.authorize("phone", self.token, newer)

    def test_only_hashes_persist(self):
        code = self.store.issue_code("phone")["pairingCode"]
        self.store.authorize("phone", self.token, code)
        with closing(sqlite3.connect(self.path)) as connection:
            dump = "\n".join(connection.iterdump())
        self.assertNotIn(self.token, dump)
        self.assertNotIn(code.replace("-", ""), dump)
        self.assertNotIn(code, dump)
        self.assertIn(hashlib.sha256(bytes.fromhex(self.token)).hexdigest(), dump)

    def test_concurrent_enrollment_has_exactly_one_owner(self):
        code = self.store.issue_code("race")["pairingCode"]
        tokens = [secrets.token_hex(32) for _ in range(8)]
        def bind(token):
            try:
                DeviceIdentityStore(self.path, clock=lambda: self.now).authorize("race", token, code)
                return token
            except IdentityError as exc:
                return exc.code
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(bind, tokens))
        winners = [result for result in results if result in tokens]
        self.assertEqual(len(winners), 1)
        self.assertEqual(results.count("DEVICE_TOKEN_INVALID"), 7)
        self.store.authorize("race", winners[0])

    def test_invalid_admin_requests_cannot_create_records(self):
        for device_id in ("", "bad\nname", "../path", "a" * 129, None):
            self.assert_code("INVALID_DEVICE_ID", lambda: self.store.issue_code(device_id))
        for ttl in (0, 59, 901, True, "600"):
            self.assert_code("INVALID_PAIRING_TTL", lambda: self.store.issue_code("phone", ttl))

    def bind_named(self, device_id, token, name):
        code = self.store.issue_code(device_id)["pairingCode"]
        self.store.authorize(device_id, token, code, name)

    def test_name_stays_owned_offline_and_rename_is_atomic(self):
        self.bind_named("owner", self.token, "ＭｙＰｈｏｎｅ")
        thief = secrets.token_hex(32)
        code = self.store.issue_code("other")["pairingCode"]
        self.assert_code("CLIENT_NAME_TAKEN", lambda: self.store.authorize("other", thief, code, "myphone"))
        with self.store.transaction() as connection:
            self.assertEqual(connection.execute("SELECT count(*) FROM device_credentials").fetchone()[0], 1)
        self.assert_code("DEVICE_TOKEN_INVALID", lambda: self.store.authorize("owner", thief, None, "Renamed"))
        self.store.authorize("owner", self.token, None, "Renamed")
        previous = self.store.find_name("myphone")
        self.assertTrue(previous["retired"])
        self.assertEqual(previous["clientName"], "Renamed")
        self.assert_code("CLIENT_NAME_TAKEN", lambda: self.store.check_name("MYPHONE", token_digest(thief)))

    def test_qa_credential_revocation_preserves_name_for_same_secret(self):
        self.bind_named("legacy", self.token, "Android")
        with self.store.transaction() as connection:
            connection.execute("DELETE FROM device_credentials WHERE device_id='legacy'")
        self.assert_code("CLIENT_NAME_TAKEN", lambda: self.store.check_name("Android", token_digest("0" * 64)))
        canonical = canonical_device_id(self.token)
        self.store.bind_owner_approved(canonical, token_digest(self.token), "Android")
        self.assertEqual(self.store.find_name("Android")["device_id"], canonical)
        self.store.authorize(canonical, self.token)

    def test_concurrent_name_claims_have_one_owner_and_no_partial_bindings(self):
        candidates = [(f"phone-{index}", secrets.token_hex(32)) for index in range(6)]
        codes = {device_id: self.store.issue_code(device_id)["pairingCode"] for device_id, _ in candidates}
        def bind(candidate):
            device_id, token = candidate
            try:
                DeviceIdentityStore(self.path, clock=lambda: self.now).authorize(device_id, token, codes[device_id], "Shared")
                return "ok"
            except IdentityError as error:
                return error.code
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(bind, candidates))
        self.assertEqual(results.count("ok"), 1)
        self.assertEqual(results.count("CLIENT_NAME_TAKEN"), 5)
        with self.store.transaction() as connection:
            self.assertEqual(connection.execute("SELECT count(*) FROM device_credentials").fetchone()[0], 1)

    def test_legacy_unmapped_names_block_strangers_but_not_known_name_owner(self):
        self.bind_named("owner", self.token, "Owner")
        legacy_token = secrets.token_hex(32)
        code = self.store.issue_code("legacy")["pairingCode"]
        self.store.authorize("legacy", legacy_token, code)
        self.store.check_name("Owner", token_digest(self.token))
        self.assert_code("NAME_REGISTRATION_REQUIRED", lambda: self.store.check_name("Unknown", token_digest(secrets.token_hex(32))))


if __name__ == "__main__":
    unittest.main()
