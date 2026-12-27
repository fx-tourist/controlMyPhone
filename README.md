# ControlMyPhone

让 MCP / AI Agent 通过 Android 无障碍服务操作你的手机。

ControlMyPhone 包含 Python 服务端和 Android 客户端。服务端负责 MCP 工具、设备连接和授权；Android 端负责读取界面、执行操作并返回结果。两端独立运行，通过 WebSocket 通信。

## 可以做什么

- 读取多窗口界面节点，按界面变化返回差异，辅助 Agent 定位控件。
- 通过 run_sequence 统一执行点击、长按、滑动、文字输入、回车提交和应用切换。
- 获取截图和应用列表，支持无障碍截图及已获授权的 Root 截图，返回缩放和后端信息。
- 执行 Shell 指令、管理后台任务、传输文件；Root 操作需要设备自身授权。
- 在手机端确认首次连接授权，使用设备身份凭据维持后续连接；支持连接保活与连接期间勿扰设置。
- 提供网页入口、APK 下载及更新元数据接口。

当前客户端源码版本为 **2.1.44**，服务端最低兼容构建版本为 **42**。旧 Agent 需要刷新 MCP 工具清单，界面操作统一使用 run_sequence。

## 项目结构

| 目录 | 内容 |
| --- | --- |
| `android/app/` | Kotlin、Compose、无障碍服务及客户端测试 |
| `android/gradle/` | 依赖版本目录与 Gradle JVM 配置 |
| `server/server.py`、`sequence_runner.py` | MCP、WebSocket、序列校验与指令桥接 |
| `server/device_auth.py`、`device_authorization.py` | 设备身份与首次授权 |
| `server/public_site.py`、`publish_release.py` | 网页、APK 下载及更新元数据 |
| `server/site/` | 静态网页资源 |
| `server/tests/` | 单元测试、模拟设备与集成测试 |
| `server/scripts/` | 可选的真实设备检查脚本 |
| `docs/` | 两端通信协议及部署说明 |
| `examples/` | 不含真实凭据的 MCP 配置模板 |

两端分别包含自己的 README、构建或依赖声明；服务端还提供 `.env.example` 作为环境变量参考。

## 工作方式

Agent 连接服务端的 `/mcp` 接口；手机连接同一服务端的 `/ws/device`。Agent 请求授权后，用户在手机上核对校验码并确认，随后由手机执行指令。设备操作密码由 Android 端校验，服务端不保存该密码。

## 快速开始

### 1. 启动服务端

需要 Python 3.10 或更新版本，以及能够安装 `server/requirements.txt` 所列依赖的环境。

```bash
cd server
python -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
export MCP_TOKEN="$(python -c 'import secrets; print(secrets.token_hex(32))')"
python server.py
```

Windows PowerShell、HTTPS 反向代理和其他配置见 [服务端说明](server/README.md) 与 [部署说明](docs/deployment.md)。

服务端默认监听 `0.0.0.0:8092`，MCP 路径为 `/mcp`，手机连接路径为 `/ws/device`。自行部署时请设置自己的访问令牌，不要直接使用文档里的占位符。

### 2. 编译并连接 Android 客户端

本仓库只发布源码，不附带 APK 或 Gradle Wrapper。在 Android Studio 中打开 **`android/`**，自行安装 Gradle 9.6.0、Android SDK 和 JDK，并让 IDE 使用本机 Gradle。需要自行构建时执行：

```powershell
cd android
gradle testDebugUnitTest assembleDebug
```

安装生成的 APK，启用无障碍服务并按需授予悬浮窗、通知等权限。在应用中将服务器地址改为自己的 `wss://域名/ws/device`，或局域网测试地址 `ws://电脑局域网IP:8092/ws/device`。

完整步骤见 [Android 说明](android/README.md)。

### 3. 连接 MCP 客户端

将 [MCP 配置模板](examples/mcp-install.example.json) 中的地址替换为自己的服务地址，将 `YOUR_ACCESS_TOKEN` 替换为服务端设置的 `MCP_TOKEN`。

首次使用时，通过 MCP 请求设备授权，在手机上核对校验码并确认。随后使用已授权的客户端名称选择设备。

## 文档

- [服务端安装、启动与测试](server/README.md)
- [Android 编译、权限与连接](android/README.md)
- [部署与 APK 更新](docs/deployment.md)
- [Android 端通信协议](docs/android-protocol.md)
- [服务端协议说明](docs/server-protocol.md)
- [MCP 工具契约](server/tool_contract.json)
- [更新记录](docs/CHANGELOG.md)

## 部署说明

源码中的连接和更新地址使用不可解析的示例域名 `control.example.invalid`，不会连接到作者的个人服务。自行部署时，必须设置自己的 WebSocket 地址、更新域名和服务端公开地址，见 [部署说明](docs/deployment.md)。

运行中的设备数据库、身份凭据、日志、APK 和本机配置不包含在本仓库中。请仅连接自己信任的服务端，并只操作已获授权的设备。

## 许可

本项目自身代码采用 [MIT License](LICENSE)。第三方依赖仍遵循各自许可证，见 [第三方说明](THIRD_PARTY_NOTICES.md)。
