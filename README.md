# Tern

Android 10+ 原生代理客户端：导入 Surge 配置，按域名、IP 和 Android App 分流。
配置内容驱动界面与路由；没有预置用户节点、域名或策略名称。

## 当前状态

Pixel 等 64 位 ARM 手机使用 [ARM64 日用版](app/build/outputs/apk/daily/app-daily.apk)。[Android 调试 APK](app/build/outputs/apk/debug/app-debug.apk)，支持 arm64-v8a 和 x86_64。Android 15 arm64 模拟器已实测从系统文件选择器导入配置、授权 VPN、按域名和 App 分流、运行中切换到 Shadowsocks，以及断开后恢复联网。
Android 16 的 Pixel 9 Pro 已验证真实配置的 Shadowsocks HTTPS 出口、域名规则和按 App 分流。本机回环服务验证了 Shadowsocks、VMess、Trojan、HTTP(S) 和 SOCKS5 数据传输。
可在[验证记录](docs/VALIDATION.md)查看各层的实测结果、设备环境和未覆盖项，在[兼容清单](docs/COMPATIBILITY.md)查看导入限制。

## 工程

- `core/`：纯 Kotlin/JVM。解析、能力校验、依赖展开、路由编译、策略组选择。
- `app/`：Kotlin/Compose。配置与 App 管理、Android VPN、内核控制和日志。
- `scripts/`：工具链检查、内核构建、GeoIP 数据打包和离线 JVM 验证。
- `fixtures/`：只含虚构节点的独立配置样本。

依赖：sing-box/libbox **1.14.4**、SagerNet gomobile **0.1.12**、Kotlin **2.0.21**、
AGP **8.7.3**、Gradle **8.9**、Compose BOM **2024.12.01**、Gson **2.11.0**。
配置模型使用普通 Kotlin 类型，JSON 编译使用 Gson，不依赖生成的序列化代码。

## 构建

需要 JDK 17、Go 1.25.5+、Android SDK 35、Build Tools 35.0.0、NDK 28.0.13004108，
并能访问 Maven、Google Maven、GitHub 和 Go 模块仓库。
`ANDROID_HOME` 和 `ANDROID_NDK_HOME` 指向各自安装路径。

手机日用版运行 `./scripts/build-apk.sh daily`，通用调试版运行 `./scripts/build-apk.sh`。脚本识别 Homebrew 安装的工具链，
完成下列步骤后检查 APK 签名、所选架构、16 KiB 对齐和 GeoIP 清单，并输出 SHA-256。

```sh
./scripts/doctor.sh
./gradlew -PcoreOnly :core:test
./scripts/build-libbox.sh
python3 scripts/prepare-geoip.py
./gradlew :app:assembleDebug :app:lintDebug
```

`gradlew` 是本项目的轻量启动脚本：首次下载固定 Gradle 分发包并验证官方 SHA-256，
保存在项目 `.tools/` 中。也可自行安装 Gradle 8.9 后直接执行对应任务。

内核脚本下载固定版本的源码归档、校验 SHA-256，添加按指定出口测速的桥接方法，让直连域名使用配置中的 DNS 规则，并关闭上游明文配置快照。
生成 `app/libs/libbox.aar` 和构建信息；Android 构建会检查 AAR 是否存在，缺少时失败。
运行时再次检查内核版本及桥接接口，不使用空实现冒充 VPN。

GeoIP 数据固定在 `geoip.lock.json` 中，包含上游提交和 238 个国家规则集的 SHA-256。构建脚本按锁文件校验本地资源。
未打包 GeoIP 的构建不能启用包含 GEOIP 规则的配置，其他配置不依赖该数据。

已有内核与资源时，运行 `./gradlew :app:assembleDaily` 生成 `app/build/outputs/apk/daily/app-daily.apk`。日用版只打包 arm64-v8a，启用 R8 和资源压缩，直接从 APK 加载原生库。调试版 `app/build/outputs/apk/debug/app-debug.apk` 同时包含 arm64-v8a 和 x86_64。两者使用本机相同的开发签名，便于覆盖升级。对外发布使用独立的 Release 签名。

## 使用流程

