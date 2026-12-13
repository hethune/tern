# 验证记录

最近一次构建与模拟器验证日期为 2026-12-06。Android 工具链为 JDK 17、Gradle 8.9、SDK 35、Build Tools 35.0.0 和 NDK 28.0.13004108。构建内核使用 Go 1.27.4、sing-box 1.14.4 和 SagerNet gomobile 0.1.12。

## 构建与打包

交付文件为 `app/build/outputs/apk/debug/app-debug.apk`，SHA-256 为 `96de74d4ab4ba3d23cae20d2649e5963ddc5298d4a85d0dfd4619a1b41b80a17`。

- 通过固定版本 Gradle 运行 57 项核心 JVM 测试和 9 项 Android 模块单元测试，全部通过。Android 主 APK、仪器测试 APK 和两个不同应用 ID 的网络探针均已构建。
- Android Lint 完成，0 个错误。当前的 10 个提示为固定依赖有新版本可用。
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

## Pixel 9 Pro 真机验收（2026-12-06）

在 Android 16（API 36）上测试了手机已安装的 0.1.0 调试版。指定配置通过应用导入，解析出 16 个节点、6 个策略组和 4,642 条规则，激活检查无错误。按照原配置的路由和策略组选择，独立探针访问 `https://www.gstatic.com/generate_204` 得到 HTTP 204；原生连接记录同时匹配了该探针包名、目标域名和配置里的 Shadowsocks 出口。此项验证覆盖单次请求实际使用的节点。

另使用 USB 转发至回环 HTTP 源站及 Shadowsocks 服务端，验证域名允许与拒绝、在线切换策略组，以及两个不同 UID 的 App 覆盖域名规则。源站只收到预期的三个请求。临时探针和 USB 端口映射已移除，VPN 已断开。手机保留了加密存储的原配置。

在 Chrome 中复现了 Google 搜索返回 `ERR_CONNECTION_CLOSED`。旧版按原规则选中了预期的 Shadowsocks 出口，但四条发往 `www.google.com` 的 TCP 连接均未收到数据。在同一手机上临时让 Chrome 直接选用同一策略组，跳过前面的 IP 匹配后，搜索结果页成功加载。

修复覆盖 TCP 和 UDP 代理转发。模拟器回归用例在域名规则之前加入需要解析域名的 IP 规则，核验 Shadowsocks 服务端实际收到原始域名，并验证直连、App 分流与 VPN 断开后的行为。见[回归记录](../.build/device-smoke/dd2888b641184753/result.json)。

装回 Pixel 并使用原配置复测，Chrome 禁用缓存后取得了 Google 搜索结果，含 7 个指向 Android 开发者官网的链接。X 原生应用打开了公开账号页面，API 连接命中配置中的社交策略组，图片和视频域名命中主线路。YouTube 的 API 和视频 CDN 均通过主线路收到数据，但未观察到测试视频的播放进度持续增加。此项仅确认路由与回包。

## 策略与流量面板验收（2026-12-06）

在 API 35 模拟器上从文件选择器导入测试配置，连接真实的 Shadowsocks 与回环源站。代理卡片分别显示了可达及延迟、超时、认证失败，单节点重测收到独立的服务端回执。流量面板展示了允许与阻断记录，源文件行号与测试配置中的域名、规则集、CIDR 和 FINAL 一致。还验证了两个应用不同的分流结果。界面测试从底部导航进入，操作了主机筛选、连接详情与运行日志。

分别切换直连、全局代理与规则分流时，通过源站回执、实际出口与原生连接记录交叉核对。测试在切换时保持一个 TCP 和一个 UDP 流，确认两个旧流都关闭，恢复规则模式后原有 App 阻断再次生效。[设备断言](../.build/device-smoke/2abe50c512874287/result.json) · [策略面板](../.build/device-smoke/2abe50c512874287/policy.png) · [流量面板](../.build/device-smoke/2abe50c512874287/traffic.png)

同日将策略面板版本覆盖安装到 Pixel 9 Pro，手机上安装包的 SHA-256 与构建产物一致。在原配置的规则分流模式下，真机通过了三个应用的流量详情检查。Chrome 的新搜索返回 7 个指向 Android 开发者官网的链接。X 打开了公开账号页面，API 与媒体流量各走原配置指定的出口。YouTube API 与视频 CDN 收到数据，但独立打开较长的公开视频后仍出现加载等待，未确认播放。手机上 16 张节点卡片本轮显示 13 个可达、2 个超时、1 个失败。测试后恢复了原配置的 VPN 连接。

## 首页、通知与用量验收（2026-12-06）

