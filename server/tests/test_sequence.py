import asyncio
import base64
import io
import json
import secrets
import time
import unittest
from unittest.mock import AsyncMock, patch

from PIL import Image as PILImage

import fake_device
import sequence_runner
import server


TEST_DEVICE_PASSWORD = secrets.token_hex(32)
INVALID_DEVICE_PASSWORD = secrets.token_hex(32)


def tap(x=10, y=20):
    return {"tool": "tap", "args": {"x": x, "y": y}}


class SequenceTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.previous = server.manager.devices
        self.device = server.Device(None, {"deviceId": "sequence-test", "clientName": "序列测试", "appVersionCode": 42})
        self.device.screen = [1080, 2400]
        server.manager.devices = {"sequence-test": self.device}
        self.calls, self.actions = [], []
        self.fail_action, self.replace_after_segment = None, False
        self.read_value = ""

    async def asyncTearDown(self):
        server.manager.devices = self.previous

    async def send(self, device_id, action, params, password, **kwargs):
        self.calls.append((action, params, kwargs, time.monotonic()))
        if password != TEST_DEVICE_PASSWORD:
            raise server.ToolError("密码错误")
        if action == "run_sequence":
            replies = []
            for i, step in enumerate(params["steps"], 1):
                name = step["action"]
                self.actions.append(name)
                success = name != self.fail_action
                data = {"actualText": step["params"]["text"]} if name == "input_text" else (
                    fake_device.reply(name, step["params"]) if name not in {"wait"} else {})
                replies.append({"step": i, "action": name, "success": success, "data": data, "elapsedMs": 1})
                if not success and params["stopOnError"]:
                    break
            data = {"ok": len(replies) == len(params["steps"]) and all(x["success"] for x in replies),
                "completedSteps": sum(x["success"] for x in replies), "totalSteps": len(params["steps"]),
                "timedOut": False, "steps": replies, "elapsedMs": 1}
            if self.replace_after_segment:
                server.manager.devices["sequence-test"] = server.Device(AsyncMock(), self.device.info.copy())
        elif action == "get_ui_tree":
            data = {"root": {"className": "EditText", "editable": True, "focused": True,
                "text": self.read_value, "bounds": "[0,0][100,100]", "children": [
                    {"text": "目标", "bounds": "[10,10][90,90]", "clickable": True}]}}
        elif action == "input_text":
            self.actions.append(action)
            self.read_value = params["text"]
            data = {"actualText": self.read_value}
        elif action == "get_task_list":
            data = {"tasks": []}
        else:
            self.actions.append(action)
            if action == self.fail_action:
                raise server.ToolError("被设备拒绝或执行失败")
            data = fake_device.reply(action, params)
        return {"success": True, "data": data} if kwargs.get("raw") else data

    async def run_steps(self, steps, **kwargs):
        with patch.object(server.manager, "send", side_effect=self.send):
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, steps, device_id="sequence-test", diffMode="none", **kwargs)
        return json.loads(content[0].text), content

    async def test_coordinates_are_one_native_command_without_ui_reads(self):
        result, _ = await self.run_steps([tap(), tap(30,40), {"tool": "press_key", "args": {"key": "back"}}])
        self.assertTrue(result["ok"])
        self.assertEqual([c[0] for c in self.calls], ["run_sequence"])
        self.assertEqual(len(self.calls[0][1]["steps"]), 3)
        self.assertEqual(self.calls[0][1]["intervalMs"], 100)
        self.assertEqual(self.calls[0][1]["timeoutMs"], 25000)
        self.assertFalse(self.calls[0][2]["retry_connection"])

    @staticmethod
    def landscape_reply(max_width):
        original = (2400, 1080)
        w = min(max_width or original[0], original[0])
        h = round(w * original[1] / original[0])
        buf = io.BytesIO()
        PILImage.new("RGB", (w, h)).save(buf, format="JPEG")
        return {"width": w, "height": h, "originalWidth": original[0],
                "originalHeight": original[1], "image": base64.b64encode(buf.getvalue()).decode()}

    async def test_direct_screenshot_uses_actual_landscape_size_after_rotation(self):
        async def capture(_id, action, params, password, **kwargs):
            return self.landscape_reply(params["maxWidth"])

        with patch.object(server.manager, "send", side_effect=capture) as send:
            result = await server.take_screenshot(TEST_DEVICE_PASSWORD, scale=.5, device_id="sequence-test")
            self.assertEqual([a.args[2]["maxWidth"] for a in send.await_args_list], [540, 1200])
            self.assertFalse(send.await_args_list[-1].kwargs["retry_connection"])
            self.assertEqual(self.device.screen, [2400, 1080])
            self.assertEqual(self.device.screenshot["size"], [1200, 540])
            # Once the actual dimensions are known, no extra capture is needed.
            await server.take_screenshot(TEST_DEVICE_PASSWORD, scale=.5, device_id="sequence-test")
            self.assertEqual(send.await_count, 3)
            self.assertEqual(server._shot_scale(self.device), [2.0, 2.0])
            await server.take_screenshot(TEST_DEVICE_PASSWORD, scale=1.0, device_id="sequence-test")
            self.assertEqual(self.device.screenshot["size"], [2400, 1080])

    async def test_rotated_native_screenshot_only_retries_image_not_tap(self):
        calls = []
        async def capture(device_id, action, params, password, **kwargs):
            calls.append(action)
            if action == "take_screenshot":
                return self.landscape_reply(params["maxWidth"])
            if action == "run_sequence":
                reply = await self.send(device_id, action, params, password, **kwargs)
                replies = reply["data"]["steps"]
                replies[0]["message"] = "swiped from (10,20) to (10,20)"
                replies[-1]["data"] = self.landscape_reply(params["steps"][-1]["params"]["maxWidth"])
                return reply
            raise AssertionError(action)

        with patch.object(server.manager, "send", side_effect=capture):
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(), {"tool":"take_screenshot","args":{"scale":.5}}],
                                                "sequence-test", diffMode="none", intervalMs=0)
        result = json.loads(content[0].text)
        self.assertTrue(result["ok"])
        self.assertEqual(calls, ["run_sequence", "take_screenshot"])
        self.assertEqual(self.actions.count("swipe_coordinates"), 1)
        self.assertEqual(result["steps"][0]["message"], "\u5df2\u70b9\u51fb (10, 20)")
        pic = PILImage.open(io.BytesIO(base64.b64decode(content[1].data)))
        self.assertEqual(pic.size, (1200, 540))

    async def test_whole_sequence_is_validated_before_any_command(self):
        bad_steps = [
            [tap(), {"tool":"press_key", "args":{"key":"invalid"}}],
            [tap(), {"tool":"tap", "args":{"x":"bad","y":2}}],
            [tap(), {"tool":"swipe_coordinates", "args":{"startX":1}}],
            [tap(), {"tool":"shell_command", "args":{"command":"echo unsafe"}}],
            [tap(), {"tool":"tap", "args":{"password":TEST_DEVICE_PASSWORD, "x":1,"y":2}}],
            [tap(), {"tool":"wait", "args":{"durationMs":15001}}],
            [tap(), {"tool":"grid_action", "args":{"action":"tap"}}],
            [tap(), {"tool":"type_into", "args":{"text":"x","unknown":1}}],
        ]
        for steps in bad_steps:
            with self.subTest(steps=steps):
                with self.assertRaises(server.ToolError):
                    await self.run_steps(steps)
        self.assertEqual(self.calls, [])

    async def test_size_and_interval_limits(self):
        for steps, options in [([],{}),([tap()]*51,{}),([tap()],{"intervalMs":-1}),
                               ([tap()],{"intervalMs":5001}),([tap()],{"intervalMs":True})]:
            with self.assertRaises(server.ToolError):
                await self.run_steps(steps, **options)
        self.assertEqual(self.calls, [])

    async def test_stop_false_retains_failed_and_successful_results(self):
        self.fail_action = "press_key"
        result, _ = await self.run_steps([tap(), {"tool":"press_key","args":{"key":"back"}}, tap(30,40)], stopOnError=False)
        self.assertFalse(result["ok"])
        self.assertEqual(result["completedSteps"], 2)
        self.assertEqual(len(result["steps"]), 3)
        self.assertEqual(self.actions, ["swipe_coordinates","press_key","swipe_coordinates"])

    async def test_stop_true_retains_partial_results_without_replay(self):
        self.fail_action = "press_key"
        result, _ = await self.run_steps([tap(), {"tool":"press_key","args":{"key":"back"}}, tap(30,40)])
        self.assertEqual(result["completedSteps"], 1)
        self.assertEqual(len(result["steps"]), 2)
        self.assertEqual(len(self.calls), 1)

    async def test_transport_failure_never_falls_back_even_when_stop_false(self):
        with patch.object(server.manager, "send", side_effect=server.ToolError("设备连接已断开")) as send:
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(),tap()], "sequence-test", diffMode="none", stopOnError=False)
        result = json.loads(content[0].text)
        self.assertTrue(result["outcomeUnknown"])
        self.assertEqual(send.await_count, 1)

    async def test_semantic_step_splits_without_extra_none_observations(self):
        result, _ = await self.run_steps([tap(), {"tool":"tap","args":{"text":"目标"}}, tap(30,40)], intervalMs=0)
        self.assertTrue(result["ok"])
        self.assertEqual([x[0] for x in self.calls], ["run_sequence","get_ui_tree","swipe_coordinates","run_sequence"])

    async def test_screenshots_end_segments_and_become_real_image_content(self):
        result, content = await self.run_steps([tap(), {"tool":"take_screenshot","args":{"scale":.25}}, tap(),
                                               {"tool":"take_screenshot","args":{"bounds":"[0,0][100,100]"}}], intervalMs=0)
        self.assertTrue(result["ok"])
        self.assertEqual([c[0] for c in self.calls], ["run_sequence","run_sequence"])
        self.assertTrue(all(c[1]["steps"][-1]["action"]=="take_screenshot" for c in self.calls))
        self.assertEqual([c.type for c in content], ["text","image","image"])
        self.assertEqual(result["steps"][1]["result"]["imageIndex"], 1)
        self.assertEqual(result["steps"][3]["result"]["imageIndex"], 2)
        self.assertNotIn('"image":', content[0].text)

    async def test_explicit_waits_replace_gaps_and_partition_long_segments(self):
        result, _ = await self.run_steps([{"tool":"wait","args":{"durationMs":15000}},
                                         {"tool":"wait","args":{"durationMs":15000}}], intervalMs=5000)
        self.assertTrue(result["ok"])
        self.assertEqual(len(self.calls), 2)
        self.assertTrue(all(len(c[1]["steps"])==1 for c in self.calls))

    async def test_replaced_session_never_receives_next_segment(self):
        self.replace_after_segment = True
        result, _ = await self.run_steps([{"tool":"take_screenshot","args":{}}, tap()], stopOnError=False, intervalMs=0)
        self.assertTrue(result["outcomeUnknown"])
        self.assertEqual(len(self.calls), 1)
        self.assertEqual(result["steps"][-1]["reasonCode"], "SEQUENCE_SESSION_LOST")

    async def test_type_into_keeps_independent_verification_in_none_mode(self):
        result, _ = await self.run_steps([{"tool":"type_into","args":{"text":"完整","clickFirst":False}}])
        step = result["steps"][0]["result"]
        self.assertTrue(step["verified"])
        self.assertNotIn("diff", step)
        self.assertEqual([c[0] for c in self.calls], ["input_text","get_ui_tree"])

    async def test_each_wait_cannot_bypass_password_check(self):
        with patch.object(server.manager, "send", side_effect=self.send):
            content = await server.run_sequence(INVALID_DEVICE_PASSWORD, [{"tool":"wait","args":{"durationMs":0}}],
                "sequence-test", diffMode="each", intervalMs=0)
        self.assertFalse(json.loads(content[0].text)["ok"])
        self.assertTrue(any(c[0]=="get_task_list" for c in self.calls))

    async def test_each_intervals_only_between_nonwait_steps(self):
        with patch.object(server.manager, "send", side_effect=self.send):
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(), {"tool":"wait","args":{"durationMs":0}},tap()],
                "sequence-test", diffMode="each", intervalMs=200)
        self.assertTrue(json.loads(content[0].text)["ok"])
        ui = [c for c in self.calls if c[0]=="swipe_coordinates"]
        self.assertEqual(len(ui), 2)
        self.assertLess(ui[1][3]-ui[0][3], .5)  # observations only; neither 200ms boundary gap

    async def test_pinned_manager_rejects_new_socket_before_send(self):
        token = server._sequence_device.set(self.device)
        active = server._sequence_active.set(True)
        new = server.Device(AsyncMock(), self.device.info.copy())
        server.manager.devices["sequence-test"] = new
        try:
            with self.assertRaises(server.ToolError):
                await server.manager.send("sequence-test", "press_key", {"key":"back"}, TEST_DEVICE_PASSWORD)
            new.ws.send_text.assert_not_called()
        finally:
            server._sequence_device.reset(token)
            server._sequence_active.reset(active)

    async def test_final_diff_only_observes_sequence_boundaries(self):
        with patch.object(server.manager, "send", side_effect=self.send):
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(), tap()], "sequence-test", intervalMs=0)
        result = json.loads(content[0].text)
        self.assertTrue(result["ok"])
        self.assertTrue(result["diff"]["noChange"])
        self.assertEqual([c[0] for c in self.calls], ["get_ui_tree", "run_sequence", "get_ui_tree"])

    async def test_timeout_preserves_confirmed_steps_and_never_continues(self):
        response = {"success": True, "data": {"ok": False, "timedOut": True,
            "completedSteps": 1, "totalSteps": 2, "steps": [
                {"step": 1, "action": "swipe_coordinates", "success": True, "elapsedMs": 1}]}}
        with patch.object(server.manager, "send", return_value=response) as send:
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(), tap()], "sequence-test", diffMode="none", stopOnError=False)
        result = json.loads(content[0].text)
        self.assertTrue(result["timedOut"])
        self.assertFalse(result["ok"])
        self.assertEqual(result["completedSteps"], 1)
        self.assertEqual(send.await_count, 1)

    async def test_malformed_reply_is_unknown_without_replay(self):
        with patch.object(server.manager, "send", return_value={"success": True, "data": {"ok": True}}) as send:
            content = await server.run_sequence(TEST_DEVICE_PASSWORD, [tap(), tap()], "sequence-test", diffMode="none", stopOnError=False)
        self.assertTrue(json.loads(content[0].text)["outcomeUnknown"])
        self.assertEqual(send.await_count, 1)

    async def test_wait_boundary_and_interval_zero_have_no_server_delay(self):
        with patch.object(server.manager, "send", side_effect=self.send), \
             patch.object(sequence_runner.asyncio, "sleep", new_callable=AsyncMock) as sleep:
            await server.run_sequence(TEST_DEVICE_PASSWORD, [{"tool":"take_screenshot","args":{}}, tap()],
                "sequence-test", intervalMs=0, diffMode="none")
        sleep.assert_not_called()


