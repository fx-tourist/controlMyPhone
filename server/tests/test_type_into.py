"""Input acknowledgement, bounded observations and credential-safe failures."""
import asyncio
import json
import secrets
import time
import unittest
from unittest.mock import AsyncMock, patch

import server

TEST_DEVICE_PASSWORD = secrets.token_hex(32)


def tree(text=""):
    return {"packageName": "test.input", "screen": [200, 200], "root": {
        "className": "EditText", "id": "editor", "editable": True,
        "text": text, "bounds": "[0,0][200,100]"}}


class InputObservationTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.old_devices = server.manager.devices
        self.device = server.Device(None, {"deviceId": "test-input", "clientName": "输入测试"})
        server.manager.devices = {"test-input": self.device}
        self.actions = []

    async def asyncTearDown(self):
        server.manager.devices = self.old_devices

    async def send(self, device_id, action, params, password, **kwargs):
        self.actions.append((action, kwargs))
        return {"success": True, "message": "输入完成", "data": {
            "inputText": params.get("text"), "actualText": params.get("text"), "method": "set_text"}}

    async def invoke(self, **kwargs):
        options = {"clickFirst": False, "timeoutMs": 500, **kwargs}
        return json.loads(await server.type_into(password=TEST_DEVICE_PASSWORD, text="你好🙂",
            device_id="test-input", **options))

    async def test_default_diff_returns_actual_input_and_changed_snapshot(self):
        calls = 0

        async def read(*args):
            nonlocal calls
            calls += 1
            return tree("" if calls == 1 else "你好🙂")

        original_poll = server._poll_stable_tree

        async def fast_poll(*args):
            return await original_poll(*args, poll_interval=.001)

        with patch.object(server.manager, "send", side_effect=self.send), \
             patch.object(server, "_tree", side_effect=read), \
             patch.object(server, "_poll_stable_tree", side_effect=fast_poll):
            result = await self.invoke()
        self.assertTrue(result["ok"])
        self.assertTrue(result["inputCompleted"])
        self.assertTrue(result["verified"])
        self.assertEqual(result["verification"]["status"], "completed")
        self.assertEqual(result["data"]["actualText"], "你好🙂")
        self.assertEqual(result["diff"]["changedCount"], 1)
        self.assertEqual(result["timings"]["verificationMs"], result["waitedMs"])
        self.assertGreaterEqual(result["timings"]["totalMs"], result["timings"]["verificationMs"])
        self.assertNotIn("hint", result)
        self.assertEqual(len(self.actions), 1)
        self.assertIs(self.actions[0][1]["retry_connection"], False)

    async def test_tree_failure_after_confirmed_input_preserves_data_and_redacts_password(self):
        with patch.object(server.manager, "send", side_effect=self.send), \
             patch.object(server, "_tree", side_effect=[tree(), server.ToolError("拒绝 " + TEST_DEVICE_PASSWORD)]):
            result = await self.invoke()
        self.assertTrue(result["ok"])
        self.assertIsNone(result["verified"])
        self.assertEqual(result["data"]["actualText"], "你好🙂")
        self.assertEqual(result["verification"]["stage"], "read_tree")
        self.assertNotIn(TEST_DEVICE_PASSWORD, json.dumps(result))
        self.assertIn("勿自动重复输入", result["hint"])
        self.assertEqual(len(self.actions), 1)

    async def test_diff_exception_does_not_erase_completed_input_or_expose_internals(self):
        with patch.object(server.manager, "send", side_effect=self.send), \
             patch.object(server, "_tree", side_effect=[tree(), tree("你好🙂")]), \
             patch.object(server, "_diff_snaps", side_effect=NameError("after_snap secret /private/server.py")):
            result = await self.invoke()
        self.assertTrue(result["inputCompleted"])
        self.assertTrue(result["verified"])
        self.assertEqual(result["diffStatus"]["stage"], "diff")
        self.assertEqual(result["data"]["actualText"], "你好🙂")
        self.assertNotIn("hint", result)
        for sensitive in ("NameError", "after_snap", "/private", TEST_DEVICE_PASSWORD):
            self.assertNotIn(sensitive, json.dumps(result))
        self.assertEqual(len(self.actions), 1)

    async def test_no_diff_still_preserves_app_result_without_tree_calls(self):
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree") as read:
            result = await self.invoke(diffParts="none")
        read.assert_not_called()
        self.assertEqual(result["verification"]["status"], "not_requested")
        self.assertEqual(result["data"]["actualText"], "你好🙂")

    async def test_echoed_protocol_credentials_are_not_reflected_in_input_data(self):
        response = {"success": True, "data": {"actualText": "你好🙂", "password": TEST_DEVICE_PASSWORD,
            "nested": [{"device_token": "private-token", "text": "保留"}]}}
        with patch.object(server.manager, "send", return_value=response):
            result = await self.invoke(diffParts="none")
        self.assertEqual(result["data"], {"actualText": "你好🙂", "nested": [{"text": "保留"}]})
        self.assertNotIn(TEST_DEVICE_PASSWORD, json.dumps(result))

    async def test_pre_input_tree_timeout_is_bounded_and_direct_input_is_not_replayed(self):
        calls = 0

        async def read(*args):
            nonlocal calls
            calls += 1
            if calls == 1:
                await asyncio.Event().wait()
            return tree("你好🙂")

        start = time.monotonic()
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree", side_effect=read):
            result = await self.invoke(timeoutMs=150)
        self.assertLess(time.monotonic() - start, .5)
        self.assertEqual(result["warnings"][0]["stage"], "before_tree")
        self.assertTrue(result["warnings"][0]["timedOut"])
        self.assertTrue(result["inputCompleted"])
        self.assertTrue(result["verified"])
        self.assertNotIn("hint", result)
        self.assertEqual(len(self.actions), 1)

    async def test_device_rejection_is_readable_and_never_followed_by_verification(self):
        with patch.object(server.manager, "send", side_effect=server.ToolError("input_text 被设备拒绝: 密码错误 " + TEST_DEVICE_PASSWORD)) as send, \
             patch.object(server, "_tree") as read:
            with self.assertRaises(server.ToolError) as caught:
                await self.invoke(diffParts="none")
        self.assertIn("输入阶段", str(caught.exception))
        self.assertIn("密码错误", str(caught.exception))
        self.assertNotIn(TEST_DEVICE_PASSWORD, str(caught.exception))
        self.assertEqual(send.await_count, 1)
        read.assert_not_called()

    async def test_disconnect_does_not_trigger_manager_input_retry(self):
        with patch.object(server.manager, "_send_once", side_effect=server.ToolError("设备连接已断开")) as send:
            with self.assertRaises(server.ToolError) as caught:
                await self.invoke(diffParts="none")
        self.assertEqual(send.await_count, 1)
        self.assertIn("未自动重试", str(caught.exception))

    async def test_zero_observation_budget_never_starts_tree_io(self):
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree") as read:
            result = json.loads(await server.type_into("test-secret", "完成", clickFirst=False,
                device_id="test-input", timeoutMs=0))
        read.assert_not_called()
        self.assertTrue(result["inputCompleted"])
        self.assertEqual(result["verification"]["reasonCode"], "UI_TREE_TIMEOUT")

    async def test_webview_without_accessible_editor_is_unknown_despite_app_echo(self):
        data = {"root": {"className": "WebView", "bounds": "[0,0][200,200]"}}
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree", return_value=data):
            result = await self.invoke()
        self.assertTrue(result["inputCompleted"])
        self.assertEqual(result["data"]["actualText"], "你好🙂")
        self.assertIsNone(result["verified"])
        self.assertEqual(result["verification"]["status"], "unavailable")
        self.assertEqual(result["verification"]["reasonCode"], "UI_NO_EDITABLE_TARGET")

    async def test_editor_without_exposed_text_is_unknown_not_false(self):
        data = tree()
        del data["root"]["text"]
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree", return_value=data):
            result = await self.invoke()
        self.assertIsNone(result["verified"])
        self.assertEqual(result["verification"]["reasonCode"], "UI_TARGET_TEXT_UNAVAILABLE")

    async def test_other_matching_editor_does_not_verify_the_explicit_target(self):
        data = {"root": {"className": "FrameLayout", "bounds": "[0,0][200,200]", "children": [
            {"id": "intended", "className": "EditText", "editable": True, "text": "不匹配", "bounds": "[0,0][200,80]"},
            {"id": "other", "className": "EditText", "editable": True, "text": "你好🙂", "bounds": "[0,100][200,180]"}]}}
        with patch.object(server.manager, "send", side_effect=self.send), patch.object(server, "_tree", return_value=data):
            result = await self.invoke(targetId="intended")
        self.assertIs(result["verified"], False)
        self.assertEqual(result["valueInBox"], ["不匹配"])
        self.assertEqual(result["verification"]["reasonCode"], "UI_TARGET_VALUE_MISMATCH")

    def test_multiple_editors_need_focus_or_unambiguous_target(self):
        after = {"root": {"children": [
            {"id": "first", "editable": True, "text": "不匹配", "bounds": "[0,0][200,80]"},
            {"id": "second", "editable": True, "text": "期望", "bounds": "[0,100][200,180]"}]}}
        check = server._verify_input_target(None, after, "期望", None, None, None)
        self.assertIsNone(check["verified"])
        self.assertEqual(check["verification"]["reasonCode"], "UI_TARGET_AMBIGUOUS")
        after["root"]["children"][0]["focused"] = True
        self.assertIs(server._verify_input_target(None, after, "期望", None, None, None)["verified"], False)

    def test_replaced_hint_uses_original_target_id_and_full_value_match(self):
        before, after = tree("搜索提示"), tree("期望")
        check = server._verify_input_target(before, after, "期望", "搜索提示", None, None)
        self.assertTrue(check["verified"])
        self.assertEqual(check["verification"]["selector"], "target_id")
        after["root"]["text"] = "期望但含额外文字"
        self.assertIs(server._verify_input_target(before, after, "期望", "搜索提示", None, None)["verified"], False)