1. 在首页点“导入配置”，从 Android 文件选择器导入 `.conf`。以后点首页的配置名称进入配置管理，选择配置或查看兼容报告。
2. 配置引用本地规则/节点文件时，使用“绑定本地资源”选择文件；HTTPS 引用会下载并缓存。
3. 在首页点开节点卡片可编辑凭据。连接后打开首页会自动检测节点，点“测试全部”或在卡片里点“重新测试”可立即复测。延迟来自经过该节点访问测试地址的实际请求。
4. 在“App”页设置单独出口，或将 Mac 进程规则手动绑定到 Android 应用。
5. 点击连接并完成 Android VPN 授权。在“流量”页查看最近或活跃连接，按应用或主机筛选。点开一行可查看命中规则、配置行号、策略和实际出口。“运行日志”位于同一页。

首页显示「已连接」时，Android 已将默认路由交给 VPN，隧道内的 UDP 和 TCP DNS 检查均已通过。这项本地检查不访问公网，各节点的可用性另由测速显示。自动策略组先检测，首页自动批量测速延后 1.5 秒，手动复测无需等待。若启动失败，可在「流量 → 运行日志」查看是路由还是 DNS 检查超时。

配置管理中的「IPv6 模式」默认跟随配置。配置没有指定 `ipv6-vif` 时，Tern 根据手机正在使用的 Wi-Fi、以太网或移动网络自动选择隧道地址族。首页显示实际使用的地址族和原因。在具备 IPv4 的双栈网络上，Tern 会通过两个独立的 IPv6 地址检测连通性；IPv6 恢复时自动启用双栈。在 IPv6-only 或 NAT64 网络上保留 IPv6。需要通过代理访问仅支持 IPv6 的目标时，可为这份配置选择「强制双栈」。地址族变化可能短暂中断现有连接。

首页默认使用规则分流，顺序为 **App 显式设置 → 自定义域名规则 → 导入配置中的规则（按原顺序）**。共享 UID 的应用一起设置。

在「流量」中搜索主机、链接或应用，打开连接详情即可改域名或 App 的出口。「App」页也可以搜索包名修改。域名默认精确匹配，可选父域及其子域；同一主机匹配多条自定义域名规则时，最近保存的排在前面。移除覆盖后恢复下一条匹配规则。运行中保存会重载 VPN，现有连接可能短暂中断，新的连接记录会显示实际命中的规则。

切换“直连”或“全局代理”会覆盖 App 规则及 REJECT。首次使用全局代理需要选择节点或只含代理的策略组。切换模式后，客户端关闭现有连接，应用重新建立的连接采用新出口。模式与全局出口按配置保存。

VPN 运行时，下拉系统通知可查看实时下载和上传速度，展开可查看配置、路由模式和本次用量。点通知可返回首页。

“流量”页按方向列出本次 VPN 连接和本次开机以来经过 Tern 的用量。断开后保留上次连接用量。首次启用统计时显示“自启用统计以来”，手机重启后开始统计新的开机周期。筛选连接不会影响用量。

流量记录保留在内存里，包括全部活跃连接和最近 500 条结束记录。断开后仍可查看，开始下一次 VPN 会话或应用进程退出后清空。HTTPS 连接显示域名或实际可见的目的地址。

重新导入保留运行时覆盖；引用失效会要求修复。重新导入配置前需要断开 VPN，
手动策略组可在运行时切换，新连接采用新选择；可主动断开旧连接。
远程资源后台按系统允许的周期检查，成功更新的快照在下次连接时加载，运行中的 VPN
保持当前快照。更新失败保留旧缓存。

## 配置检查 CLI

```sh
./gradlew -PcoreOnly :core:run --args='fixtures/basic.conf'
```

CLI 仅打印统计和诊断代码，不输出节点凭据或配置正文。
用户名、服务器和规则名称不决定代码路径；用户的原始 `surge.conf` 已被 `.gitignore` 排除。

## 安全存储与限制

- 导入配置及缓存使用 Android Keystore AES-GCM 加密，原子写入私有且不备份的目录。
- 导入时移除不需要的 MITM CA 私钥材料，保留行号占位；不安装证书、不解密 HTTPS。
- 配置只在进程内交给服务，不放入 Intent 或明文配置文件；日志有限长并对常见凭据字段脱敏。
- 内核缓存包含域名/Fake-IP 运行数据，位于应用不备份目录。
- 当前不支持常驻 VPN 自动启动。进程被终止后不会自行以空配置重启；需要重新连接。
- 普通 VPN 停止后由 Android 恢复系统网络，不宣称系统级断网保护。

上游项目及许可证见 [THIRD_PARTY.md](THIRD_PARTY.md)。