class ObservationPolicyTests(unittest.IsolatedAsyncioTestCase):
    async def test_first_unchanged_observation_returns_at_about_100ms(self):
        data={"root":{"text":"same","bounds":"[0,0][100,100]"}}
        sig=server._snap_sig(server._snapshot_of(data))
        start=time.monotonic()
        with patch.object(server,"_tree",return_value=data) as read:
            _, waited, error=await server._poll_stable_tree("pw",None,sig,start,2000)
        self.assertEqual(read.await_count,1)
        self.assertIsNone(error)
        self.assertGreaterEqual(waited,85)
        self.assertLess(time.monotonic()-start,.35)

    async def test_first_change_waits_one_150ms_stability_interval(self):
        before={"root":{"text":"old","bounds":"[0,0][100,100]"}}
        after={"root":{"text":"new","bounds":"[0,0][100,100]"}}
        with patch.object(server,"_tree",return_value=after) as read:
            _, waited, error=await server._poll_stable_tree("pw",None,server._snap_sig(server._snapshot_of(before)),time.monotonic(),2000)
        self.assertEqual(read.await_count,2)
        self.assertIsNone(error)
        self.assertGreaterEqual(waited,230)
        self.assertLess(waited,600)

    async def test_batch_coordinates_none_never_fetches_tree(self):
        dev=server.Device(None,{"deviceId":"none"})
        with patch.object(server.manager,"pick",return_value=dev), patch.object(server.manager,"send",return_value={"success":True}), \
             patch.object(server,"_tree") as read, patch.object(server,"_poll_stable_tree") as poll:
            result=json.loads(await server.tap("pw",targets=[[1,2],[3,4]],diffParts="none"))
        self.assertTrue(result["ok"])
        read.assert_not_called()
        poll.assert_not_called()


if __name__=="__main__":
    unittest.main()
