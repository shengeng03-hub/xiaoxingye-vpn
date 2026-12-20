# 小星野VPN

安卓 VPN 客户端，基于 Xray-core（[AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)），
用系统 VpnService 建立 TUN 全局代理。自己用的小工具，不是机场、也不内置任何节点。

## 功能

- **扫码添加**：扫描节点二维码（vmess / vless / trojan / ss 链接）直接添加；
  扫到 http(s) 链接则当作订阅拉取。
- **粘贴链接添加**：粘贴单个节点链接，或多行链接批量添加。
- **订阅链接添加**：粘贴机场订阅 URL，拉取并解析全部节点（支持 base64 与明文订阅）；
  之后可一键「更新订阅」。
- **协议**：VMess、VLESS、Trojan、Shadowsocks；
  传输 tcp / ws / grpc / httpupgrade / xhttp / h2 / kcp / quic；
  安全层 none / tls / reality（含 sni、fp、pbk、sid、spx、flow、alpn 等常见参数）。
- **全局代理**：TUN 模式接管全部流量，DNS 走 1.1.1.1 / 8.8.8.8 并经隧道解析；
  本应用自身流量不进隧道，避免回环。本地另开 SOCKS5 10808（127.0.0.1）备用。
- 节点保存在本机，选中状态、订阅链接都会记住；长按节点可删除。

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

## 已知限制

- **未做真机测试**：代码按 AndroidLibXrayLite 当前 API 编写
  （`startLoop(config, tunFd)`、回调返回 Long），CI 首次构建如遇内核 API 变动需按报错微调。
- 全局代理模式：暂无分应用代理、无绕过大陆/局域网分流规则（不依赖 geo 数据文件，换取稳定）。
- 订阅只解析 vmess/vless/trojan/ss 链接格式；Clash YAML 订阅、ss 插件（plugin）参数、
  hysteria2/tuic 等协议暂不支持。
- 节点兼容性取决于机场参数是否在上述支持范围内；个别魔改参数可能连不上。
- IPv6 流量未接管（TUN 只配 IPv4 路由），在纯 IPv6 网络下可能直连或不可用。
- debug 版 APK 未做混淆与正式签名，仅供自用；不要把含节点的订阅链接分享给他人。
