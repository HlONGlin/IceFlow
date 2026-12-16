<div align="center">

<img src="assets/preview/app-icon-current.png" width="88" alt="IceFlow app icon">

# IceFlow

**现代化 Android 代理客户端 · IceCore 自研纯 Rust 内核 / Mihomo 双方案**

<p>
  <a href="https://github.com/HlONGlin/IceFlow/releases/latest"><img src="https://img.shields.io/github/v/release/HlONGlin/IceFlow?display_name=tag&style=flat-square&color=1677FF" alt="最新版本"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Rust-IceCore-F74C00?style=flat-square&logo=rust&logoColor=white" alt="Rust IceCore">
  <img src="https://img.shields.io/badge/Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
</p>

[下载正式版](https://github.com/HlONGlin/IceFlow/releases/latest) · [English](README.en.md)

</div>

---

IceFlow 是一款基于 Jetpack Compose 的 Android 代理客户端，提供节点与订阅管理、规则分流，以及网络中断后的自动恢复体验。自 `v0.2.0.1` 起提供 **IceCore（自研纯 Rust 内核，沿用 `dual` 更新通道无缝升级）** 与 **Mihomo（`single` 变体）** 两个核心方案，共享 UI、订阅与路由能力。

**版本** `v0.2.0.1` · **版本码** `201` · **Android** 8.0 及以上

## 下载

| 方案（更新通道） | 核心 | 下载 |
| --- | --- | --- |
| **IceCore（`dual` 通道）** | 自研纯 Rust 内核（18 协议 + 原生 TUN） | [通用 APK](https://github.com/HlONGlin/IceFlow/releases/download/v0.2.0.1/IceFlow-0.2.0.1-dual-universal-release.apk) |
| **Mihomo（`single` 通道）** | Mihomo | [通用 APK](https://github.com/HlONGlin/IceFlow/releases/download/v0.2.0.1/IceFlow-0.2.0.1-single-universal-release.apk) |

> 原 `dual`（Xray + Mihomo + Rust TUN）用户直接检查更新或覆盖安装 `dual` 通道 APK 即可无缝升级至自研 **IceCore** 内核，所有节点、订阅、路由规则与设置均完整保留。

[v0.2.0.1 Release](https://github.com/HlONGlin/IceFlow/releases/tag/v0.2.0.1) 也提供 `arm64-v8a`、`armeabi-v7a` 和 `x86_64` 架构包。不确定设备架构时，选择通用 APK。正式签名未变，可以覆盖安装并保留数据。

### v0.2.0.1 重大更新

- **自研纯 Rust 内核 IceCore 上线**：全面替换原 `dual` 变体中的 Xray + Mihomo + tun2proxy 架构，收敛为单一纯 Rust 原生库（`libiceflow_core.so`），消除本地 SOCKS5 二次转发与 Go 运行时开销，`arm64-v8a` 正式包体积精简至约 **13.2 MB**。
- **性能与网络栈升级**：内置 `smoltcp 0.14` + TCP CUBIC 拥塞控制、事件驱动零空转 TUN 协议栈、过期 FakeIP SNI/Host 自动恢复、按需 GeoSite/GeoIP 加载，支持 18+ 种代理协议、后量子 `X25519MLKEM768` REALITY、按出站流量统计及连接中并发节点测速。
- **保留 Mihomo（`single`）方案**：继续独立维护 Mihomo 单核变体，满足习惯 Clash/Mihomo 生态的用户需求。
- **全新标准比例应用图标**：重构全分辨率自适应图标与预览图，视觉比例更协调。
- **无缝覆盖升级**：沿用 `dual` 更新通道与应用签名，原双核用户可直接通过应用内更新或覆盖安装升至 `v0.2.0.1`，配置与数据完整保留。

<details>
<summary>查看历史版本更新（v0.1.5.5 / v0.1.5.4）</summary>

#### v0.1.5.5

- 单核和双核版均可在 **设置 → DNS 与网络 → VPN MTU** 调整隧道 MTU，范围为 1280–1500 字节，默认 1500。VPN 已连接时，保存新值会自动重连。
- 修改应用字号时，保留当前 VPN 连接。
- 修复单核版拨号时重复添加 IPv6 地址方括号的问题，兼容手工节点和 Clash 导入节点。

#### v0.1.5.4

- 双核版修复内嵌 Mihomo 拨号时禁用 IPv6 的问题，并兼容 Clash 配置中带方括号的 IPv6 服务器地址。
- 双核规则模式下，国内 DNS 仅用于匹配的域名。使用内嵌代理时，默认远程 DNS 通过 HTTPS 查询，其他 IP 地址通过 TCP 查询。
- 单核版兼容 Clash 订阅中带布尔 `tls` 字段的 AnyTLS 节点，避免提示“节点或订阅配置无效”。
- 上一版的变更见 [v0.1.5.3 更新记录](docs/CHANGELOG-v0.1.5.3.md)。

</details>

## 应用模块实机预览

以下画面来自 IceFlow single v0.1.5.1，在 `emulator-5566`（Pixel Tablet、Android 15 / API 35）运行时截取。主展示覆盖节点、分组、路由、设置和导入模块；点击各图可查看完整模拟器截图。

<table>
  <tr>
    <td align="center" width="50%">
      <b>节点管理</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/nodes.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/nodes.png" width="360" alt="节点列表与节点操作，完整模拟器页面"></a><br>
      <sub>查看节点协议、分组并管理节点。</sub>
    </td>
    <td align="center" width="50%">
      <b>分组管理</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/groups.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/groups.png" width="360" alt="分组列表与分组操作，完整模拟器页面"></a><br>
      <sub>集中查看本地分组及其节点数量。</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <b>规则路由</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/routing.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/routing.png" width="360" alt="路由规则与代理策略，完整模拟器页面"></a><br>
      <sub>调整规则顺序、匹配条件和流量出口。</sub>
    </td>
    <td align="center" width="50%">
      <b>代理设置</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/settings.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/settings.png" width="360" alt="主题、路由和本地 SOCKS5 设置，完整模拟器页面"></a><br>
      <sub>主题、夜间模式、路由方式及本地代理选项。</sub>
    </td>
  </tr>
</table>

### 导入确认

外部节点导入前会先展示内容供确认；确认后写入当前分组，不会自动连接。

<table>
  <tr>
    <td align="center" width="50%"><b>确认导入</b><br><a href="assets/screenshots/emulator/v0.1.5.1/modules/import-confirm.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/import-confirm.png" width="300" alt="导入节点确认对话框，完整模拟器页面"></a></td>
    <td align="center" width="50%"><b>导入完成</b><br><a href="assets/screenshots/emulator/v0.1.5.1/modules/import-complete.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/import-complete.png" width="300" alt="节点导入完成提示，完整模拟器页面"></a></td>
  </tr>
</table>

> 节点列表中的 `127.0.0.1:1080` 是演示用本地 SOCKS5 条目，不是可用的公共节点；截图仅展示界面模块，不代表代理上游或实际吞吐速度。

<details>
<summary>查看网络中断与恢复画面</summary>

<table>
  <tr>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/connected.png" width="220" alt="正常连接"><br><sub>正常连接</sub></td>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/network-waiting.png" width="220" alt="网络中断等待"><br><sub>网络中断时等待恢复</sub></td>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/restored.png" width="220" alt="网络恢复"><br><sub>网络恢复后自动重连</sub></td>
  </tr>
</table>

</details>

## 功能一览

| 类别 | 支持能力 |
| --- | --- |
| 协议 | VLESS（含 Reality / `X25519MLKEM768` 后量子 / XHTTP）、VMess、Trojan、Shadowsocks、Mieru、Hysteria / Hysteria2、TUIC、WireGuard、AnyTLS、ShadowTLS、Snell、SSH、MASQUE、SSR、Sudoku、HTTP、SOCKS（部分协议依所选核心而定） |
| 导入 | Clash YAML、二维码、HTTPS 订阅、节点分享链接、深链接、配置文件 |
| 路由 | 规则分流、按需 GeoSite/GeoIP 加载、分应用代理、FakeIP 与 SNI/Host 恢复、DNS 分流、IPv6、代理链、按规则指定出口 |
| 管理 | 节点分组、订阅更新、批量导入、连接中并发延迟测试、按出站流量统计、备份与恢复 |
| 体验 | Material Design 3、深色模式、主题切换、响应式布局、切网自愈与断网自动恢复 |

## 核心方案对比

| 维度 | IceCore（`dual` 通道） | Mihomo（`single` 通道） |
| --- | --- | --- |
| 内核实现 | 自研纯 Rust 单原生库（`libiceflow_core.so`） | Mihomo（Go / gomobile AAR） |
| 隧道栈 | 原生 `smoltcp 0.14`（CUBIC）+ `AsyncFd` 事件驱动 TUN，无本地二次转发 | Mihomo 内置 TUN |
| 特色能力 | 后量子 `X25519MLKEM768` REALITY、连接中并发测速、零空转待机、原生 `mieru://` Protobuf 解析 | 兼容 Clash / Mihomo 生态特性与节点格式 |
| 更新通道 | `dual`（原双核用户可直接覆盖升级） | `single` |

两个方案共享应用界面、节点管理、订阅和路由体验。依赖特定核心的协议能力会在应用中明确提示。

## 连接结构

~~~mermaid
flowchart TB
    UI["Jetpack Compose UI"] --> VPN["Android VpnService / TUN"]
    VPN --> DUAL["dual 通道 · IceCore (纯 Rust + 原生 TUN)"]
    VPN --> SINGLE["single 通道 · Mihomo"]
    DUAL --> ROUTE["规则分流 / DNS / 协议出站"]
    SINGLE --> ROUTE
    ROUTE --> SERVER["远端代理服务器"]
~~~

## 快速开始

1. 从 [Release](https://github.com/HlONGlin/IceFlow/releases/latest) 下载适合设备的 APK。
2. 添加节点、导入 HTTPS 订阅，或从其他应用分享节点到 IceFlow。
3. 选择节点并点击连接；首次连接时按 Android 提示授权 VPN。
4. 连接期间若网络中断，等待网络恢复即可，应用会自动重连。

## 深链接与导入

外部导入会先显示确认框；确认前不会写入配置，也不会自动连接。

| 入口 | 示例 |
| --- | --- |
| Clash 订阅 | `clash://install-config?url=https%3A%2F%2Fexample.com%2Fsub` |
| IceFlow 订阅 | `iceflow://install-config?url=https%3A%2F%2Fexample.com%2Fsub&name=My%20Sub` |
| v2rayN 订阅 | `v2rayn://install-sub?url=https%3A%2F%2Fexample.com%2Fsub` |
| sing-box 配置 | `sing-box://import-remote-profile?url=https%3A%2F%2Fexample.com%2Fsub` |
| 节点链接 | `vmess://`、`vless://`、`trojan://`、`ss://`、`ssr://`、`hysteria2://`、`hy2://`、`tuic://`、`wireguard://`、`anytls://`、`mierus://` |
| 配置文件 | 从文件管理器打开 `.yaml`、`.yml`、`.json` 或 `.txt`（最大 4 MiB） |

订阅仅接受 HTTPS；相同地址不会重复添加。完整 `mieru://` Protobuf 链接由 IceCore（`dual` 通道）原生解析支持。

<details>
<summary><b>从源码构建</b></summary>

### 环境要求

- JDK 17
- Android SDK 36 与 NDK（推荐 NDK 28+）
- Rust、`cargo-ndk` 与 CMake（构建 `dual` / IceCore 方案需要）
- Go 1.26+（仅构建 `single` / Mihomo 方案需要）

### 项目结构

| 目录 | 用途 |
| --- | --- |
| `app/` | Android 应用、Compose 界面、VPN 服务与双核心适配层 |
| `native/icecore/` | 自研纯 Rust 核心引擎 crate（`dual` 通道使用） |
| `native/rust-core/` | IceCore 的 Android JNI 桥接层，产出 `libiceflow_core.so` |
| `mihomo-wrapper/` | Mihomo 的 gomobile 封装（`single` 通道使用） |
| `docs/` | 架构、快速开始与设计说明 |

### Release 签名

需要发布签名时，在本地设置以下环境变量；构建脚本要求四项全部提供或全部留空。不要将密钥或密码提交到仓库。

~~~powershell
$env:ICEFLOW_KEYSTORE_PATH="path/to/keystore.jks"
$env:ICEFLOW_KEYSTORE_PASSWORD="keystore_password"
$env:ICEFLOW_KEY_ALIAS="key_alias"
$env:ICEFLOW_KEY_PASSWORD="key_password"
~~~

### Windows

~~~powershell
# IceCore 纯 Rust 核心 + JNI 原生库（dual 通道使用）
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
.\native\rust-core\build-android.ps1

# Mihomo AAR（single 通道使用）
.\mihomo-wrapper\build-aar.ps1

# 单元测试与 debug APK
.\gradlew.bat testDualDebugUnitTest testSingleDebugUnitTest assembleDualDebug assembleSingleDebug
~~~

### Linux / macOS

~~~bash
# IceCore 纯 Rust 核心 + JNI 原生库（dual 通道使用）
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
./native/rust-core/build-android.sh

# Mihomo AAR（single 通道使用）
./mihomo-wrapper/build-aar.sh

# 单元测试与 debug APK
./gradlew testDualDebugUnitTest testSingleDebugUnitTest assembleDualDebug assembleSingleDebug
~~~

> Windows 下建议使用纯英文项目路径；非 ASCII 路径可能导致 Gradle 测试出现 `ClassNotFoundException`。

</details>

<details>
<summary><b>测试与验证</b></summary>

- `app/src/test`、`app/src/testDual` 与 `app/src/testSingle`：通用、IceCore（`dual`）与 Mihomo（`single`）JVM 单元测试。
- `app/src/androidTest` 与 `app/src/androidTestDual`：Android 仪器测试与 IceCore JNI 桥接测试。
- `native/icecore/` 与 `native/rust-core/`：Rust 核心与桥接单元测试（分别运行 `cargo test`）。
- `mihomo-wrapper/`：Go 单元测试（运行 `go test ./...`）。

~~~powershell
.\gradlew.bat testDualDebugUnitTest testSingleDebugUnitTest
.\gradlew.bat connectedDualDebugAndroidTest connectedSingleDebugAndroidTest
~~~

- `v0.2.0.1` 已在 arm64 真机验证从旧版 `dual` 覆盖升级、IceCore 冷启动、VLESS / AnyTLS / Mieru 节点热切换、事件驱动零空转 TUN 及正式签名包安装。
- `v0.1.5.1` 已在 `emulator-5566`（Pixel Tablet、Android 15、API 35、x86_64）验证双变体离线启动、网络中断等待与自动恢复。

</details>

## 自动更新

应用可在启动后静默检查 GitHub Releases；发现新版本时提醒更新。也可在「设置 → 关于 → IceFlow」手动检查，并关闭自动提醒。

## 项目文档

- [快速开始](docs/IceFlow-QuickStart.md)
- [架构说明](docs/IceFlow-Architecture.md)
- [网络恢复优化](docs/RECONNECTION_OPTIMIZATION.md)
- 历史变更：[v0.1.5.2](docs/CHANGELOG-v0.1.5.2.md) · [v0.1.5.1](docs/CHANGELOG-v0.1.5.1.md)
- [测试报告目录](docs/core-migration/FEATURE_MAP.md)

## 已知限制

- 订阅地址仅支持 HTTPS，订阅内容上限 4 MiB，路由数据库上限 64 MiB。
- 系统级无 VPN 阻断需要在 Android 中开启「始终开启 VPN」和「阻止无 VPN 连接」。
- 完整 `mieru://` Protobuf 链接仅由 IceCore（`dual` 通道）原生解析。

<div align="center">

**觉得项目有帮助？欢迎点亮 Star ⭐**

</div>
