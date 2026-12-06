# 验证记录

验证日期为 2026-11-23。Android 工具链为 JDK 17、Gradle 8.9、SDK 35、Build Tools 35.0.0 和 NDK 28.0.13004108。构建内核使用 Go 1.27.4、sing-box 1.14.4 和 SagerNet gomobile 0.1.12。

## 构建与打包

交付文件为 `app/build/outputs/apk/debug/app-debug.apk`，SHA-256 为 `788c5d99bad973274d7f708eafb136d551226fa9f63c2bc1bb371f36a570551d`。

- 通过固定版本 Gradle 运行 53 项核心 JVM 测试。Android 主 APK、仪器测试 APK 和两个不同应用 ID 的网络探针均已构建。
- Android Lint 完成，0 个错误。当前的 6 个提示为固定依赖有新版本可用。
- 调试 APK 通过 apksigner v2 签名及 16 KB ZIP 对齐检查。核验了 arm64-v8a 与 x86_64 的 libbox ELF 架构、16 KB 段对齐和 Java 桥接签名。
- 从 APK 内逐个读取 238 份 GeoIP 规则集，SHA-256 均与锁文件相符。APK 未包含用户的示例配置。

## Surge 配置与本机协议测试

- 脱敏示例在离线检查器中展开出 16 个节点、6 个策略组和 4,637 条路由规则。原文件因缺少认证值无法激活。在内存中用测试凭据补全后，全量配置通过 sing-box 1.14.4 原生配置检查。整个检查未连接示例节点。
- 本机回环测试使用同一配置解析器和编译器。客户端使用 SOCKS 测试入口，服务端运行固定版本的 sing-box，分别回传随机 HTTP 路径和 UDP 载荷。网络目标与认证信息全部为测试创建。
- Shadowsocks 的 chacha20-ietf-poly1305、aes-256-gcm 和 2022-blake3-aes-128-gcm 均通过 TCP 和 UDP 数据往返。SOCKS5 用户名/密码认证也通过 TCP 和 UDP 数据往返。
- VMess AEAD、VMess legacy、Trojan TLS、HTTP 和 HTTPS 代理均通过 TCP/HTTP 数据往返。TLS 测试使用本地自签证书并在测试配置中允许该证书，证书链验证不在此用例内。

## Android 设备验收

Android 15（API 35）arm64-v8a 模拟器上的仪器测试通过。客户端从系统文件选择器读取虚构的 Surge 配置，经过 Android VPN 授权，建立了真实 TUN 接口。测试选择的 Shadowsocks 加密方式为 chacha20-ietf-poly1305。

| 场景 | 实测结果 |
|---|---|
| 两个域名映射到同一台 HTTP 服务器 | 两个应用都能访问允许的域名。被拒绝的域名成功解析，但 HTTP 请求未到达服务器。 |
| 已连接时将策略组从 DIRECT 切到 Shadowsocks | 下一次请求返回正确响应，Shadowsocks 服务端收到该域名的连接，Android 侧记录了发起请求的包名。 |
| 同一目标、两个不同 UID | 第一个 App 使用 Shadowsocks 成功，第二个 App 的请求被拒绝。 |
| 第一个 App 访问配置中封锁的域名 | 其显式 App 出口优先，通过 Shadowsocks 取得 HTTP 响应。 |
| 断开 VPN | 先前被封锁的第二个 App 重新直接连通测试服务器。 |

首次通过的测试（`47e8ece2be1f44b7`）使用 UID 10150 和 10151。源站收到了预期的 6 个独立请求，2 个受阻请求均未出现。服务端记录了 3 次真实 Shadowsocks 转发。详情见[设备断言与归属记录](../.build/device-smoke/47e8ece2be1f44b7/result.json)与[源站回执](../.build/device-smoke/47e8ece2be1f44b7/origin-receipts.jsonl)。


重置测试客户端 VPN 授权后，第二次完整运行也通过，见[重复验收记录](../.build/device-smoke/7a292dff6b524d05/result.json)。

设备测试入口为 `scripts/device-smoke.sh emulator-<端口>`。测试需要已启动的专用模拟器、ADB、Python 3 和通过 `SING_BOX` 指定的本机 sing-box 1.14.4。脚本会在指定模拟器上重置客户端数据，安装两个独立 UID 的探针，并启动仅监听回环地址的 Shadowsocks 与 HTTP 服务。

## 覆盖范围

Android 实体设备（含 Android 10）、移动网络与 Wi-Fi 切换、长时间后台运行，以及其余 Shadowsocks 加密和混淆组合尚需单独测试。导入语义、平台适配和明确支持的配置项见[兼容清单](COMPATIBILITY.md)。
