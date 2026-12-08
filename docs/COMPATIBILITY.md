# Surge 配置兼容说明

本项目将 Surge 配置转换成 sing-box 配置，并通过 Android VPN 接管流量。配置解析成功、内核配置生成成功、内核校验通过和设备流量实测通过是不同状态。本表描述已实现的转换能力。Android 模拟器及本机回环测试的协议、设备环境与覆盖范围详见[验证记录](VALIDATION.md)。

配置中的节点、策略组和规则都动态处理，不依赖示例文件的名称、数量或内容。`core` 模块不执行网络请求，也不读取隐式文件；引用资源由调用方显式提供。

## 协议

| 类型 | 参数转换 | 限制 |
|---|---|---|
| `ss` | 服务器、端口、`encrypt-method`、`password`、`udp-relay`、simple-obfs `obfs/obfs-host/obfs-uri` | 支持的 cipher 以 `ProfileCompiler.SS_METHODS` 为准；SS2022 校验 Base64 密钥长度；其他插件不隐式替代 |
| `vmess` | `username` UUID、加密、`vmess-aead`、TLS、SNI、证书校验、WebSocket 路径及头部 | 保留 Surge 默认 legacy 握手和 `aes-128-gcm`；非 AEAD 服务器仍需真实连通测试 |
| `trojan` | 密码、SNI、TLS 证书校验 | TLS 开启；不支持额外传输扩展 |
| `http` / `https` | 用户名和密码；HTTPS 的 SNI、证书校验 | HTTPS 指代理连接自身的 TLS，不是 MITM；HTTP 无 UDP 中继 |
| `socks5` | 用户名、密码、`udp-relay` | 127.0.0.1 指 Android 本机，不是导入文件所在电脑 |

公共代理参数包括 `tfo`、`test-url`、`test-timeout`。测速 URL 必须为 HTTP(S)；全局及节点级 `test-timeout` 支持小数秒，范围为大于 0 且不超过 60 秒。未实现的协议和参数会阻止激活，不删除节点后继续运行。认证信息可以由运行时覆盖补全；诊断不打印密码或原始配置行。

## 策略组与资源

- `select`：有序成员、默认第一个、保存用户选择。
- `url-test` 和 `fallback` 都编译为 selector，由 Android 探测控制器通过 libbox 的 `BridgeURLTest` 扩展检测真实出口，分别报告 `URLTEST_CONTROLLER_REQUIRED` 或 `FALLBACK_CONTROLLER_REQUIRED`。单独运行生成的 JSON 不会自动切换，必须搭配本应用控制器及构建脚本生成的 libbox。
- `url-test`：在可用成员中选最低延迟，并使用 `tolerance` 限制切换；默认容差 100 毫秒，显式 0 生效。当前成员失效时切换，不受容差保留。
- `fallback`：按声明顺序选第一个可用成员，不按速度排序。两种自动组全部检测失败时都选第一个成员，不插入额外 DIRECT。
- 自动组支持正数 `interval`（默认 600 秒）和组级 `timeout`；组级超时用于筛除测速值不小于阈值的成员，与请求本身的 `test-timeout` 不同。
- 直接成员节点的 `test-url` / `test-timeout` 优先于全局设置。DIRECT 使用 `internet-test-url`，其他成员使用 `proxy-test-url`；默认测速请求超时 5 秒。嵌套组本身作为出口检测，使用组外的全局测速设置。
- 控制器启动后周期性检测，网络变化后重新安排检测；使用内核全握手测速，**不是 Surge 的两轮 HEAD 与按需过期重测**。初次检测完成前仍使用第一个成员。`evaluate-before-use=true` 明确阻止激活；自动组持久化手动选项不支持。
- 旧的组级 `url` 参数报告提示并忽略，应使用节点或全局测速 URL。`no-alert` 校验布尔格式；当前没有 Surge 式自动组切换系统通知，切换事件只写入运行日志。
- 支持嵌套组，检查循环和不存在的引用。`include-all-proxies`、`include-other-group`、`policy-path` 和 `policy-regex-filter` 在依赖展开阶段处理。正则仅过滤动态成员，不过滤显式成员。
- `policy-path` 可为代理列表或完整配置；完整配置只读取 `[Proxy]`。重复外部名称警告并跳过。同一资源可被多个组使用。
- `policy-path` 与规则集的远程依赖只允许 HTTPS。配置编译器本身不下载；缓存/更新及文件授权属于 Android 层。没有可用资源时报告错误，不能将规则集当成空集忽略。
- `smart`、`load-balance`、`subnet`、代理链和未实现的成员修改参数会阻止激活。

## 规则

| 支持项 | 行为 |
|---|---|
| `DOMAIN`、`DOMAIN-SUFFIX`、`DOMAIN-KEYWORD` | 保留顺序，首次命中；域名大小写、尾点和 IDN 由编译器规范化 |
| `IP-CIDR`、`IP-CIDR6` | 规范化主机位并报告；拒绝非字面 IP 或无效前缀 |
| `GEOIP` | 两位国家代码，映射为对应本地 `.srs` 数据；必须提供数据库，不能静默省略 |
| `DEST-PORT` | 单个 1–65535 端口；端口范围语法暂不支持 |
| `PROTOCOL` | TCP、UDP；HTTP/HTTPS 内容识别不支持 |
| `AND`、`OR`、`NOT` | 对已支持条件的组合；保留条件顺序及 DNS 求值需要 |
| `RULE-SET`、`DOMAIN-SET` | 内联、本地绑定资源或 HTTPS 资源；嵌套引用有循环和容量限制 |
| `no-resolve` | 支持规则尾参数和规则集内单项参数；不主动为该条件触发 DNS |
| `FINAL` | 必须且只能出现一次，并位于末尾；不添加隐式直连 |