class PollBudgetTests(unittest.IsolatedAsyncioTestCase):
    async def poll(self, before=None, budget=35, interval=.003):
        start = time.monotonic()
        result = await server._poll_stable_tree("secret", None, before, start, budget, poll_interval=interval, first_delay=0)
        self.assertLess(time.monotonic() - start, .3)
        return result

    async def test_nonresponsive_tree_is_cancelled_within_budget(self):
        cancelled = asyncio.Event()

        async def read(*args):
            try:
                await asyncio.Event().wait()
            finally:
                cancelled.set()

        with patch.object(server, "_tree", side_effect=read):
            after, waited, error = await self.poll()
        self.assertIsNone(after)
        self.assertGreaterEqual(waited, 30)
        self.assertTrue(cancelled.is_set())
        self.assertEqual(error.code, "UI_TREE_TIMEOUT")

    async def test_reads_share_one_budget_and_preserve_last_valid_tree(self):
        first = tree("changed")
        calls = 0

        async def read(*args):
            nonlocal calls
            calls += 1
            if calls == 1:
                await asyncio.sleep(.02)
                return first
            await asyncio.Event().wait()

        with patch.object(server, "_tree", side_effect=read):
            after, _, error = await self.poll(before="previous", budget=50)
        self.assertEqual(after, first)
        self.assertEqual(error.stage, "read_tree")
        self.assertEqual(calls, 2)

    async def test_continuous_changes_return_partial_tree_and_explicit_stability_timeout(self):
        count = 0

        async def read(*args):
            nonlocal count
            count += 1
            return tree(str(count))

        with patch.object(server, "_tree", side_effect=read):
            after, _, error = await self.poll(before="previous")
        self.assertIsNotNone(after)
        self.assertEqual(error.code, "UI_NOT_STABLE")
        self.assertGreater(count, 2)

    async def test_unchanged_tree_returns_immediately_without_false_failure(self):
        data = tree()
        signature = server._snap_sig(server._snapshot_of(data))
        with patch.object(server, "_tree", return_value=data):
            after, waited, error = await self.poll(before=signature)
        self.assertEqual(after, data)
        self.assertIsNone(error)
        self.assertLess(waited, 30)

    async def test_empty_tree_is_not_used_as_an_all_removed_snapshot(self):
        with patch.object(server, "_tree", return_value={"root": {}}):
            after, _, error = await self.poll()
        self.assertIsNone(after)
        self.assertIn("空", str(error))

    async def test_unexpected_exception_is_safe_and_has_a_known_failure_stage(self):
        with patch.object(server, "_tree", side_effect=ValueError("password=secret /opt/private.py")):
            after, _, error = await self.poll()
        self.assertIsNone(after)
        self.assertEqual(error.stage, "read_tree")
        self.assertNotIn("secret", str(error))
        self.assertNotIn("/opt", str(error))

    async def test_outer_cancellation_propagates_without_becoming_a_business_error(self):
        started, stopped = asyncio.Event(), asyncio.Event()

        async def read(*args):
            started.set()
            try:
                await asyncio.Event().wait()
            finally:
                stopped.set()

        with patch.object(server, "_tree", side_effect=read):
            task = asyncio.create_task(server._poll_stable_tree("secret", None, None, time.monotonic(), 10000))
            await started.wait()
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task
        self.assertTrue(stopped.is_set())

    async def test_budget_cancels_reconnect_wait(self):
        with patch.object(server.manager, "_send_once", side_effect=server.ToolError("设备连接已断开")) as send:
            _, _, error = await self.poll()
        self.assertEqual(send.await_count, 1)
        self.assertEqual(error.code, "UI_TREE_TIMEOUT")

    async def test_budget_cleans_pending_command_during_write_or_response_wait(self):
        old_devices = server.manager.devices
        try:
            for blocked_write in (True, False):
                with self.subTest(blocked_write=blocked_write):
                    ws = AsyncMock()
                    if blocked_write:
                        async def write(*args):
                            await asyncio.Event().wait()

                        ws.send_text.side_effect = write
                    device = server.Device(ws, {"deviceId": "budget-test"})
                    server.manager.devices = {"budget-test": device}
                    _, _, error = await self.poll()
                    self.assertEqual(error.code, "UI_TREE_TIMEOUT")
                    self.assertEqual(device.pending, {})
                    self.assertEqual(device.fail_streak, 0)
        finally:
            server.manager.devices = old_devices


if __name__ == "__main__":
    unittest.main()
