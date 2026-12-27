# Python 服务端

连接 MCP Agent 与 Android 客户端，一个进程同时提供 MCP HTTP 接口、设备 WebSocket 和公开网页。

## 安装与启动

需要 Python 3.10+，依赖版本见 `requirements.txt`。

Linux / macOS：

```bash
python -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
export MCP_TOKEN="$(python -c 'import secrets; print(secrets.token_hex(32))')"
python server.py
```

Windows PowerShell：

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
$env:MCP_TOKEN = & .\.venv\Scripts\python.exe -c "import secrets; print(secrets.token_hex(32))"
.\.venv\Scripts\python.exe server.py
```

`MCP_TOKEN` 必须设置为自己的非空访问令牌。服务端不再提供固定默认令牌。上面的随机令牌保存在当前 shell 环境中；MCP 客户端需要使用同一个值，持续部署时请通过私有的环境配置保存。

`.env.example` 只作为配置参考，服务端**不会自动读取 .env 文件**。请通过 shell、systemd 或容器配置注入环境变量。

当前公开 15 个 MCP 工具，界面操作统一使用 run_sequence；单步操作也放入序列。参数和升级说明见 [服务端协议](../docs/server-protocol.md)。

## 接口

| 用途 | 默认路径 | 认证 |
| --- | --- | --- |
| MCP Agent | `/mcp` | `Authorization: Bearer <MCP_TOKEN>` |
| 手机 WebSocket | `/ws/device` | 设备身份及首次授权流程 |
| 健康状态 | `/health` | 同一个 MCP Bearer 令牌 |
| 网页 | `/` | 公开 |
| 更新元数据 | `/api/app/latest` | 公开 |
| APK 下载 | `/downloads/<文件名>` | 公开，只开放已发布 APK |

## 主要环境变量

| 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `MCP_TOKEN` | 无，必须设置 | MCP 访问令牌 |
| `HOST` / `PORT` | `0.0.0.0` / `8092` | 监听地址 |
| `MCP_PATH` / `WS_PATH` | `/mcp` / `/ws/device` | 接口路径 |
| `DEVICE_AUTH_DB` | `server/state/device-auth.sqlite3` | 设备身份数据库 |
| `PUBLIC_BASE_URL` | `https://control.example.invalid` | APK 元数据中的公开域名 |
| `APP_RELEASE_DIR` | `server/releases/` | APK 和更新元数据目录 |
| `CMD_TIMEOUT` / `SEND_TIMEOUT` | `30` / `10` | 指令和发送超时（秒） |
| `MIN_APP_VERSION_CODE` | `42`，不得低于 42 | 最低客户端构建版本 |

相对路径按进程工作目录解析；上表的数据库和发布目录默认路径按脚本位置确定。建议从本目录启动。

## 测试

`tests/` 包含单元测试、ASGI 集成测试、模拟手机和本地 HTTP / WebSocket 契约测试。以下命令在本地启动隔离测试实例，不连接真实手机：

```bash
# 测试也需要显式设置 MCP_TOKEN；可使用独立的测试值。
MCP_TOKEN=local-test-token python -m unittest discover -s tests -v
```

PowerShell：

```powershell
$env:MCP_TOKEN = "local-test-token"
.\.venv\Scripts\python.exe -m unittest discover -s tests -p test_device_auth.py -v
```

`scripts/live_device_smoke.py` 是可选的真实部署检查，需要显式设置 `MCP_URL`、`MCP_TOKEN` 和设备操作密码 `DEVICE_KEY`。默认不连接任何线上服务，常规测试不会运行该脚本。

完整 MCP 工具名称及参数见 [tool_contract.json](tool_contract.json)。协议和部署说明见 [docs/](../docs/)。

完整网络契约测试中的模拟 Shell 使用 `/bin/sh`，请在 Linux、macOS 或 WSL 中运行整套测试。上面的 PowerShell 命令仅运行设备身份单元测试。
