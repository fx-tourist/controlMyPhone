# ControlMyPhone - MCP 与 Android 控制端最新开发与对接文档

## 1. 架构设计与通信原理

`ControlMyPhone` 是一个允许外部 Agent (LLM / MCP 服务器) 远程控制 Android 手机的客户端应用。

```
+------------------+         WebSocket (JSON)         +----------------------+
|   MCP Server     | <==============================> | ControlMyPhone (App) |
| (Python/Node.js) |  (Long connection / Commands)    | (Android Service)    |
+------------------+                                  +----------------------+
         ^                                                       |
         | Tool Calls                                            v
+------------------+                                  +----------------------+
|    LLM Agent     |                                  | AccessibilityService |
| (Claude/Cursor)  |                                  |  (UI Automation)     |
+------------------+                                  +----------------------+
```

### 关键架构与最新特性 (v2.1.x)
1. **纯正 WebSocket 双向长连接**：保持后台低延迟命令下发与实时结果回传，具备 5 秒感知与指数退避重连机制。
2. **前台保活与熄屏策略**：集成常驻通知与后台 1px 系统悬浮层，提供【熄屏保持连接】（设备长时间待命）与【熄屏快速断开】（安全省电优先）双模式切换。
3. **多窗口控件树合成（按 Z 轴顺序）**：
   - 全量遍历 `windows` 列表，按 `window.layer` 从底到顶深度合并 Activity 主界面与顶层任务/弹窗/Dialog。
   - 每次抓取前自动触发 `r.refresh()` 强制刷新 AMS IPC 节点缓存，完美解决页面切换或弹窗弹出时的无障碍节点滞后问题。
4. **包名精确定位 (`primaryPackage`)**：
   - 优先使用原生 `rootInActiveWindow.packageName`；
   - 包含硬核系统桌面与黑名单拦截（自动过滤 `com.miui.home`、`com.miui.gesture`、`com.android.systemui`、`android`），绝不会误报桌面包名。
5. **App 侧 100% 原始控件树零裁切上报**：
   - App 侧移除任何遮挡与噪声裁切逻辑，原汁原样上报 100% 全量原始无障碍节点树，全部后处理精简由服务端 (`server.py`) 统一掌控。
   - `maxNodes` 默认解封为 `Int.MAX_VALUE`，绝不提前截断页面后半段节点。
6. **触控速度归零与终点停顿 (`pauseMs`)**：
   - 手势滑动到达终点后静止按住 `pauseMs` 毫秒（默认 100ms）再抬手，使触控速度归零，彻底解决列表惯性过滑、拼图验证码对不准与拖拽落点偏差。
7. **软键盘隐抑与自动恢复**：
   - 远程点击、滑动、输入、界面读取/截图和应用切换前，按需通过系统正常返回流程收起已经显示的软键盘；全程保持自动输入模式，操作结束、失败、取消及断线后均允许正常输入。显式返回键保持系统原有语义。
   - 无键盘时直接执行；有键盘时先确认显示过渡结束，再收起并等待实际输入法窗口消失、应用布局连续稳定 200ms 后执行，总等待上限 2 秒，超时返回明确失败。API 34 起利用窗口转换时间戳，结合系统动画倍率判断过渡；不增加旧坐标拦截或额外重试。
8. **应用强行停止 (`close_app`)**：
   - 自动跳转系统设置详情页，自动寻找到“强行停止”按钮与确认弹窗并执行点击，100% 彻底关闭目标后台应用。
9. **Shell 与 Root 提权指令 (`shell_command`)**：
   - 支持以普通 Shell (`sh`) 或 Root (`su`) 最高特权执行 Linux/ADB 命令行指令，支持前台长超时与后台 `nohup` 离线派发。
10. **异步 Shell 任务管理器 (Task Management System)**：
    - 支持后台调度耗时 Shell/Root 任务，具备 `run_task`、`get_task`、`get_task_list`、`kill_task` 完整生命周期管理。
    - **即读即销**：`get_task` 提取已完成任务后自动删除任务对象与输出存储，保持低内存占用。
11. **自动递增 Build 版本号**：
    - 每次构建部署自动更新 `VERSION_CODE`，首页标题动态绑定 `v2.1.X` 构建版本。

---

## 2. WebSocket 连接与认证协议

### 2.1 端点与握手
- **传输协议**：`ws://` 或 `wss://`
- **数据格式**：UTF-8 JSON

### 2.2 设备认证 (App -> Server)
WebSocket 建立成功后，App 会**立刻主动**向服务器发送身份认证报文：

