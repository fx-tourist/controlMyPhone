import asyncio
import json
import secrets
import time
import unittest
from unittest.mock import patch

import server
from server import Device, diff_tree, mcp, slim_tree


class TestDiffEnhanced(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.device_password = secrets.token_hex(32)
        self.dev = Device(ws=None, auth={"deviceId": "test_device"})
        server.manager.devices = {"test_device": self.dev}
        self.mock_tree_data = {
            "packageName": "com.example.app",
            "screen": [1080, 2400],
            "root": {
                "className": "android.widget.FrameLayout",
                "bounds": "[0,0][1080,2400]",
                "children": [
                    {
                        "className": "android.widget.TextView",
                        "text": "Question 1",
                        "bounds": "[50,100][500,200]",
                        "clickable": True,
                    }
                ],
            },
        }

    def test_mcp_tools_exposed(self):
        """验证公共 MCP 工具列表符合当前契约，内部辅助工具不对外暴露"""
        tool_names = [t.name for t in mcp._tool_manager.list_tools()]
        self.assertNotIn("get_ui_tree", tool_names)
        self.assertNotIn("find_node", tool_names)
        self.assertNotIn("click_node", tool_names)
        self.assertIn("diff_tree", tool_names)
        self.assertNotIn("tap", tool_names)
        self.assertIn("run_sequence", tool_names)
        self.assertEqual(len(tool_names), 15)
        self.assertIn("shell_command", tool_names)
        self.assertIn("run_task", tool_names)
        self.assertIn("get_task", tool_names)
        self.assertIn("get_task_list", tool_names)
        self.assertIn("kill_task", tool_names)
        self.assertIn("push_file", tool_names)
        self.assertIn("pull_file", tool_names)
        self.assertNotIn("create_pairing_code", tool_names)
        self.assertIn("request_device_authorization", tool_names)


    async def test_initial_and_full_tree_and_streak(self):
        """验证：
        1. 首次调用直接返回 fullUiTree 与初次使用指引；
        2. 传 full=True 强制返回 fullUiTree；
        3. 连续 2 次无变化自动兜底 fullUiTree；
        4. 普通工具操作不污染 streak 计数。
        """
        with patch.object(server, "_tree", return_value=self.mock_tree_data):
            # 1. 首次调用：返回初始 fullUiTree 与指引
            res1 = json.loads(await diff_tree(password=self.device_password, device_id="test_device"))
            self.assertIsNone(res1["comparedAgoMs"])
            self.assertIn("fullUiTree", res1)
            self.assertEqual(res1["fullUiTree"], slim_tree(self.mock_tree_data["root"]))
            self.assertIn("fullUiTree", res1["message"])
            self.assertEqual(self.dev.manual_diff_streak, 1)

            # 2. 模拟普通工具（如 tap、type_into）附带的 diff / 查树，不应增加 manual_diff_streak
            server._remember(self.dev, self.mock_tree_data)
            self.assertEqual(self.dev.manual_diff_streak, 1)

            # 3. 第二次主动调用 diff_tree（界面无变化）-> 连续2次自动触发 fullUiTree 兜底
            res2 = json.loads(await diff_tree(password=self.device_password, device_id="test_device"))
            self.assertTrue(res2["diff"]["noChange"])
            self.assertIn("fullUiTree", res2)
            self.assertEqual(res2["fullUiTree"], slim_tree(self.mock_tree_data["root"]))
            self.assertIn("连续 2 次", res2["hint"])
            self.assertEqual(self.dev.manual_diff_streak, 0)

            # 4. 界面发生变化，但 Agent 显式传入 full=True -> 同时返回增量 diff 和最新完整树 fullUiTree
            new_tree = {
                "packageName": "com.example.app",
                "screen": [1080, 2400],
                "root": {
                    "className": "android.widget.FrameLayout",
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {
                            "className": "android.widget.TextView",
                            "text": "Question 2 Next Page",
                            "bounds": "[50,100][500,200]",
                            "clickable": True,
                        }
                    ],
                },
            }
            with patch.object(server, "_tree", return_value=new_tree):
                res3 = json.loads(await diff_tree(password=self.device_password, full=True, device_id="test_device"))
                self.assertFalse(res3["diff"].get("noChange", False))
                self.assertEqual(res3["diff"]["changedCount"], 1)
                self.assertIn("fullUiTree", res3)
                self.assertEqual(res3["fullUiTree"], slim_tree(new_tree["root"]))
                self.assertIn("full=True", res3["hint"])
                self.assertEqual(self.dev.manual_diff_streak, 0)

    async def test_diff_timeout_polling(self):
        """验证 timeoutSeconds 短轮询等待布局变化"""
        with patch.object(server, "_tree", return_value=self.mock_tree_data):
            await diff_tree(password=self.device_password, device_id="test_device")

        call_count = 0
        changed_tree = {
            "packageName": "com.example.app",
            "screen": [1080, 2400],
            "root": {
                "className": "android.widget.FrameLayout",
                "bounds": "[0,0][1080,2400]",
                "children": [
                    {
                        "className": "android.widget.Button",
                        "text": "Loaded Button",
                        "bounds": "[100,200][300,400]",
                    }
                ],
            },
        }

        async def dynamic_tree(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count < 3:
                return self.mock_tree_data
            return changed_tree

        with patch.object(server, "_tree", side_effect=dynamic_tree):
            t0 = time.monotonic()
            res = json.loads(await diff_tree(password=self.device_password, timeoutSeconds=2.0, device_id="test_device"))
            elapsed = time.monotonic() - t0

            self.assertFalse(res["diff"].get("noChange", False))
            self.assertIn("waitedMs", res)
            self.assertGreaterEqual(res["waitedMs"], 350)
            self.assertLess(elapsed, 1.5)
            self.assertEqual(res["diff"]["addedCount"], 1)

    async def test_tap_clean_result(self):
        """验证 tap 返回值不包含 wireAction、wireNote 和 wireMessage 内部字段"""
        with patch.object(server.manager, "send", return_value={"success": True, "message": "从 (469, 205) 成功滑动至 (469, 205)"}):
            res = json.loads(await server.tap(password=self.device_password, x=469, y=205, diffParts="none", device_id="test_device"))
            self.assertTrue(res["ok"])
            self.assertEqual(res["action"], "tap")
            self.assertEqual(res["message"], "已点击 (469, 205)")
            self.assertNotIn("wireAction", res)
            self.assertNotIn("wireNote", res)
            self.assertNotIn("wireMessage", res)

    def test_prune_covered_modular(self):
        """验证 prune_covered 模块化函数：全屏模态蒙层遮挡底层不可交互组件，同时保护弹窗内容；局部浮动卡片仅遮挡其自身矩形内组件"""
        # 场景 1：全屏模态弹窗（蒙层与弹窗主体同级，蒙层无 explicit desc，依靠兄弟内容推导为模态遮罩），底层组件被遮挡剔除，弹窗自身完整保留
        tree_modal = {
            "className": "FrameLayout",
            "bounds": "[0,0][1080,2400]",
            "children": [
                {
                    "className": "FrameLayout",
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {
                            "className": "LinearLayout",
                            "bounds": "[0,0][1080,2400]",
                            "children": [
                                {"className": "TextView", "text": "Top Header", "bounds": "[50,50][500,150]"},
                                {"className": "Button", "text": "Covered Background Button", "bounds": "[200,800][880,920]"},
                                {"className": "TextView", "text": "Bottom Footer", "bounds": "[50,2200][500,2300]"}
                            ]
                        },
                        {
                            "className": "FrameLayout",  # Modal Container (path depth > 2)
                            "bounds": "[0,0][1080,2400]",
                            "children": [
                                {
                                    "className": "View",  # Scrim / Mask (no desc, clickable=True, leaf)
                                    "bounds": "[0,0][1080,2400]",
                                    "clickable": True
                                },
                                {
                                    "className": "CardView",  # Dialog card
                                    "bounds": "[100,600][980,1400]",
                                    "children": [
                                        {"className": "TextView", "text": "Dialog Title", "bounds": "[150,650][930,750]"},
                                        {"className": "Button", "text": "Confirm", "bounds": "[200,1200][500,1300]"}
                                    ]
                                }
                            ]
                        }
                    ]
                }
            ]
        }
        res_modal = server.prune_covered(tree_modal, (0, 0, 1080, 2400))
        modal_texts = [n.get("text") for n in server._iter_nodes(res_modal) if n.get("text")]
        self.assertNotIn("Top Header", modal_texts)
        self.assertNotIn("Covered Background Button", modal_texts)
        self.assertNotIn("Bottom Footer", modal_texts)
        self.assertIn("Dialog Title", modal_texts)
        self.assertIn("Confirm", modal_texts)

        # 场景 2：局部悬浮卡片（无全屏蒙层），仅 100% 遮挡正下方的组件，未被遮挡项与卡片自身保留
        tree_partial = {
            "className": "FrameLayout",
            "bounds": "[0,0][1080,2400]",
            "children": [
                {
                    "className": "LinearLayout",
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {"className": "TextView", "text": "Top Header", "bounds": "[50,50][500,150]"},
                        {"className": "Button", "text": "Covered Background Button", "bounds": "[200,800][880,920]"},
                        {"className": "TextView", "text": "Bottom Footer", "bounds": "[50,2200][500,2300]"}
                    ]
                },
                {
                    "className": "CardView",  # Floating card directly without full-screen scrim
                    "bounds": "[100,600][980,1400]",
                    "children": [
                        {"className": "TextView", "text": "Floating Title", "bounds": "[150,650][930,750]"},
                        {"className": "Button", "text": "Floating Action", "bounds": "[200,1200][500,1300]"}
                    ]
                }
            ]
        }
        res_partial = server.prune_covered(tree_partial, (0, 0, 1080, 2400))
        partial_texts = [n.get("text") for n in server._iter_nodes(res_partial) if n.get("text")]
        self.assertIn("Top Header", partial_texts)
        self.assertIn("Bottom Footer", partial_texts)
        self.assertIn("Floating Title", partial_texts)
        self.assertIn("Floating Action", partial_texts)
        self.assertNotIn("Covered Background Button", partial_texts)

        # 场景 3：模态弹窗内包含兄弟级 Dismiss 蒙层（如网易云音乐 VIP 弹窗），蒙层不误杀同级对话框
        tree_dismiss_sibling = {
            "className": "FrameLayout",
            "bounds": "[0,0][1080,2400]",
            "children": [
                {
                    "className": "LinearLayout",
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {"className": "TextView", "text": "Background Text", "bounds": "[50,50][500,150]"}
                    ]
                },
                {
                    "className": "FrameLayout",  # Modal Container
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {
                            "className": "CardView",  # Dialog card (index 0)
                            "bounds": "[100,600][980,1400]",
                            "children": [
                                {"className": "TextView", "text": "Dialog Title", "bounds": "[150,650][930,750]"},
                                {"className": "Button", "text": "Confirm", "bounds": "[200,1200][500,1300]"}
                            ]
                        },
                        {
                            "className": "View",  # Dismiss Scrim (index 1)
                            "desc": "dismiss",
                            "bounds": "[0,0][1080,2400]"
                        }
                    ]
                }
            ]
        }
        # 场景 4：透明布局容器（如无 text/desc 的 FrameLayout/LinearLayout），不遮挡其下方的同级兄弟组件（例如视频页面中的导航容器与文字标签）
        tree_transparent_layout = {
            "className": "FrameLayout",
            "bounds": "[0,0][1080,2400]",
            "children": [
                {
                    "className": "FrameLayout",  # Video ViewPager
                    "bounds": "[0,0][1080,2400]",
                    "children": [
                        {"className": "TextView", "text": "Video Author", "bounds": "[28,2108][240,2168]"},
                        {"className": "TextView", "text": "Video Title", "bounds": "[28,2189][485,2241]"}
                    ]
                },
                {
                    "className": "FrameLayout",  # Bottom navigation container (transparent background, bounds covering author area)
                    "bounds": "[0,2007][1080,2400]",
                    "children": [
                        {"className": "TextView", "text": "Home Tab", "bounds": "[48,2307][168,2367]"}
                    ]
                }
            ]
        }
        res_transparent = server.prune_covered(tree_transparent_layout, (0, 0, 1080, 2400))
        trans_texts = [n.get("text") for n in server._iter_nodes(res_transparent) if n.get("text")]
        self.assertIn("Video Author", trans_texts)
        self.assertIn("Video Title", trans_texts)
        self.assertIn("Home Tab", trans_texts)

    async def test_act_timeout_ms_polling(self):
        """首次观察已变化时等待连续稳定，不用尽2s预算。"""
        call_count = 0
        changed_tree = {
            "packageName": "com.example.app",
            "screen": [1080, 2400],
            "root": {
                "className": "android.widget.FrameLayout",
                "bounds": "[0,0][1080,2400]",
                "children": [
                    {"className": "android.widget.TextView", "text": "Clicked New Text", "bounds": "[50,100][500,200]"}
                ],
            },
        }

        async def dynamic_tree(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count <= 1:
                return self.mock_tree_data
            return changed_tree

        with patch.object(server.manager, "send", return_value={"success": True, "message": "ok"}):
            with patch.object(server, "_tree", side_effect=dynamic_tree):
                t0 = time.monotonic()
                res = json.loads(await server.tap(password=self.device_password, x=100, y=100, timeoutMs=2000, device_id="test_device"))
                elapsed = time.monotonic() - t0
                self.assertTrue(res["ok"])
                self.assertIn("diff", res)
                self.assertFalse(res["diff"].get("noChange", False))
                self.assertIn("waitedMs", res)
                self.assertLess(elapsed, 1.2)

    async def test_shell_and_task_tools(self):
        """验证 shell_command, run_task, get_task, get_task_list, kill_task 工具调用及报文解析"""
        # 1. shell_command
        shell_resp = {
            "commandId": "cmd_shell_001",
            "success": True,
            "message": "Shell command executed successfully",
            "data": {
                "exitCode": 0,
                "stdout": "package:com.tencent.mm\npackage:com.kuaishou.nebula",
                "stderr": "",
                "useRoot": False,
                "isBackground": False,
            },
        }
        with patch.object(server.manager, "send", return_value=shell_resp) as mock_send:
            res = json.loads(
                await server.shell_command(
                    password=self.device_password,
                    command="pm list packages -3",
                    useRoot=False,
                    timeoutMs=10000,
                    isBackground=False,
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["exitCode"], 0)
            self.assertIn("package:com.tencent.mm", res["stdout"])
            mock_send.assert_called_once_with(
                "test_device",
                "shell_command",
                {"command": "pm list packages -3", "useRoot": False, "timeoutMs": 10000, "isBackground": False},
                self.device_password,
                timeout=max(server.CMD_TIMEOUT, 15.0),
                raw=True,
                allow_failure=True,
            )

        # 2. run_task
        task_resp = {
            "commandId": "cmd_task_001",
            "success": True,
            "message": "Task started",
            "data": {
                "taskName": "my_ping_job",
                "command": "ping -c 20 127.0.0.1",
                "useRoot": False,
            },
        }
        with patch.object(server.manager, "send", return_value=task_resp) as mock_send:
            res = json.loads(
                await server.run_task(
                    password=self.device_password,
                    command="ping -c 20 127.0.0.1",
                    taskName="my_ping_job",
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["taskName"], "my_ping_job")
            self.assertEqual(res["command"], "ping -c 20 127.0.0.1")

        # 3. get_task
        get_task_resp = {
            "commandId": "cmd_task_002",
            "success": True,
            "message": "Task status retrieved (status=COMPLETED)",
            "data": {
                "taskName": "my_ping_job",
                "command": "ping -c 20 127.0.0.1",
                "status": "COMPLETED",
                "exitCode": 0,
                "stdout": "64 bytes from 127.0.0.1",
                "stderr": "",
                "startTime": 1711000000000,
                "elapsedTimeMs": 20120,
            },
        }
        with patch.object(server.manager, "send", return_value=get_task_resp) as mock_send:
            res = json.loads(await server.get_task(password=self.device_password, taskName="my_ping_job", device_id="test_device"))
            self.assertTrue(res["ok"])
            self.assertEqual(res["status"], "COMPLETED")
            self.assertEqual(res["exitCode"], 0)
            self.assertEqual(res["elapsedTimeMs"], 20120)

        # 4. get_task_list
        list_resp = {
            "commandId": "cmd_task_003",
            "success": True,
            "message": "Task list retrieved successfully",
            "data": {
                "tasks": [
                    {
                        "taskName": "my_ping_job",
                        "command": "ping -c 20 127.0.0.1",
                        "status": "RUNNING",
                        "exitCode": None,
                        "startTime": 1711000000000,
                        "elapsedTimeMs": 5200,
                    }
                ]
            },
        }
        with patch.object(server.manager, "send", return_value=list_resp):
            res = json.loads(await server.get_task_list(password=self.device_password, device_id="test_device"))
            self.assertTrue(res["ok"])
            self.assertEqual(len(res["tasks"]), 1)
            self.assertEqual(res["tasks"][0]["taskName"], "my_ping_job")

        # 5. kill_task
        kill_resp = {
            "commandId": "cmd_task_004",
            "success": True,
            "message": "Task 'my_ping_job' killed successfully",
        }
        with patch.object(server.manager, "send", return_value=kill_resp):
            res = json.loads(await server.kill_task(password=self.device_password, taskName="my_ping_job", device_id="test_device"))
            self.assertTrue(res["ok"])
            self.assertEqual(res["taskName"], "my_ping_job")
            self.assertIn("killed successfully", res["message"])

    async def test_push_and_pull_file_and_wait_timeout(self):
        """测试 push_file、pull_file 以及 get_task 的 waitTimeoutMs 长轮询逻辑"""
        # 1. 测试 _truncate_output_str
        long_str = "A" * 200000
        truncated = server._truncate_output_str(long_str, max_chars=1000)
        self.assertIn("[... 服务端保护性截断", truncated)
        self.assertEqual(len(truncated), 1000 + len("\n\n[... 服务端保护性截断: 忽略中间 199000 字符以防溢出 ...]\n\n"))

        # 2. 测试 push_file
        shell_ok = {
            "commandId": "cmd_shell_1",
            "success": True,
            "data": {"exitCode": 0, "stdout": "-rw-r--r-- 1 root root 11 Oct 3 01:20 /sdcard/hello.txt", "stderr": ""},
        }
        with patch.object(server.manager, "send", return_value=shell_ok) as mock_send:
            res = json.loads(
                await server.push_file(
                    password=self.device_password,
                    remotePath="/sdcard/hello.txt",
                    content="hello world",
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["bytesWritten"], 11)
            self.assertEqual(res["remotePath"], "/sdcard/hello.txt")

        # 3. 测试 pull_file
        # mock send 针对 wc -c 返回 11，针对 base64 返回 aGVsbG8gd29ybGQ=
        import base64

        b64_content = base64.b64encode(b"hello world").decode("ascii")

        async def mock_shell(device_id, action, params, password, timeout=None, raw=False):
            cmd = params.get("command", "")
            if "wc -c" in cmd:
                return {"commandId": "cmd_wc", "success": True, "data": {"exitCode": 0, "stdout": "11", "stderr": ""}}
            elif "base64" in cmd:
                return {"commandId": "cmd_b64", "success": True, "data": {"exitCode": 0, "stdout": b64_content, "stderr": ""}}
            return {"commandId": "cmd_other", "success": True, "data": {"exitCode": 0, "stdout": "", "stderr": ""}}

        with patch.object(server.manager, "send", side_effect=mock_shell):
            res = json.loads(
                await server.pull_file(
                    password=self.device_password,
                    remotePath="/sdcard/hello.txt",
                    asBase64=False,
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["size"], 11)
            self.assertEqual(res["content"], "hello world")
            self.assertFalse(res["isBase64"])

        # 4. 测试 get_task waitTimeoutMs
        calls = 0

        async def mock_get_task_poll(device_id, action, params, password, timeout=None, raw=False):
            nonlocal calls
            calls += 1
            if calls == 1:
                return {
                    "commandId": "cmd_poll_1",
                    "success": True,
                    "data": {"taskName": "t1", "status": "RUNNING", "stdout": "running...", "stderr": ""},
                }
            else:
                return {
                    "commandId": "cmd_poll_2",
                    "success": True,
                    "data": {"taskName": "t1", "status": "COMPLETED", "exitCode": 0, "stdout": "done!", "stderr": ""},
                }

        with patch.object(server.manager, "send", side_effect=mock_get_task_poll):
            res = json.loads(
                await server.get_task(
                    password=self.device_password,
                    taskName="t1",
                    waitTimeoutMs=3000,
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertEqual(res["status"], "COMPLETED")
            self.assertEqual(res["stdout"], "done!")
            self.assertEqual(calls, 2)

    async def test_tap_batch_sequential_stable(self):
        """测试 tap(targets=[...]) 连续点击：支持混合坐标/bounds/text，每次点击后等待界面稳定，并返回首尾总 diff"""
        tree_step0 = self.mock_tree_data
        tree_step1 = {
            "packageName": "com.example.app",
            "screen": [1080, 2400],
            "root": {
                "className": "android.widget.FrameLayout",
                "bounds": "[0,0][1080,2400]",
                "children": [
                    {
                        "className": "android.widget.Button",
                        "text": "Confirm",
                        "bounds": "[200,400][600,500]",
                        "clickable": True,
                    }
                ],
            },
        }
        tree_step2 = {
            "packageName": "com.example.app",
            "screen": [1080, 2400],
            "root": {
                "className": "android.widget.FrameLayout",
                "bounds": "[0,0][1080,2400]",
                "children": [
                    {
                        "className": "android.widget.TextView",
                        "id": "done_label",
                        "text": "Done",
                        "bounds": "[100,100][400,200]",
                    }
                ],
            },
        }

        sent_coords = []

        async def mock_send(device_id, action, params, password, timeout=None, raw=False):
            self.assertEqual(action, "swipe_coordinates")
            sent_coords.append((params["startX"], params["startY"]))
            return {"commandId": f"cmd_{len(sent_coords)}", "success": True}

        poll_results = [
            (tree_step1, 520, None),
            (tree_step2, 510, None),
        ]

        with (
            patch.object(server, "_tree", return_value=tree_step0),
            patch.object(server.manager, "send", side_effect=mock_send),
            patch.object(server, "_poll_stable_tree", side_effect=poll_results) as mock_poll,
        ):
            res = json.loads(
                await server.tap(
                    password=self.device_password,
                    targets=[[100, 200], "Confirm"],
                    timeoutMs=2000,
                    device_id="test_device",
                )
            )
            self.assertTrue(res["ok"])
            self.assertTrue(res["batch"])
            self.assertEqual(res["totalSteps"], 2)
            self.assertEqual(res["completedSteps"], 2)
            self.assertEqual(sent_coords, [(100.0, 200.0), (400.0, 450.0)])
            self.assertEqual(mock_poll.call_count, 2)
            self.assertEqual(len(res["steps"]), 2)
            self.assertFalse(res["steps"][0]["noChange"])
            self.assertFalse(res["steps"][1]["noChange"])
            self.assertIn("diff", res)
            added_texts = [n.get("text") for n in res["diff"].get("added", [])]
            self.assertIn("Done", added_texts)

        # 空列表应报错
        with self.assertRaises(server.ToolError):
            await server.tap(password=self.device_password, targets=[], device_id="test_device")

        # 第 2 步组件未找到时，遇错即停并提示已完成前 1 步
        with (
            patch.object(server, "_tree", return_value=tree_step0),
            patch.object(server.manager, "send", side_effect=mock_send),
            patch.object(server, "_poll_stable_tree", return_value=(tree_step1, 500, None)),
        ):
            with self.assertRaises(server.ToolError) as ctx:
                await server.tap(
                    password=self.device_password,
                    targets=["[0,0][100,100]", {"text": "NonExistent"}],
                    device_id="test_device",
                )
            self.assertIn("第 2/2 步失败", str(ctx.exception))
            self.assertIn("前 1 步已完成", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
