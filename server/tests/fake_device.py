"""假设备: 模拟 ControlMyPhone App 的 WebSocket 行为, 用于本地联调。

按真实 App 的密钥模型工作: 服务器转发来的每条命令都带 password,
密码不对就回 success=false —— 即校验发生在设备侧, 服务器不持有密钥。
"""
import asyncio, base64, io, json, os

URL = os.environ.get("FAKE_WS", "ws://127.0.0.1:8092/ws/device")
DEVICE_ID = os.environ.get("FAKE_DEVICE_ID", "dev_test001")
PASSWORD = os.environ.get("FAKE_PASSWORD", "local-test-device-password")
DEVICE_TOKEN = os.environ.get("FAKE_DEVICE_TOKEN", "")
PAIRING_CODE = os.environ.get("FAKE_PAIRING_CODE", "")
SCREEN = [1080, 2400]  # 和下面组件树的 bounds 一致; 真机 App 取树时也会带屏幕尺寸
_SHOTS: dict = {}


def shot_jpeg(maxWidth: int = 0) -> bytes:
    """按 maxWidth 生成截图: 0 或 >= 屏宽 = 原图; 否则等比缩小 (与真机 App 的画质压缩行为一致)。

    模拟截图缩放；截图像素坐标与设备坐标需要按比例转换，
    服务端的 tap(imageX/imageY) 与网格工具都必须按这个比例换算。
    """
    try:
        from PIL import Image, ImageDraw
    except Exception:
        return base64.b64decode(JPEG)  # 没装 Pillow 就退回 1x1 占位图
    w = SCREEN[0] if (not maxWidth or maxWidth >= SCREEN[0]) else int(maxWidth)
    h = max(1, round(SCREEN[1] * w / SCREEN[0]))
    if (w, h) not in _SHOTS:
        img = Image.new("RGB", (w, h), (28, 52, 110))
        d = ImageDraw.Draw(img)
        d.rectangle([0, 0, w - 1, h - 1], outline=(255, 255, 255), width=max(1, w // 100))
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=80)
        _SHOTS[(w, h)] = buf.getvalue()
    return _SHOTS[(w, h)]


JPEG = "/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AKp//2Q=="


BOX = {"text": ""}  # 模拟网页输入框里的字: input_text 之后才在树里出现(真机 WebView 就是这样)
TASKS: dict = {}


def node(cls, bounds, text=None, desc=None, id=None, clickable=False, scrollable=False, editable=False, children=None):
    return {"id": id, "text": text, "desc": desc, "className": cls, "bounds": bounds,
            "clickable": clickable, "scrollable": scrollable, "editable": editable,
            "children": children or []}


EMPTY_ROOT = False  # 模拟真机"窗口读不到时 App 回 {"root": {}}", 由 show_prompt 切换


SCROLL = {"offset": 0}  # 列表滚动量: 手指上滑(内容上移) -> +1, 下滑 -> -1 —— 模拟真机的可滚动列表


def _list_tree():
    """一个可滚动列表, 可视区 [800,1000][1400,1400]:
    "深层选项" 初始在可视区下方(offscreen), 要滑动才进得来;
    "够不到的选项" 永远在下方 —— 用来验证"滚不进来就明确失败"。"""
    deep_y = 1500 - SCROLL["offset"] * 150
    return node("android.widget.ListView", "[800,1000][1400,1400]", scrollable=True, clickable=True, children=[
        node("android.view.View", f"[820,{deep_y}][1380,{deep_y + 80}]", text="深层选项", clickable=True),
        node("android.view.View", "[820,2400][1380,2480]", text="够不到的选项", clickable=True),
    ])


class Reject(Exception):
    """模拟真机 App 拒绝执行(success:false + message)。"""


CLICKED_ON = {"v": False}


def reply(action, params):
    global EMPTY_ROOT
    if action == "show_prompt" and (params or {}).get("message") == "__reset_click__":
        CLICKED_ON["v"] = False
        return {"ok": True}
    if action == "click_node":
        p = params or {}
        # 复刻真机 App: click_node 按控件匹配, 命中后真的改变界面(这里用"多一个节点"表示已生效)
        if p.get("bounds") == "[100,80][300,140]":
            CLICKED_ON["v"] = True
            return {"clicked": True, "verified": True}
        if p.get("bounds") == "[40,200][900,260]":
            # 复刻 WebView: 无障碍点击"成功"但界面/控件树都不变 -> 服务端**不许**再补一次坐标手势(会变双击)
            return {"clicked": True, "verified": False}
        if p.get("bounds"):
            # 按 bounds 无法匹配节点时，模拟 success:false 响应
            raise Reject(f"未能在屏幕上找到匹配的节点 (bounds='{p.get('bounds')}')")
        # 按 text/id/className 匹配(套件里不细究); 带回 params 便于断言"服务端确实转发了参数"
        return {"clicked": True, "verified": False, "echo": action, "params": params}
    if action == "input_text":
        BOX["text"] = (params or {}).get("text") or ""
        return {"echo": action, "params": params, "typed": BOX["text"]}
    if action == "show_prompt" and str((params or {}).get("message", "")).startswith("__set_box__"):
        BOX["text"] = str(params["message"]).split("__set_box__", 1)[1]  # 测试用: 环外改输入框内容
        return {"ok": True}
    if action == "show_prompt" and (params or {}).get("message") == "__reset_box__":
        BOX["text"] = ""
        return {"ok": True}
    if action == "show_prompt" and (params or {}).get("message") == "__reset_scroll__":
        SCROLL["offset"] = 0  # 测试用: 把列表滚回顶部
        return {"ok": True, "offset": 0}
    if action == "show_prompt" and (params or {}).get("message") == "__empty_root__":
        EMPTY_ROOT = not EMPTY_ROOT  # 测试用开关
        return {"ok": True, "emptyRoot": EMPTY_ROOT}
    if action == "get_ui_tree":
        if EMPTY_ROOT:
            return {"packageName": "com.tencent.mm", "root": {}}
        # 复刻真机 App 的 cleanNoise=(默认)true 行为: 它会把整段 WebView 内容当噪声删掉
        # 模拟过滤后丢失界面内容的情况，用于检查 cleanNoise 参数传递。
        scroll_kids = [
            node("android.widget.TextView", "[40,200][900,260]", text="你好",
                 id="com.tencent.mm:id/msg"),
            # 叶子壳子: 无文字、不可点、不可编辑 -> 只该留个 className
            node("android.widget.ImageView", "[700,200][760,260]", id="com.tencent.mm:id/icon"),
        ]
        scroll_kids.append(_list_tree())  # 可滚动列表(带屏外项), 用来验证 offscreen 标记与自动滚动
        scroll_kids.append(node("android.widget.EditText", "[100,940][800,1010]", text=BOX["text"] or None,
                                id="_Q0", clickable=True, editable=True))  # 文本输入用例
        if not params.get("cleanNoise"):
            scroll_kids.append(node("android.webkit.WebView", "[0,400][1080,900]", scrollable=True, children=[
                node("android.widget.TextView", "[40,450][900,510]", text="网页里的文字"),
            ]))
        # 故意包两层空壳容器, 用来验证服务端的合并/瘦身
        # 此测试响应故意省略 screen 字段，用于覆盖服务端的
        # 根节点边界推断路径，并检查缺少 screen 时的点击坐标换算
        return {"packageName": "com.tencent.mm",
                "root": node("android.widget.FrameLayout", "[0,0][1080,2400]", children=[
                    node("android.view.View", "[0,0][1080,2400]", children=[
                        node("android.view.View", "[0,0][1080,2400]", children=[
                            node("android.widget.TextView", "[100,80][300,140]", text="工作群",
                                 id="com.tencent.mm:id/chat_title", clickable=True),
                            *([node("android.widget.TextView", "[100,180][560,240]", text="已进入群聊")]
                              if CLICKED_ON["v"] else []),
                            node("android.widget.ScrollView", "[0,140][1080,2300]", scrollable=True, children=scroll_kids),
                        ]),
                    ]),
                ])}
    if action == "swipe_coordinates":
        p = params or {}
        if float(p.get("startY", 0)) != float(p.get("endY", 0)):  # 真正的滑动(tap 是 start==end)
            # 手指上滑(startY>endY) -> 内容上移 -> offset 增大 -> 列表项 y 变小
            SCROLL["offset"] = SCROLL["offset"] + (1 if float(p["startY"]) > float(p["endY"]) else -1)
        return {"echo": action, "params": params, "offset": SCROLL["offset"]}
    if action == "take_screenshot":
        return {"image": "data:image/jpeg;base64," + base64.b64encode(
            shot_jpeg(int((params or {}).get("maxWidth") or 0))).decode()}
    if action == "get_installed_apps":
        return {"apps": [{"appName": "微信", "packageName": "com.tencent.mm", "isSystemApp": False}]}
    if action == "shell_command":
        p = params or {}
        return {
            "exitCode": 0,
            "stdout": f"executed: {p.get('command')}\npackage:com.tencent.mm",
            "stderr": "",
            "useRoot": bool(p.get("useRoot")),
            "isBackground": bool(p.get("isBackground")),
        }
    if action == "run_task":
        p = params or {}
        t_name = p.get("taskName") or f"task_{os.urandom(3).hex()}"
        TASKS[t_name] = {
            "taskName": t_name,
            "command": p.get("command", ""),
            "status": "COMPLETED",
            "exitCode": 0,
            "stdout": f"output of {p.get('command')}",
            "stderr": "",
            "startTime": 1711000000000,
            "elapsedTimeMs": 100,
        }
        return {"taskName": t_name, "command": p.get("command", ""), "useRoot": bool(p.get("useRoot"))}
    if action == "get_task":
        p = params or {}
        t_name = p.get("taskName", "")
        if t_name not in TASKS:
            raise Reject(f"Task '{t_name}' not found")
        return TASKS.pop(t_name)
    if action == "get_task_list":
        return {"tasks": list(TASKS.values())}
    if action == "kill_task":
        p = params or {}
        t_name = p.get("taskName", "")
        TASKS.pop(t_name, None)
        return {"taskName": t_name}
    return {"echo": action, "params": params}


async def _connect(websockets, retries=15, delay=2):
    """服务端可能还没起来, 重试几次再放弃。"""
    for i in range(retries):
        try:
            return await websockets.connect(URL)
        except OSError as exc:
            print(f"waiting for {URL} ({i + 1}/{retries}): {exc}", flush=True)
            await asyncio.sleep(delay)
    raise SystemExit(f"连不上 {URL}")


async def main():
    import websockets
    # 服务端一重启/断线, 假设备要自己回来 —— 否则每次重启服务都得手动再拉一次
    while True:
        try:
            ws = await _connect(websockets)
            async with ws:
                await ws.send(json.dumps({"type": "auth", "deviceId": DEVICE_ID, "password": PASSWORD,
                                          "deviceModel": "Synthetic Test Device", "androidVersion": "test",
                                          "appVersionCode": 33, "appVersionName": "test",
                                          "deviceToken": DEVICE_TOKEN, "pairingCode": PAIRING_CODE}))
                print("auth_response:", await ws.recv(), flush=True)
                async for raw in ws:
                    msg = json.loads(raw)
                    if msg.get("type") == "ping":
                        await ws.send(json.dumps({"type": "pong", "deviceId": DEVICE_ID, "timestamp": 0}))
                        continue
                    if msg.get("type") != "command":
                        continue
                    print("cmd:", msg["action"], msg.get("commandId"), flush=True)
                    if msg.get("password") != PASSWORD:
                        await ws.send(json.dumps({"type": "response", "commandId": msg["commandId"],
                                                  "success": False, "message": "设备密钥错误, 拒绝执行"}))
                        continue
                    if msg.get("action") == "close_app":
                        # 按 App 侧协议: close_app 成功只回 message, 不带 data —— 验证服务端能把 message 带回来
                        pkg = (msg.get("params") or {}).get("packageName")
                        await ws.send(json.dumps({"type": "response", "commandId": msg["commandId"], "success": True,
                                                  "message": f"已成功强行关闭应用 '{pkg}'"}, ensure_ascii=False))
                        continue
                    prm = msg.get("params") or {}
                    note = "ok"
                    if msg["action"] == "swipe_coordinates" and prm.get("startX") is not None:
                        # 真机 App 对任何手势(含单点触摸)都回"滑动"文案 —— 假设备保持一致, 用来钉住服务端的措辞改写
                        note = (f"从 ({prm.get('startX')}, {prm.get('startY')}) "
                                f"成功滑动至 ({prm.get('endX')}, {prm.get('endY')})")
                    try:
                        rp = reply(msg["action"], msg.get("params"))
                    except Reject as rej:
                        await ws.send(json.dumps({"type": "response", "commandId": msg["commandId"],
                                                  "success": False, "message": str(rej)}, ensure_ascii=False))
                        continue
                    await ws.send(json.dumps({"type": "response", "commandId": msg["commandId"], "success": True,
                                              "message": note, "data": rp}, ensure_ascii=False))
        except SystemExit:
            raise  # 一开始就连不上 -> 直接退出, 别无限重试
        except Exception as exc:
            print(f"连接断开({exc.__class__.__name__}: {exc}), 2s 后重连", flush=True)
        await asyncio.sleep(2)


if __name__ == "__main__":
    if not DEVICE_TOKEN:
        raise SystemExit("Set FAKE_DEVICE_TOKEN and obtain a pairing code for FAKE_DEVICE_ID first")
    asyncio.run(main())