API 35 模拟器通过直连与 Shadowsocks 分别传输已知大小的数据，核对双向用量、活跃与空闲速率及断开时移除通知。另建立 520 条短连接，确认最近记录淘汰后累计用量仍然正确。更换配置重新连接后，会话重新计数，开机用量连续。强制停止再打开应用保留累计值，实际重启模拟器后开机用量归零。[验收记录](../.build/device-smoke/bceee1ffbb8c4bb4/result.json) · [重启验证](../.build/device-smoke/bceee1ffbb8c4bb4/traffic-persistence-true.txt)

Pixel 9 Pro 安装包的 SHA-256 与当前构建一致。使用手机上已有的配置，验证了从首页进入配置管理、节点健康检查、通知栏速率与展开内容、点按通知回到首页，以及按主机筛选时仍能看到两组用量。Chrome 发起新请求时，通知显示了非零速率，引擎记录了 Chrome 的连接。测试结束后恢复了规则分流、VPN 连接及原先的充电亮屏设置。

## 搜索结果编辑分流规则（0.2.0）

在 API 35 模拟器上用独立 UID 的探针访问回环 HTTP 服务。从「流量」粘贴完整链接，打开记录，把域名改为 REJECT；从「App」按包名找到探针，改为 DIRECT。分别核对 HTTP 响应、阻断结果和新连接的命中记录，并确认旧记录仍显示原策略。移除 App 覆盖后域名阻断恢复，重存精确规则和后缀规则时最近保存的优先。另通过界面保存后缀规则、强制停止 Tern、冷启动，再次打开编辑器核对并移除规则。[设备测试](../app/src/androidTest/java/dev/surgebridge/app/SearchRuleEditTest.kt)

Pixel 9 Pro 已覆盖安装 0.2.0，在手机原配置的临时副本上通过同一套界面与真实请求测试。测试结束后移除了临时配置、探针和测试包，恢复原 VPN 连接与充电亮屏设置。

## 自适应 IPv6（0.3.0）

Pixel 9 Pro 在缺少可用 IPv6 地址的 Wi-Fi 上，以原配置和规则模式运行。系统 VPN 使用 IPv4；直接向隧道 DNS 查询时，A 返回地址，AAAA 返回 NOERROR 且记录数为零。独立 UID 的测试 App 通过原规则指定的代理收到 HTTPS 204。两轮分别冷启动抖音并在推荐流滑动三次，观察到 100 和 81 条新连接，全部走 DIRECT，分别接收 16,656,041 和 42,153,405 字节，均未出现目标为 IPv6 字面地址的连接。通过设置页从自动切为强制双栈后再恢复自动，保存的分流覆盖与测试前一致。[真机用例](../app/src/androidTest/java/dev/surgebridge/app/PixelFamilyTest.kt)

Android 15 模拟器连续两轮验证了隧道实际地址族、保存失败后的回滚、运行中保留分流模式，以及选择相同地址族时复用原隧道。自动模式的双栈探测成功、连续失败后降级、恢复、切网时忽略旧结果和 NAT64 由单元测试覆盖。现场上网链路没有可用的公网 IPv6，真机验证范围包括 IPv4 自动选择和手动双栈切换。[模拟器用例](../app/src/androidTest/java/dev/surgebridge/app/TunnelFamilyReloadTest.kt) · [策略测试](../app/src/test/java/dev/surgebridge/app/runtime/FamilyPolicyTest.kt)

## 0.4.0 性能验收

使用同一份本地配置对比 0.3.0 与 0.4.0。编译后的原生规则从 4,645 条减至 313 条，JSON 从 635,252 字节减至 166,456 字节。还原聚合后的域名条目并核对原始顺序及命中行，共通过 8,771 项归属检查。一次路由求值中，无条件解析成功后可以复用地址，编译产生的解析动作从 23 条减至 1 条。该指标统计配置里的动作数量，DNS 缓存也会影响实际网络查询次数。

Mac 单线程微基准使用内核的域名匹配器和 470 个主机样本，7 轮中位数为每个主机 178.40 → 10.33 微秒。范围仅含域名匹配。Android 端另测了首页、VPN 建立和端到端请求。

### Pixel 9 Pro 实测

同一部手机、同一份已保存的配置，使用外部界面计时工具，各强制结束进程并重新打开 10 次。起点是发起 Activity 启动，首页可用指「连接」按钮可点击，连接终点是首页显示「已连接」。0.3.0 使用原先安装的通用 Debug 版，0.4.0 使用经过 R8 优化的 ARM64 日用版，所以差值包括构建方式的影响。

| 指标 | 0.3.0 | 0.4.0 |
|---|---:|---:|
| APK 大小 | 192.15 MiB | 60.63 MiB |
| 首页可用中位数 | 1,811 ms | 380.5 ms |
| 点击到已连接中位数 | 1,868.5 ms | 518.5 ms |
| 启动到已连接中位数 | 3,668 ms | 884.5 ms |

