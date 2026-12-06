# ControlMyPhone - MCP 与 Android 控制端对接与开发文档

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

### 关键特性
1. **纯正 WebSocket 双向长连接**：保持后台低延迟命令下发与实时结果回传。
2. **前台保活服务 (Foreground Service)**：集成 Android 常驻通知与电源白名单，防止后台休眠断连。
3. **无障碍自动化引擎 (Accessibility Service)**：无需 Root，实现精准布局解析与原生手势/按键模拟。
4. **智能布局去噪声 (Layout Denoise)**：自动过滤全空容器、非用户可见节点及冗余装饰节点，输出结构清爽的 UI 树，极大地减少 LLM 上下文 Token 占用。
5. **零信任指令级安全硬校验 (Mandatory Command Password)**：App 规定下发的**每一条操控指令 `params` 中必须包含 `password` 密码参数**，App 本地会进行强制硬比对，缺失或密码错误一律死拦截拒绝！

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

### 2.3 认证响应 (Server -> App)
服务器校验 `deviceId` 与 `password` 后回复认证结果：

```json
{
  "type": "auth_response",
  "success": true,
  "message": "Authentication successful"
}
```

---

## 3. 服务器命令下发格式与零信任安全规范 (Server -> App)

服务器下发指令时，发送以下统一结构的 JSON 数据。**注意：为防止未授权指令操控设备，每一条 command 指令的 `params` 参数字典中必须携带 `password` 设备密钥！**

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

## 4. 详细指令清单

### 4.1 获取当前屏幕控件树 (`get_ui_tree`)
获取当前前台应用包名及 UI 控件树层次结构，自动去噪声。

- **Action**: `get_ui_tree`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `cleanNoise` (Boolean, 可选, 默认 `true`): 是否开启布局去噪声过滤

**请求示例**:
```json
{
  "type": "command",
  "commandId": "cmd_001",
  "action": "get_ui_tree",
  "params": {
    "password": "<DEVICE_PASSWORD>",
    "cleanNoise": true
  }
}
```

---

### 4.2 点击控件 (`click_node`)
通过文本、ID、类名或 Bounds 坐标匹配并点击指定 UI 节点。

- **Action**: `click_node`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `text` (String, 可选): 控件显示文本或 Description
  - `id` (String, 可选): 控件 Resource ID
  - `className` (String, 可选): 控件类名
  - `bounds` (String, 可选): 控件物理坐标区域 `"[left,top][right,bottom]"`

---

### 4.3 方向/组件滑动 (`swipe_direction`)
根据方向或控件在指定边界内滑动，支持设置起点长按毫秒数。

- **Action**: `swipe_direction`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `direction` (String, 可选, 默认 `"up"`): `"up"` | `"down"` | `"left"` | `"right"`
  - `distanceRatio` (Float, 可选, 默认 `0.5`): 滑动距离占组件/屏幕比例
  - `durationMs` (Long, 可选, 默认 `300`): 滑动手势耗时(毫秒)
  - `longPressMs` (Long, 可选, 默认 `0`): 在起点按住保持的长按毫秒数
  - `startText` / `startId` / `startBounds` (String, 可选): 滑动起点控件
  - `endText` / `endId` / `endBounds` (String, 可选): 滑动终点控件

---

### 4.4 坐标/组件拖拽滑动 (`swipe_coordinates`)
控制滑动起点与终点物理坐标或组件间平滑拖拽。

- **Action**: `swipe_coordinates`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `startX`, `startY`, `endX`, `endY` (Float, 可选): 起点/终点物理坐标
  - `startText` / `startId` / `startBounds` (String, 可选): 起点控件
  - `endText` / `endId` / `endBounds` (String, 可选): 终点控件
  - `durationMs` (Long, 可选, 默认 `300`): 滑动耗时(毫秒)
  - `longPressMs` (Long, 可选, 默认 `0`): 在起点按住保持的长按毫秒数

---

### 4.5 输入文本 (`input_text`)
- **Action**: `input_text`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `text` (String, 必填): 输入文本
  - `targetText` / `targetId` (String, 可选): 目标输入框

---

### 4.6 按键操作 (`press_key`)
- **Action**: `press_key`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `key` (String, 必填): `"back"` | `"home"` | `"recents"` | `"notifications"` | `"quick_settings"` | `"power"`

---

### 4.7 打开 App (`open_app`)
- **Action**: `open_app`
- **Params**:
  - `password` (String, **必填**): 设备认证密码
  - `packageName` (String, 必填): 应用包名

---

### 4.8 截屏 (`take_screenshot`)
- **Action**: `take_screenshot`
- **Params**:
  - `password` (String, **必填**): 设备认证密码

---

## 5. App 命令执行响应格式 (App -> Server)

```json
{
  "type": "response",
  "commandId": "cmd_001",
  "success": true,
  "message": "Swipe executed successfully",
  "data": { ... }
}
```
