# 小星野VPN

安卓 VPN 客户端，基于 Xray-core（[AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)），
用系统 VpnService 建立 TUN 全局代理。自己用的小工具，不是机场、也不内置任何节点。

## 功能

- **扫码添加**：扫描节点二维码（vmess / vless / trojan / ss 链接）直接添加；
  扫到 http(s) 链接则当作订阅拉取。
- **粘贴链接添加**：粘贴单个节点链接，或多行链接批量添加。
- **订阅链接添加**：粘贴机场订阅 URL，拉取并解析全部节点（支持明文链接、base64 链接
  与 Clash / Clash.Meta YAML 订阅）；之后可一键「更新订阅」。
- **协议**：VMess、VLESS、Trojan、Shadowsocks；
  传输 tcp / ws / grpc / httpupgrade / xhttp / h2 / kcp / quic；
  安全层 none / tls / reality（含 sni、fp、pbk、sid、spx、flow、alpn 等常见参数）。
- **全局代理**：TUN 模式接管全部流量，DNS 走 1.1.1.1 / 8.8.8.8 并经隧道解析；
  本应用自身流量不进隧道，避免回环。本地另开 SOCKS5 10808（127.0.0.1）备用。
- 节点保存在本机，选中状态、订阅链接都会记住；长按节点可删除。
- **延迟测试**：一键测全部节点的 TCP 直连延迟并按延迟排序，帮你挑最快的节点
  （近似值，不走代理协议握手）。

## 构建方法（GitHub Actions，无需电脑）

1. 把本工程推到 GitHub 仓库（公开或私有均可）。
2. 打开仓库的 **Actions** 页，运行 **Build APK** 工作流（push 到 main/master 也会自动触发）。
3. 工作流会：装 JDK 17 与 Gradle 8.7 → 下载最新版 `libv2ray.aar` 到 `app/libs/` →
   `gradle :app:assembleDebug` → 把 APK 上传为 artifact。
4. 在该次运行页面底部下载 artifact **XiaoxingyeVPN-debug-apk**，解压得到 APK，
   传到手机安装（debug 签名，可直接安装；覆盖安装需签名一致）。

本地有 Android Studio 的话：先手动把 `libv2ray.aar` 放到 `app/libs/`，再正常构建即可。

## 使用方法

1. 打开应用，点「扫码添加」扫节点/订阅二维码，或点「订阅链接」粘贴机场订阅 URL 拉取节点，
   也可以点「粘贴链接」直接粘单个节点。
2. 在列表里点选一个节点。
3. 点「连接」，首次会弹系统 VPN 授权，同意后即全局代理；通知栏可断开。
4. 换节点：先断开，选中新节点再连接。

## 版本说明

- **v1.6**：新增「网站测试」。选中一个节点点「网站测试」，应用会用核心的
  `measureOutboundDelay` 经该节点真实请求 Google、YouTube、GitHub、ChatGPT、X、
  Telegram、Netflix、Wikipedia 八个站点，逐个显示延迟（核心返回整数毫秒）；
  站点已连通但返回非 200/204（如 403 拦截代理 IP）时单独标注「已连通，站点返回
  HTTP xxx」，与超时/失败区分。VPN 连接中也可测（独立临时核心实例，不影响当前连接）。
- **v1.5**：延迟测试精确到 0.1 毫秒显示（如 128.4 ms），内部以 0.1ms 为单位存储，
  旧版已测数据自动迁移。
- **v1.4**：新增延迟测试。点「延迟测试」会对全部节点做 TCP 连接测速（每节点测 2 次取
  较小值，超时 3 秒，8 线程并发），列表每行显示延迟（绿 <200ms、黄 <500ms、红 ≥500ms、
  超时为灰），测完自动按延迟升序排序（超时排最后，选中节点跟随），也可手动点
  「按延迟排序」；结果会保存，下次打开仍在。注意：测的是到节点地址的 TCP 直连延迟，
  不走代理协议握手，只是近似参考；本应用流量不进隧道，所以 VPN 连接中测的也是直连延迟。
- **v1.3**：修复节点列表渲染崩溃（ArrayAdapter 使用 `simple_list_item_2` 时未指定
  `text1` 资源 ID，订阅拉取成功后渲染节点行即闪退）；崩溃日志捕获在 v1.2 真机回归中
  成功定位到该问题。
- **v1.2**：新增 Clash / Clash.Meta YAML 订阅支持（解析 `proxies:` 列表，块式与流式
  都支持，含 base64 包裹的 YAML），并改为依次尝试三种 User-Agent 拉取
  （XiaoxingyeVPN、v2rayN、ClashMetaForAndroid），任一解析成功即返回，兼容按 UA
  返回不同格式的机场面板；防崩特性（流式限长、gzip、Throwable 捕获）全部保留。
- **v1.1**：修复真机上「拉订阅时闪退」并全面防崩。订阅读取改为流式限长（8MB 上限）、
  支持 gzip 响应；拉取/解析/保存全链路
  改为捕获 Throwable 并以提示代替崩溃；新增崩溃日志捕获，下次启动会在界面上显示
  上次崩溃堆栈并可一键复制；VPN 启动失败也改为捕获 Throwable 并记录错误。
- **v1.0**：首版，扫码/粘贴链接/订阅添加节点，Xray 内核全局代理。

## 已知限制

- **真机连接效果仍在验证中**：v1.0 已在真机安装运行并复现拉订阅闪退，v1.1 针对性修复、
  v1.2 增加 Clash YAML 支持后仍需真机回归（拉订阅、连接、扫码）。代码按 AndroidLibXrayLite 当前 API 编写
  （`startLoop(config, tunFd)`、回调返回 Long），CI 构建如遇内核 API 变动需按报错微调。
- 全局代理模式：暂无分应用代理、无绕过大陆/局域网分流规则（不依赖 geo 数据文件，换取稳定）。
- 订阅只解析 vmess/vless/trojan/ss 节点（链接格式与 Clash YAML 均可）；ss 插件（plugin）
  参数、hysteria2/tuic 等协议暂不支持，带 plugin 的 ss 节点会被跳过。
- 节点兼容性取决于机场参数是否在上述支持范围内；个别魔改参数可能连不上。
- IPv6 流量未接管（TUN 只配 IPv4 路由），在纯 IPv6 网络下可能直连或不可用。
- debug 版 APK 未做混淆与正式签名，仅供自用；不要把含节点的订阅链接分享给他人。