以下为字段示意模板，不包含实际设备信息，不能直接用于连接。尖括号内容须由运行时数据替换；真实报文中的 appVersionCode 必须是整数，deviceToken 必须是随机生成的 64 位小写十六进制字符串。

```json
{
  "type": "auth",
  "deviceId": "<DEVICE_ID>",
  "clientName": "<CLIENT_NAME>",
  "appVersionCode": "<APP_VERSION_CODE>",
  "appVersionName": "<APP_VERSION_NAME>",
  "deviceToken": "<DEVICE_TOKEN_64_HEX>",
  "password": "<DEVICE_PASSWORD>",
  "deviceModel": "<DEVICE_MODEL>",
  "androidVersion": "<ANDROID_VERSION>"
}
```

`clientName` 是 App 和 Agent 唯一使用的客户端名称。MCP 工具通过可选的 `client_name` 选择客户端，单台时可省略。
`deviceId` 只存在于内部握手与凭证映射，不显示在 App、不供用户填写，也不作为公开 MCP 参数。
App 和服务端均执行 Unicode NFKC 规范化、去除首尾空白，并要求名称为 1–40 个
Unicode 码点，不包含控制、格式或孤立代理字符。服务端以规范化后再 casefold 的名称
检查名称归属；首次授权成功后，名称与内部安全凭证持久绑定，离线仍保留。
同一凭证可沿用或修改自己的名称，其他凭证使用已归属名称时拒绝连接；
首次授权批准时再次原子检查，避免并发抢名。
当前服务端最低兼容客户端 versionCode 为 42。
客户端未上报版本号或版本不兼容时，服务器返回 APP_VERSION_TOO_OLD，拒绝执行设备操作。

首次连接时，服务器先将未绑定设备登记为「等待授权」，不会下发操作或设备密码。
Agent 可调用 `request_device_authorization(client_name="<CLIENT_NAME>", ttlSeconds=120)`；普通操作遇到待授权
设备时，也会创建或复用同一个请求，并向 Agent 返回校验码与确认说明。
App 弹出包含相同 8 位校验码的确认框，设备拥有者核对后点击「一致，允许」或「拒绝」，
无需手填或复制配对码。后台通过独立授权通知引导进入 App 确认，隐藏 Agent 操作提示的
偏好不会隐藏此授权窗口。Agent 可用 `get_device_authorization(request_id, waitTimeoutMs=0)`
查询结果；只有拥有者批准后，才将身份绑定并允许后续工具调用，拒绝/过期/断线不授权。

`deviceToken` 为 App 随机生成的 256 位身份凭证（64 位小写 hex），按服务器 origin
隔离并私有持久化，不展示、不进入系统备份。未知设备的自证明 ID 是 `dev_` 加
`SHA256(token原始32字节)` 的前 32 位 hex，防止仅知道 ID 的客户端抢占首次待授权连接。
旧版未绑定 ID 在收到 `DEVICE_ID_MIGRATION_REQUIRED` 后，App 校验服务器给出的 ID 与
本地推导值一致，按 origin 保存并自动重连；已绑定旧 ID 仍须验证原有凭证。
首次批准后服务器只保存凭证哈希，App 后续凭原凭证自动连接，不再反复弹确认。

待授权协议：服务器发送 `authorization_pending`，Agent 发起请求后发送
`authorization_request`（`requestId`、`verificationCode`、`expiresAtMs`、`agentName`）；
App 确认时回 `authorization_response`（`requestId`、同一校验码、布尔 `approved`）。
App 仅在收到 `auth_response` 且 `identityVerified:true` 后执行任何操作。
`password` 是独立的 Agent 操作授权密码，仍由 App 逐条校验，服务器不保存操作密码。
管理员旧配对码端点仅保留为兼容恢复路径，不是 App 34 的日常连接流程。
示例中的凭证为占位示例，不能用于真实设备。

重名示例响应如下，App 显示 `message` 并停止自动重试，用户修改名称后重新连接：

```json
{
  "type": "auth_response",
  "success": false,
  "reasonCode": "CLIENT_NAME_TAKEN",
  "message": "客户端名称「<CLIENT_NAME>」已被其他在线设备使用，请修改名称后重试"
}
```

名称格式无效时 `reasonCode` 为 `INVALID_CLIENT_NAME`。在线设备断开后释放名称占用。

### 2.3 认证响应 (Server -> App)
```json
{
  "type": "auth_response",
  "success": true,
  "identityVerified": true,
  "message": "Connected"
}
```

---

## 设备端操作序列

MCP 界面操作统一通过 run_sequence 发起；服务端将 tool / args 解析为设备端的 action / params。设备端先校验序列再按顺序执行，步骤不得覆盖外层身份或密码。press_key 新增 enter，可提交当前编辑器操作。截图前会清理序列完成提示。

