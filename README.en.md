<div align="center">

<img src="assets/preview/app-icon-current.png" width="88" alt="IceFlow app icon">

# IceFlow

**A modern Android proxy client · Pure-Rust IceCore & Mihomo core editions**

<p>
  <a href="https://github.com/HlONGlin/IceFlow/releases/latest"><img src="https://img.shields.io/github/v/release/HlONGlin/IceFlow?display_name=tag&style=flat-square&color=1677FF" alt="Latest release"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Rust-IceCore-F74C00?style=flat-square&logo=rust&logoColor=white" alt="Rust IceCore">
  <img src="https://img.shields.io/badge/Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
</p>

[Download the stable release](https://github.com/HlONGlin/IceFlow/releases/latest) · [简体中文](README.md)

</div>

---

IceFlow is an Android proxy client built with Jetpack Compose. Starting with `v0.2.0.1`, it offers two core editions sharing the same UI, subscription, and routing experience: **IceCore** (pure-Rust core shipped on the `dual` upgrade channel for seamless in-place updates) and **Mihomo** (`single` channel).

**Release** `v0.2.0.1` · **Version code** `201` · **Android** 8.0+

## Downloads

| Edition (Update Channel) | Core | Download |
| --- | --- | --- |
| **IceCore (`dual` channel)** | Pure-Rust IceCore (18 protocols + native TUN) | [Universal APK](https://github.com/HlONGlin/IceFlow/releases/download/v0.2.0.1/IceFlow-0.2.0.1-dual-universal-release.apk) |
| **Mihomo (`single` channel)** | Mihomo | [Universal APK](https://github.com/HlONGlin/IceFlow/releases/download/v0.2.0.1/IceFlow-0.2.0.1-single-universal-release.apk) |

> Existing `dual` (Xray + Mihomo + Rust TUN) users automatically upgrade in-place to **IceCore** via the in-app updater or by installing the `dual` channel APK, preserving all nodes, subscriptions, routing rules, and settings.

The [v0.2.0.1 release](https://github.com/HlONGlin/IceFlow/releases/tag/v0.2.0.1) also offers `arm64-v8a`, `armeabi-v7a` and `x86_64` packages. Choose the universal APK if you are unsure which architecture your device uses. The signing certificate is unchanged, so you can update an existing release install without losing app data.

### What's New in v0.2.0.1

- **Pure-Rust IceCore Engine**: Replaces the legacy `dual` Xray + Mihomo + tun2proxy stack with a single native Rust library (`libiceflow_core.so`), eliminating the local SOCKS5 loopback hop and Go runtime overhead, shrinking the signed `arm64-v8a` APK to ~**13.2 MB**.
- **Network Stack & Protocol Upgrades**: Powered by `smoltcp 0.14` with TCP CUBIC congestion control, an event-driven zero-idle-wakeup TUN loop, stale FakeIP SNI/Host auto-recovery, on-demand GeoSite/GeoIP loading, 18+ proxy protocols, post-quantum `X25519MLKEM768` REALITY, per-outbound traffic telemetry, and concurrent connected-session node delay testing.
- **Mihomo Edition Preserved**: Continues maintaining the `single` Mihomo build alongside IceCore for users who prefer the Clash/Mihomo ecosystem.
- **Standardized App Icon**: Refreshed adaptive launcher icons across all densities with balanced proportions and updated previews.
- **Seamless In-Place Upgrade**: Keeps the `dual` release channel and signing key so existing `dual` users update directly to `v0.2.0.1` without losing data.

<details>
<summary>Previous Releases (v0.1.5.5 / v0.1.5.4)</summary>

#### v0.1.5.5

- Set the VPN MTU under **Settings → DNS & Network** in both variants. The range is 1280–1500 bytes and the default is 1500. Saving a new value reconnects an active VPN.
- Changing the app's text size keeps the current VPN session connected.
- The single variant no longer adds duplicate brackets when dialing IPv6 addresses from manual or Clash-imported nodes.

#### v0.1.5.4

- The dual variant enables IPv6 dialing in its embedded Mihomo adapter and accepts bracketed IPv6 server addresses in Clash profiles.
- In dual rule mode, the domestic resolver handles matching domains. Embedded adapters use HTTPS for the default remote resolver and TCP for other remote DNS IP addresses.
- The single variant accepts AnyTLS nodes with a boolean `tls` field in Clash subscriptions, preventing the “node or subscription configuration invalid” error.
- See the [v0.1.5.3 change log](docs/CHANGELOG-v0.1.5.3.md#english) for the previous release.

</details>

## App Module Preview

These screens were captured while IceFlow single v0.1.5.1 was running on `emulator-5566` (Pixel Tablet, Android 15 / API 35). The gallery focuses on nodes, groups, routing, settings and import. Click any image to open the full emulator capture.

<table>
  <tr>
    <td align="center" width="50%">
      <b>Node Management</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/nodes.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/nodes.png" width="360" alt="Node list and actions in the full emulator screen"></a><br>
      <sub>Review node protocols and manage entries in a group.</sub>
    </td>
    <td align="center" width="50%">
      <b>Groups</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/groups.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/groups.png" width="360" alt="Group list and actions in the full emulator screen"></a><br>
      <sub>See local groups and their node counts.</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <b>Rule-Based Routing</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/routing.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/routing.png" width="360" alt="Routing rules and policies in the full emulator screen"></a><br>
      <sub>Adjust rule order, match conditions and traffic outlets.</sub>
    </td>
    <td align="center" width="50%">
      <b>Proxy Settings</b><br>
      <a href="assets/screenshots/emulator/v0.1.5.1/modules/settings.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/settings.png" width="360" alt="Theme, routing and local SOCKS5 settings in the full emulator screen"></a><br>
      <sub>Theme, night mode, routing mode and local proxy options.</sub>
    </td>
  </tr>
</table>

### Import Confirmation

External node imports show a review step first. Confirming adds the entry to the current group without starting a connection.

<table>
  <tr>
    <td align="center" width="50%"><b>Confirm Import</b><br><a href="assets/screenshots/emulator/v0.1.5.1/modules/import-confirm.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/import-confirm.png" width="300" alt="Node import dialog in the full emulator screen"></a></td>
    <td align="center" width="50%"><b>Import Complete</b><br><a href="assets/screenshots/emulator/v0.1.5.1/modules/import-complete.png"><img src="assets/screenshots/emulator/v0.1.5.1/modules/import-complete.png" width="300" alt="Import completion notice in the full emulator screen"></a></td>
  </tr>
</table>

> `127.0.0.1:1080` in the node list is a local SOCKS5 demo entry, not a public working node. These screenshots show the app UI and do not represent an upstream proxy or real-world throughput.

<details>
<summary>Network interruption and recovery screens</summary>

<table>
  <tr>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/connected.png" width="220" alt="Connected"><br><sub>Connected</sub></td>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/network-waiting.png" width="220" alt="Waiting during network loss"><br><sub>Waiting for the network</sub></td>
    <td align="center" width="33%"><img src="assets/screenshots/emulator/v0.1.5.1/restored.png" width="220" alt="Connection restored"><br><sub>Automatic reconnection</sub></td>
  </tr>
</table>

</details>

## Features

| Area | Capabilities |
| --- | --- |
| Protocols | VLESS (Reality / post-quantum `X25519MLKEM768` / XHTTP), VMess, Trojan, Shadowsocks, Mieru, Hysteria / Hysteria2, TUIC, WireGuard, AnyTLS, ShadowTLS, Snell, SSH, MASQUE, SSR, Sudoku, HTTP and SOCKS (availability depends on selected core) |
| Import | Clash YAML, QR codes, HTTPS subscriptions, node links, deep links and config files |
| Routing | Rule-based routing, on-demand GeoSite/GeoIP loading, per-app proxy, FakeIP with SNI/Host recovery, DNS routing, IPv6, proxy chains and rule-specific outbound selection |
| Management | Node groups, subscription updates, batch import, concurrent connected-session latency tests, per-outbound traffic telemetry, backup and restore |
| Experience | Material Design 3, dark mode, themes, responsive layout, network-change self-healing and automatic recovery |

## Core Editions Comparison

| Aspect | IceCore (`dual` channel) | Mihomo (`single` channel) |
| --- | --- | --- |
| Core Engine | Self-developed pure-Rust single library (`libiceflow_core.so`) | Mihomo (Go / gomobile AAR) |
| TUN Stack | Native `smoltcp 0.14` (CUBIC) + event-driven `AsyncFd` TUN, zero local loopback hop | Built-in Mihomo TUN |
| Highlights | Post-quantum `X25519MLKEM768` REALITY, connected-session latency probes, zero-idle-wakeup standby, native `mieru://` Protobuf decoding | Full Clash / Mihomo ecosystem compatibility |
| Update Channel | `dual` (direct in-place upgrade for legacy dual installs) | `single` |

Both editions share the app UI, node management, subscriptions and routing experience. Capabilities specific to a core are clearly indicated in the app.

## Connection Flow

~~~mermaid
flowchart TB
    UI["Jetpack Compose UI"] --> VPN["Android VpnService / TUN"]
    VPN --> DUAL["dual channel · IceCore (Pure Rust + Native TUN)"]
    VPN --> SINGLE["single channel · Mihomo"]
    DUAL --> ROUTE["Rule routing / DNS / Outbound protocols"]
    SINGLE --> ROUTE
    ROUTE --> SERVER["Remote proxy server"]
~~~

## Quick Start

1. Download the APK for your device from [Releases](https://github.com/HlONGlin/IceFlow/releases/latest).
2. Add a node, import an HTTPS subscription, or share a node to IceFlow from another app.
3. Select a node and tap connect. Approve Android's VPN permission on the first connection.
4. If the network drops while connected, wait for it to return; IceFlow reconnects automatically.

## Deep Links and Imports

External imports show a confirmation dialog first. Nothing is written and no connection starts before confirmation.

| Entry point | Example |
| --- | --- |
| Clash subscription | `clash://install-config?url=https%3A%2F%2Fexample.com%2Fsub` |
| IceFlow subscription | `iceflow://install-config?url=https%3A%2F%2Fexample.com%2Fsub&name=My%20Sub` |
| v2rayN subscription | `v2rayn://install-sub?url=https%3A%2F%2Fexample.com%2Fsub` |
| sing-box profile | `sing-box://import-remote-profile?url=https%3A%2F%2Fexample.com%2Fsub` |
| Node links | `vmess://`, `vless://`, `trojan://`, `ss://`, `ssr://`, `hysteria2://`, `hy2://`, `tuic://`, `wireguard://`, `anytls://`, `mierus://` |
| Config files | Open `.yaml`, `.yml`, `.json` or `.txt` from a file manager (4 MiB limit) |

Subscriptions require HTTPS. Duplicate URLs are not added twice. Full `mieru://` Protobuf links are natively decoded by the IceCore (`dual` channel) edition.

<details>
<summary><b>Build from Source</b></summary>

### Requirements

- JDK 17
- Android SDK 36 and NDK (NDK 28+ recommended)
- Rust, `cargo-ndk`, and CMake (required for `dual` / IceCore)
- Go 1.26+ (required only for `single` / Mihomo)

### Project Structure

| Directory | Purpose |
| --- | --- |
| `app/` | Android app, Compose UI, VPN service and core variant bridges |
| `native/icecore/` | Self-developed pure-Rust IceCore engine crate (`dual` channel) |
| `native/rust-core/` | Android JNI bridge for IceCore producing `libiceflow_core.so` |
| `mihomo-wrapper/` | Mihomo gomobile wrapper (`single` channel) |
| `docs/` | Architecture, quick start and design notes |

### Release Signing

For a signed release build, set all four environment variables locally or leave all four unset. Never commit signing keys or passwords.

~~~powershell
$env:ICEFLOW_KEYSTORE_PATH="path/to/keystore.jks"
$env:ICEFLOW_KEYSTORE_PASSWORD="keystore_password"
$env:ICEFLOW_KEY_ALIAS="key_alias"
$env:ICEFLOW_KEY_PASSWORD="key_password"
~~~

### Windows

~~~powershell
# Pure-Rust IceCore + JNI native library (dual channel)
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
.\native\rust-core\build-android.ps1

# Mihomo AAR (single channel)
.\mihomo-wrapper\build-aar.ps1

# Unit tests and debug APKs
.\gradlew.bat testDualDebugUnitTest testSingleDebugUnitTest assembleDualDebug assembleSingleDebug
~~~

### Linux / macOS

~~~bash
# Pure-Rust IceCore + JNI native library (dual channel)
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
./native/rust-core/build-android.sh

# Mihomo AAR (single channel)
./mihomo-wrapper/build-aar.sh

# Unit tests and debug APKs
./gradlew testDualDebugUnitTest testSingleDebugUnitTest assembleDualDebug assembleSingleDebug
~~~

> On Windows, an ASCII-only project path is recommended. Non-ASCII paths may cause Gradle tests to fail with `ClassNotFoundException`.

</details>

<details>
<summary><b>Testing and Validation</b></summary>

- `app/src/test`, `app/src/testDual` and `app/src/testSingle`: JVM unit tests for shared, IceCore (`dual`), and Mihomo (`single`) code.
- `app/src/androidTest` and `app/src/androidTestDual`: Android instrumentation and IceCore JNI bridge tests.
- `native/icecore/` and `native/rust-core/`: Rust engine and bridge unit tests (`cargo test` in each directory).
- `mihomo-wrapper/`: Go unit tests (`go test ./...`).

~~~powershell
.\gradlew.bat testDualDebugUnitTest testSingleDebugUnitTest
.\gradlew.bat connectedDualDebugAndroidTest connectedSingleDebugAndroidTest
~~~

- `v0.2.0.1` was validated on an arm64 physical device for in-place upgrade over legacy `dual`, IceCore cold start, VLESS / AnyTLS / Mieru hot switching, zero-idle-wakeup TUN standby, and signed release APK installation.
- `v0.1.5.1` was validated on `emulator-5566` (Pixel Tablet, Android 15, API 35, x86_64) for dual/single offline startup, network-loss waiting and automatic recovery.

</details>

## Updates

IceFlow can quietly check GitHub Releases after startup and notify you when an update is available. You can also check manually under **Settings → About → IceFlow** or turn off automatic reminders.

## Documentation

- [Quick Start](docs/IceFlow-QuickStart.md)
- [Architecture](docs/IceFlow-Architecture.md)
- [Network Recovery](docs/RECONNECTION_OPTIMIZATION.md)
- Previous changes: [v0.1.5.2](docs/CHANGELOG-v0.1.5.2.md) · [v0.1.5.1](docs/CHANGELOG-v0.1.5.1.md)
- [Test Reports](docs/core-migration/FEATURE_MAP.md)

## Known Limitations

- Subscription URLs must use HTTPS. Subscription content is limited to 4 MiB and the routing database to 64 MiB.
- Android's Always-on VPN and Block connections without VPN settings are required for system-level blocking.
- Full `mieru://` Protobuf links are natively decoded only in the IceCore (`dual` channel) edition.

<div align="center">

**If IceFlow helps you, consider giving it a Star ⭐**

</div>