`DOMAIN-SET` 条目使用裸域名表示精确匹配，前导 `.` 表示域名后缀。`RULE-SET,LAN` 使用固定的特殊用途/私有 IPv4、IPv6 范围及 `.local`；`SYSTEM` 是 Apple 平台规则集，明确不支持。

`PROCESS-NAME` 保留为待 Android App 绑定记录，未绑定不会参与路由。`USER-AGENT`、`URL-REGEX` 以及包含这些条件的整条组合规则会被标记不生效，不保留组合中的剩余部分继续匹配。规则集内的 HTTP/进程规则目前报告错误，需先移出该资源或修改配置。

未知规则、未知参数和无效目标会阻止激活。重复域名规则不去重、不重排。

## DNS 与平台差异

IP-CIDR 和 GEOIP 可在匹配期间解析目的域名。若最终策略组选中的出口是远端代理，客户端将原始目的域名交给代理解析。直连出口继续使用本地匹配所得的地址。

- 支持普通 DNS IP、`system` / `syslib`、UDP/TCP/TLS URL 和 DoH。
- 多个普通 DNS 上游生成 sing-box `evaluate` / `respond` 竞速规则：接受先就绪且 `response_rcode=NOERROR` 的响应；没有符合条件的结果时落到第一个上游。单个服务器直接作为默认上游。这是已实现的配置生成逻辑，仍需原生内核及网络测试验证。
- 设置 `encrypted-dns-server` 后，常规查询只使用指定的 HTTPS/DoH 上游；多个加密上游同样生成竞速规则。第一个普通 `dns-server` 用来解析加密 DNS 端点的主机名，未配置普通 DNS 时使用系统解析。加密查询失败不会静默回退到明文 DNS，报告 `ENCRYPTED_DNS_ADAPTED`。此参数目前只接受 HTTPS 端点。
- `[Host]` 的显式映射先于通用上游竞速；内部地址解析不指定固定默认服务器，以便继续使用这些映射和 DNS 规则。
- `[Host]` 支持精确域名的静态 IP 映射，以及精确域名或 `*.suffix` 的 `server:` 映射。静态通配符映射和其他通配符模式暂不支持。
- 普通 DNS 通过 VPN 接管，Fake-IP 保存域名关联。独立加密 DNS 等无法恢复域名的连接依赖 App、IP 或 FINAL 路由，不承诺域名规则必然命中。
- `skip-proxy` 是系统代理选项，导入时提示。
- `ipv6-vif = disabled`（旧写法 `off`）使用 IPv4 隧道，`auto` 按当前底层网络选择，`always` 使用双栈隧道。省略时 Tern 默认自动判断。App 中为此配置选择的隧道模式优先，选择「跟随配置」即可恢复文件的设置。详见 [Surge General 配置说明](https://manual.nssurge.com/profile/general.html)。
- IPv4 隧道只向 Android 提供 IPv4 地址。通过隧道接管的普通 DNS 对 A 查询继续分配 Fake-IP，对 AAAA 查询返回成功、零条记录。切换隧道模式时保留 Fake-IP 地址池与路由规则。代理端点继续使用配置中的真实 DNS 上游。
- `ipv6 = true/false` 是 Surge 的域名解析偏好。Tern 校验该字段并在导入时提示平台差异，隧道模式由 `ipv6-vif` 和 App 内选择决定。
- GEOIP 数据来源和版本与 Surge 可能不同；数据库来源一致前不能承诺每个 IP 的结果一致。

## 明确不执行的章节

`MITM`、`URL Rewrite`、`Header Rewrite`、`Body Rewrite`、`Map Local`、`Script`、`Panel` 被列入不生效报告。解析模型仅保存“内容省略”及位置，不保存这些章节的任意载荷、CA 私钥或口令。

其他未知章节以及未知 `[General]` 选项默认作为错误处理，避免遗漏流量行为。`[General]` 当前接受 DNS 设置、日志级别、测速 URL 和超时，以及上表中的平台适配字段。

## 检查与限制

- 解析器输入上限 10 MiB / 100000 行；Android 文件导入和单个依赖下载上限为 8 MiB。表达式与策略组深度上限 64，资源展开深度 32，展开条目 100000；依赖最多 1024 个，文本总量最多 20 MiB。
- 配置编译不进行 DNS、节点连通或真实凭据验证；只进行语法和静态语义校验。
- `InspectProfileKt profile.conf [--resources directory]` 只输出数量、规则类型及诊断代码。它不输出名称、地址、密码、源文本、订阅 URL 或生成的内核 JSON。
- CLI 不联网；本地依赖只能从显式资源目录内读取，不接受绝对路径或逃逸该目录的符号链接。
- 未知协议、未知类型在 CLI 汇总中统一显示为 `UNSUPPORTED`，避免把任意输入值带入日志。

参考语义：[Surge 配置格式](https://manual.nssurge.com/profile/format.html)、[规则体系](https://manual.nssurge.com/rules/overview.html)、[策略组](https://manual.nssurge.com/policy-groups/overview.html)、[sing-box 配置](https://sing-box.sagernet.org/configuration/)。