下文的单项 action 用于描述设备端协议，不再分别作为公开 MCP 工具。MCP 调用示例见 [服务端协议](server-protocol.md)。

## 3. 服务器命令下发统一规范 (Server -> App)

每一条 command 指令的 `params` 参数字典中**必须携带 `password` 设备密钥**：

```json
{
  "type": "command",
  "commandId": "cmd_唯一识别码",
  "action": "动作名称",
  "params": {
    "password": "<DEVICE_PASSWORD>",
    ...
  }
}
```

---

## 4. 详细指令与工具清单

### 4.1 获取当前屏幕控件树 (`get_ui_tree`)
获取前台应用包名及 UI 控件树层次结构（多窗口弹窗自动合成）。

- **Action**: `get_ui_tree`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `cleanNoise` (Boolean, 可选, 默认 `true`): 是否由服务端后处理过滤噪声
  - `maxDepth` (Int, 可选, 默认 `0` 即 `100`): 控件树最大解析深度
  - `maxNodes` (Int, 可选, 默认 `0` 即不限制 `Int.MAX_VALUE`): 控件树最大解析节点总数

**响应 `data` 示例**:
```json
{
  "packageName": "com.kuaishou.nebula",
  "root": {
    "id": "com.kuaishou.nebula:id/btn_task",
    "text": "翻倍任务",
    "desc": null,
    "className": "android.widget.TextView",
    "bounds": "[100,2200][370,2340]",
    "clickable": true,
    "scrollable": false,
    "editable": false,
    "selected": true,
    "checked": false,
    "visible": true,
    "children": []
  }
}
```

---

### 4.2 点击控件 (`click_node`)
匹配并点击指定 UI 节点，优先触发真实物理手势 Tap 穿透 H5/小程序/Flutter，并返回状态校验。

- **Action**: `click_node`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `text` (String, 可选): 控件显示文本或 Description
  - `id` (String, 可选): 控件 Resource ID
  - `bounds` (String, 可选): 控件物理坐标区域 `"[left,top][right,bottom]"`
  - `useGesture` (Boolean, 可选, 默认 `true`): 是否优先使用真实手势 Tap 点击

---

### 4.3 方向/组件滑动 (`swipe_direction`)
- **Action**: `swipe_direction`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `direction` (String, 可选, 默认 `"up"`): `"up"` | `"down"` | `"left"` | `"right"`
  - `distanceRatio` (Float, 可选, 默认 `0.5`): 滑动距离占组件/屏幕比例
  - `durationMs` (Long, 可选, 默认 `300`): 滑动手势耗时(毫秒)
  - `longPressMs` (Long, 可选, 默认 `0`): 起点长按毫秒数
  - `pauseMs` (Long, 可选, 默认 `100`): 终点静止停顿毫秒数，用于归零惯性速度
  - `startText` / `startId` / `startBounds` (String, 可选): 起点控件限制
  - `endText` / `endId` / `endBounds` (String, 可选): 终点控件限制

---

### 4.4 坐标/组件拖拽滑动 (`swipe_coordinates`)
- **Action**: `swipe_coordinates`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `startX`, `startY`, `endX`, `endY` (Float, 可选): 坐标
  - `startText` / `startId` / `endText` / `endId` (String, 可选): 起终点控件
  - `durationMs` (Long, 可选, 默认 `300`)
  - `longPressMs` (Long, 可选, 默认 `0`): 起点长按毫秒数
  - `pauseMs` (Long, 可选, 默认 `100`): 终点静止停顿毫秒数

---

### 4.5 输入文本 (`input_text`)
- **Action**: `input_text`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `text` (String, 必填): 输入文本
  - `targetText` / `targetId` (String, 可选): 目标输入框

---

### 4.6 触发系统按键 (`press_key`)
- **Action**: `press_key`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `key` (String, 必填): `"back"` | `"home"` | `"recents"` | `"notifications"` | `"quick_settings"` | `"power"`

---

### 4.7 启动与关闭应用 (`open_app` / `close_app`)
- **Action**: `open_app` / `close_app`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `packageName` (String, 必填): 应用包名
  - `force` (Boolean, 可选, 默认 `true`): `close_app` 是否通过设置页自动强行停止进程

---

### 4.8 压缩截图 (`take_screenshot`)
- **Action**: `take_screenshot`
- **Params**:
  - `password` (String, **必填**): 设备密码
  - `maxWidth` (Int, 可选, 默认 `1280`): 图像最大宽度（`0` 表示无损原图）
  - `quality` (Int, 可选, 默认 `60`): JPEG 质量 (10~100)

