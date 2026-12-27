# 服务端与 MCP 协议

当前服务端要求客户端 versionCode 不低于 42。设备操作密码由 Android 校验；服务端不持久保存密码。首次连接由拥有者在手机上核对校验码并批准，后续使用设备身份凭据重连。

## 公开工具

当前公开 15 个工具，完整参数见 [工具契约](../server/tool_contract.json)。

| 类别 | 工具 |
| --- | --- |
| 设备与授权 | list_devices、request_device_authorization、get_device_authorization |
| 界面查询 | diff_tree、take_screenshot、grid_action（preview / zoom）、get_installed_apps |
| 界面操作 | run_sequence |
| Shell 与任务 | shell_command、run_task、get_task、get_task_list、kill_task |
| 文件 | push_file、pull_file |

独立的点击、滑动、输入、按键和应用切换等操作入口已移除，统一通过 run_sequence 调用；单步操作也使用序列。旧 Agent 需要刷新 MCP 工具缓存。grid_action 的点击也必须通过序列。

## 序列示例

以下凭据与设备名称均为占位符：

```json
{
  "password": "<DEVICE_PASSWORD>",
  "client_name": "<CLIENT_NAME>",
  "steps": [
    {"tool": "tap", "args": {"x": 100, "y": 200}},
    {"tool": "wait", "args": {"durationMs": 300}},
    {"tool": "type_into", "args": {"text": "<INPUT_TEXT>", "clickFirst": false}},
    {"tool": "press_key", "args": {"key": "enter"}}
  ],
  "intervalMs": 100,
  "diffMode": "final",
  "stopOnError": true
}
```

- steps 为 1–50 步，执行前先校验整段参数。步骤采用 tool / args 结构；服务端将可合并操作发送到 Android 执行。
- 密码和客户端名称只在外层提供，步骤内部不得覆盖身份或密码。
- intervalMs 默认为 100，范围 0–5000；只在相邻的非 wait 步骤间等待，显式 wait 替代两侧默认间隔。
- diffMode 为 final、none 或 each，分别在序列前后比较、不额外比较、逐步观察。
- stopOnError 默认为 true。错误、取消、超时或断开会中止后续步骤，并返回已经执行的结果。
- 服务端序列预算为 20 秒；单个 wait 的 durationMs 范围为 0–15000。
- press_key 支持 enter，提交当前编辑器操作。

步骤类型及其参数以工具契约为准，包括点击、滑动、输入、按键、应用操作、等待、截图、提示和网格操作。

## 截图与坐标

截图响应包含原始及输出尺寸、缩放比例和后端信息。缩放截图和网格放大需要按响应元数据换算设备坐标。截图前移除序列完成提示，避免提示遮挡画面。

Android 优先使用无障碍截图；不可用时尝试已经获得授权的 Root 后端。Root 截图使用一次性进程、本地套接字及响应校验，实际可用性取决于设备系统和权限。

## 文档与测试

设备认证字段见 [Android 协议](android-protocol.md)。服务端测试位于 [server/tests](../server/tests/)，覆盖序列校验、输入确认、截图、坐标、授权和 MCP 契约，使用隔离设备与临时数据库。
