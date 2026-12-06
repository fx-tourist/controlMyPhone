# 部署与 APK 更新

## 两端的运行边界

- `server/` 只运行 Python 服务，发布网页和 APK 更新元数据。
- `android/` 只负责编译 Android 客户端。
- 两端没有源码目录或构建缓存依赖，通过 WebSocket 协议交互。
- 本仓库的整理不会修改原目录中的运行配置，也不会部署到现有服务器。

## 服务端部署

从 `server/` 安装依赖，为服务进程设置独立的 `MCP_TOKEN`，运行 `python server.py`。长期运行建议使用进程管理器，并将设备数据库置于私有、可持久化的目录。

公网部署建议通过 HTTPS 反向代理提供访问，代理需支持 WebSocket 升级，并将请求转发到 Python 服务的 `8092` 端口。设置正确的 `PUBLIC_BASE_URL`，它应与外部访问的域名一致。

| 配置位置 | 需要设置的值 |
| --- | --- |
| 服务进程 `MCP_TOKEN` | 私有随机访问令牌 |
| 服务进程 `PUBLIC_BASE_URL` | `https://你的域名` |
| Android 应用内连接设置 | `wss://你的域名/ws/device` |
| MCP 客户端 URL | `https://你的域名/mcp` |
| MCP 客户端 Authorization | `Bearer <与服务端一致的令牌>` |

## 自行构建客户端时的域名

发布源码中的默认连接地址和更新域名统一使用不可解析的示例域名 `control.example.invalid`，没有指向作者的个人服务。使用者需要为自己的部署配置：

- `android/app/src/main/java/com/controlMyPhone/data/AppPreferences.kt`：默认 WebSocket 地址。已安装客户端也可以直接在应用中修改连接地址。
- `android/app/src/main/java/com/controlMyPhone/network/AppUpdateChecker.kt`：`AppUpdateManifest.WEBSITE_URL`、元数据 URL，以及下载 URL 的严格域名校验，需要一起调整。
- `server/server.py`：旧客户端升级提示使用的 `UPDATE_URL`。
- `server/public_site.py`：`PUBLIC_BASE_URL` 可由环境变量覆盖。
- `server/publish_release.py`：发布时用 `--base-url` 传入自己的域名。

## APK 发布

编译并签名 APK 后，在 `server/` 中调用 `publish_release.py`。需要提供 APK 路径、版本号、版本名、发布说明和 APK 的 SHA-256：

```bash
python publish_release.py \
  --apk /path/to/app-release.apk \
  --version-code 100 \
  --version-name 2.1.100 \
  --release-notes "本次更新说明" \
  --expected-sha256 YOUR_APK_SHA256 \
  --base-url https://YOUR_SERVER_HOST
```

版本号与版本名应使用 APK 实际构建值，示例中的 100 不能直接用于已有发布序列。发布目录默认为 `server/releases/`；若服务端设置了 `APP_RELEASE_DIR`，发布命令还需用 `--release-dir` 指向同一个目录。

APK 和 `latest.json` 属于运行发布产物，已被 Git 忽略。仓库中不包含现有站点的安装包或设备数据库。
