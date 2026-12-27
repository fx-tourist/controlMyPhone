# Android 客户端

使用 Kotlin、Jetpack Compose 和 Android 无障碍服务实现手机控制。通过 WebSocket 连接 [Python 服务端](../server/README.md)。

当前客户端源码版本为 2.1.44，新增设备端操作序列、enter 编辑器提交、截图后端和连接期间勿扰管理。

## 构建要求

以下版本按当前项目配置列出，整理发布目录时未升级依赖：

| 配置 | 当前值 |
| --- | --- |
| 最低 Android | 7.0 / API 24 |
| compileSdk / targetSdk | 37 |
| Android Gradle Plugin | 9.4.1 |
| Kotlin | 2.4.20 |
| 本机 Gradle | 9.6.0 |
| Gradle Daemon JDK | 25 |
| Java / Kotlin 字节码目标 | 17 |

1. 安装 Gradle 9.6.0 并将其 `bin` 目录加入 PATH；执行 `gradle --version` 确认版本。使用支持上述工具链的 Android Studio 打开本目录，在 IDE 中选择本机安装的 Gradle。
2. 安装 Android SDK Platform 37，让 Android Studio 配置 SDK 路径；也可在本目录创建未提交的 `local.properties`，例如 `sdk.dir=D:/android-SDK`。
3. 执行：

```powershell
gradle testDebugUnitTest assembleDebug
```

上述 `gradle` 命令同样适用于已配置 PATH 的 macOS / Linux。

本仓库仅发布源码，不附带 APK 或 Gradle Wrapper。自行构建的调试 APK 输出到 `app/build/outputs/apk/debug/`。发布版签名需要自行配置。当前脚本会在 assemble / build / bundle 时递增 `app/version.properties` 中的版本号。

## 权限和连接

- 在系统设置中启用 ControlMyPhone 无障碍服务。
- 根据需要允许悬浮窗、通知和忽略电池优化。
- 手机和服务端需能互相访问；局域网测试时使用服务器的局域网 IP，而非手机上的 `127.0.0.1`。
- 设置服务端 WebSocket 地址，连接后等待 Agent 发起首次授权请求。
- 核对手机与 Agent 展示的校验码，再在手机上批准连接。
- Root 命令需要手机已具备 Root 环境且允许执行 `su`。

默认连接和更新地址使用不可解析的示例域名 `control.example.invalid`。使用前必须设置自己的连接地址；如需更新功能，还需修改源码中的更新地址及下载域名校验，见 [部署说明](../docs/deployment.md)。

## 截图后端

优先使用无障碍截图；不可用时尝试已获授权的 Root 后端。Root 截图使用一次性进程及本地套接字传输，不会将截图或凭据写入共享存储。系统和硬件限制仍可能导致截图失败。

Root 截图相关源码包含 scrcpy 的适配片段，随附的 Apache-2.0 许可和署名保留在 app/src/main/assets/licenses/，详见 [第三方说明](../THIRD_PARTY_NOTICES.md)。

## 测试和协议

- JVM 单元测试：`app/src/test/`，执行 `testDebugUnitTest`。
- 设备测试：`app/src/androidTest/`，连接设备或模拟器后执行 `connectedDebugAndroidTest`。
- [Android 端通信协议](../docs/android-protocol.md)。

本目录不需要 Firebase 配置；原项目中未使用的 `google-services.json` 和示例图片已从发布目录排除。