0.4.0 调试版在手机上核对 Google、YouTube 的主线路和 X 的独立策略，均查到了原始规则行且收到数据。YouTube 两次媒体状态采样均在播放。抖音冷启动并滑动三次，86 条连接全部直连，收到 10,586,335 字节。强制双栈再恢复自动后，分流设置与切换前相同。覆盖安装 ARM64 日用版后，核对设备上的 APK 哈希与构建产物一致，独立测试应用通过隧道连续 3 次收到 HTTPS 204。

### 可复现的受控请求

使用空闲的 Android 模拟器。脚本会清空该模拟器中 Tern 的数据。先安装待测版本的 Debug APK，使用对应版本编译的测试包，并将 adb、OpenSSL 3 和 Python 3 加入 PATH。设置 `SING_BOX` 指向本机的 sing-box 1.14.4。测试程序只在回环地址启动 TLS 源站和 Shadowsocks 服务。运行命令如下。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb -s emulator-5580 install -r app/build/outputs/apk/debug/app-debug.apk
python3 scripts/benchmark.py emulator-5580 app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

每版默认运行 10 个独立进程。使用 4,600 条域名后缀规则、23 条 IP 规则和末尾的域名分流。每轮分别通过 DIRECT 和 Shadowsocks 建立 6 条新 TLS 连接，每条接收 1 MiB，并核对实际出口和命中规则。首条和后续 5 条分开统计。DNS 时间含 Android 本地解析和 Fake-IP，TCP 时间测到应用侧套接字连接完成。TLS 在该连接上握手，首字节耗时从域名解析前计起。测试记录每轮进程 PSS、Java 堆和累计 CPU 毫秒。结果受模拟器调度影响。

Android 15 模拟器上两版均使用 Debug 构建。每版完成 10 轮，每个出口各 60 条连接，其中 50 条为后续新连接。每轮先测直连再测代理，因此只有直连的首条请求紧跟 VPN 启动。P95 取升序第 ⌈0.95 × 样本数⌉ 项。

| 指标 | 0.3.0 | 0.4.0 |
|---|---:|---:|
| 直连后续 TCP 中位数 | 6.82 ms | 3.19 ms |
| Shadowsocks 后续 TCP 中位数 | 7.10 ms | 3.06 ms |
| 直连后续首字节 P50 / P95 | 522 / 554 ms | 512 / 524 ms |
| Shadowsocks 后续首字节 P50 / P95 | 522 / 623 ms | 511 / 528 ms |
| 直连全部成功请求首字节 P95 | 635 ms | 665 ms |
| Shadowsocks 全部成功请求首字节 P95 | 599 ms | 532 ms |
| 直连后续 1 MiB 传输速率中位数 | 9.15 MiB/s | 8.73 MiB/s |
| Shadowsocks 后续 1 MiB 传输速率中位数 | 9.10 MiB/s | 8.92 MiB/s |
| 每轮进程 CPU 时间中位数 | 16.43 s | 11.77 s |
| 每轮进程 PSS 中位数 | 213.9 MiB | 150.0 MiB |

后续连接的首字节 P95 分别降低 5.5% 和 15.3%。计入首条请求后，直连 P95 上升 4.7%，代理 P95 降低 11.1%。未达到全面降低 15% 的目标，下载速度也未观察到提升。模拟器本地回环的 TLS 握手两版均约 0.5 秒，不能据此推算公网网页或视频的加载速度。

主对照中，旧版 10 轮完成，优化版共尝试 13 轮，其中 3 轮首次直连发生连接重置。表格只统计完整轮次。旧版和优化版分别有 1 轮和 3 轮首次 DNS 耗时约 5 秒。追加 `--wait-for-network --first-only --iterations 5`，等待系统默认网络为 VPN 且具备 DNS 和默认路由，等待中位数为 15 ms。5 轮均成功，仍有 1 轮首次 DNS 约 5 秒。样本不足以判定重置原因，未在客户端加入固定等待或重试。

另用 `scripts/device-smoke.sh` 验证了文件导入、GeoIP 文件复用和损坏修复、域名与不同 UID 分流、App 规则优先级、Shadowsocks 和断开恢复。核心及应用单元测试共 85 项通过。日用版保留 238 个国家的 GeoIP 规则，使用本地开发签名。压缩原生库的实验包为 22.18 MiB，安装时需要额外解压约 56.64 MiB 的库。默认日用版直接从 APK 加载原生库。

## 覆盖范围

Android 10 真机、移动网络与 Wi-Fi 切换、长时间后台运行，以及其余 Shadowsocks 加密和混淆组合尚需单独测试。导入语义、平台适配和明确支持的配置项见[兼容清单](COMPATIBILITY.md)。