**响应 `data` 包含**: `image` (Base64), `width`, `height`, `originalWidth`, `originalHeight`, `scaleRatio`。

---

### 4.9 执行 Shell / ADB 命令 (`shell_command`)
- **Action**: `shell_command`
- **Params**:
  - `password` (String, **必填**): 设备密码
  - `command` (String, **必填**): 要执行的 Shell 命令 (如 `"pm list packages -3"`, `"dumpsys battery"`)
  - `useRoot` (Boolean, 可选, 默认 `false`): `true` 使用 `su` 执行，`false` 使用普通 `sh`
  - `timeoutMs` (Long, 可选, 默认 `10000`): 超时毫秒数，`<=0` 代表 1 小时，正数最多 1 小时
  - `isBackground` (Boolean, 可选, 默认 `false`): `true` 时后台 `nohup` 异步派发，立刻回包

所有执行路径（无障碍服务、无障碍未开启的降级路径、App 调试和异步任务）共用 UTF-8
执行器，并行排空 stdout/stderr，每路最多保留 100 万字符，超出后继续读取但标记截断。
Shell 不受 UI 操作 20 秒看门狗限制，外层等待为命令自身期限加 5 秒清理余量。
超时、取消或 `kill_task` 会清理独立 Android 进程组，防止 sleep/管道子进程继续运行。
后台模式日志写入 App 私有 files 目录中的 `control_shell.log`（Root 为独立的
`control_shell_root.log`），具体绝对路径通过响应 stdout 返回，无需共享存储权限。

**响应 `data` 结构**:
```json
{
  "exitCode": 0,
  "timedOut": false,
  "stdout": "package:com.tencent.mm\npackage:com.kuaishou.nebula",
  "stderr": "",
  "useRoot": false,
  "isBackground": false
}
```

---

### 4.10 异步 Shell 任务调度系统 (`run_task` / `get_task` / `get_task_list` / `kill_task`)

用于调度和管理耗时或长期常驻的 Shell/Root 后台任务。

#### A. 启动异步任务 (`run_task`)
- **Action**: `run_task`
- **Params**:
  - `password` (String, **必填**): 设备密码
  - `command` (String, **必填**): 要在后台运行的 Shell/Root 命令
  - `taskName` (String, 可选): 任务自定义唯一名称，不传则自动随机生成 (如 `<TASK_NAME>`)
  - `useRoot` (Boolean, 可选, 默认 `false`): 是否 Root 执行

**响应**:
```json
{
  "success": true,
  "message": "该命令已经运行，使用 mcp get (taskName='<TASK_NAME>') 获取返回值",
  "data": {
    "taskName": "<TASK_NAME>",
    "command": "ping -c 20 127.0.0.1",
    "useRoot": false
  }
}
```

#### B. 查询任务结果 (`get_task`)
- **Action**: `get_task`
- **Params**:
  - `password` (String, **必填**): 设备密码
  - `taskName` (String, **必填**): 任务唯一名称

**特性**：
- **运行中 (`RUNNING`)**：返回当前状态及实时已累积的 `stdout`/`stderr`，保留任务。
- **已完成 (`COMPLETED`/`FAILED`/`KILLED`)**：返回完整 `stdout`, `stderr`, `exitCode`，并**自动清理销毁该任务与内存存储**！

**响应 `data` 结构**:
```json
{
  "taskName": "<TASK_NAME>",
  "command": "ping -c 20 127.0.0.1",
  "status": "COMPLETED",
  "exitCode": 0,
  "stdout": "PING 127.0.0.1 (127.0.0.1) 56(84) bytes of data.\n...",
  "stderr": "",
  "startTime": 1711000000000,
  "elapsedTimeMs": 20150
}
```

#### C. 查询任务列表 (`get_task_list`)
- **Action**: `get_task_list`
- **Params**: `password` (String, **必填**)
- **响应 `data`**: `{ "tasks": [{ "taskName": "...", "status": "RUNNING", ... }] }`

#### D. 杀死后台任务 (`kill_task`)
- **Action**: `kill_task`
- **Params**: `password` (String, **必填**), `taskName` (String, **必填**)
- **响应**: 强制终止指定任务进程并将状态标记为 `KILLED`，随后移除释放。

---

## 5. App 统一响应格式 (App -> Server)

```json
{
  "type": "response",
  "commandId": "cmd_001",
  "success": true,
  "message": "Action executed successfully",
  "data": { ... }
}
```

## 6. App 偏好设置

- 偏好设置中的“隐藏 Agent 调用的底部操作提示”默认关闭。开启后停止显示底部操作提示，不影响日志、前台通知或控件边框高亮。
