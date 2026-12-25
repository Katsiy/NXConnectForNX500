<div align="center">

<img src="docs/images/app-icon.png" width="104" alt="NXConnect Icon" />

# NXConnectForNX500

**将三星 NX500 / NX1 相机接入 Android · iOS · Windows · Linux · macOS**

低延迟 MJPEG 实时取景 · OSD 相机屏幕镜像与触控 · 4 态固件识别 & Reframe 8181 直连  
RAW/SRW 预览与批量下载 · SSE 边拍边传 · Metol LUT 工坊 · 自定义快门声 · 离线多帧高感降噪

**中文** | [English](README.en.md)

[![build](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml/badge.svg)](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml)
![version](https://img.shields.io/badge/release-v2.0.0-b34f22)
![platforms](https://img.shields.io/badge/platforms-Android%20%7C%20iOS%20%7C%20Windows%20%7C%20Linux%20%7C%20macOS-18181a)
![tests](https://img.shields.io/badge/tests-213%20passing-brightgreen)
![license](https://img.shields.io/badge/license-MITNC--1.0-blue)

</div>

---

## 界面预览

### Android（深色 · 5 板块底部导航）

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/android-connect.jpg" width="210" alt="Android Connect" /><br/><sub>连接与机身状态</sub></td>
    <td align="center"><img src="docs/images/v2/android-gallery.jpg" width="210" alt="Android Gallery" /><br/><sub>相册与 RAW 预览</sub></td>
    <td align="center"><img src="docs/images/v2/android-live.jpg" width="210" alt="Android Live View" /><br/><sub>实时取景 + OSD 镜像</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v2/android-tether.jpg" width="210" alt="Android Tether" /><br/><sub>边拍边传仪表盘</sub></td>
    <td align="center"><img src="docs/images/v2/android-lut.jpg" width="210" alt="Android LUT Studio" /><br/><sub>LUT 工作室实时预览</sub></td>
    <td align="center"><img src="docs/images/v2/android-tools.jpg" width="210" alt="Android Tools" /><br/><sub>工具与外观切换</sub></td>
  </tr>
</table>

### iOS（浅色 · 原生 SwiftUI / iOS 26 液态玻璃底栏）

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/ios-connect.jpg" width="220" alt="iOS Connect" /><br/><sub>连接与相机概览</sub></td>
    <td align="center"><img src="docs/images/v2/ios-live.jpg" width="220" alt="iOS Live View" /><br/><sub>NWConnection 取景 + OSD + B 门</sub></td>
    <td align="center"><img src="docs/images/v2/ios-stack.jpg" width="220" alt="iOS Stack Denoise" /><br/><sub>工具 / 离线多帧降噪</sub></td>
  </tr>
</table>

### Desktop（Windows · Linux · macOS）

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/desktop-connect.jpg" width="420" alt="Desktop Connect" /><br/><sub>多网卡探测、状态概览与 v2 守护进程管理</sub></td>
    <td align="center"><img src="docs/images/v2/desktop-live.jpg" width="420" alt="Desktop Live View" /><br/><sub>实时取景、OSD 叠层、B 门与全按键遥控</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v2/desktop-gallery.jpg" width="420" alt="Desktop Gallery" /><br/><sub>RAW + JPG 高速缩略图相册</sub></td>
    <td align="center"><img src="docs/images/v2/desktop-tether.jpg" width="420" alt="Desktop Tether" /><br/><sub>联机热文件夹（原子落盘对接 LR / C1）</sub></td>
  </tr>
</table>

<details>
<summary>查看真实相机菜单 OSD 镜像效果</summary>
<p align="center"><img src="docs/images/osd_menu.png" width="520" alt="Camera OSD Menu Mirror" /></p>
</details>

---

## 五端功能对照

| 功能 | Android (7.0+) | iOS (16.0+) | Windows / Linux / macOS |
|---|:---:|:---:|:---:|
| 共享架构 | KMP `:core` + View/M3 | 原生 SwiftUI（纯 HTTP） | KMP `:core` + Compose Desktop |
| 四态固件自动识别 & Reframe 8181 直连 | ✅ | ✅ | ✅ |
| UDP 广播发现 / 多网卡扫描 | ✅ | 纯 HTTP 扫段（免组播权限） | ✅（可指定网卡） |
| 相册浏览、`.SRW` RAW 预览与批量下载 | ✅ | ✅ | ✅ |
| 低延迟 MJPEG 实时取景 + NV12 回退 | ✅ | ✅（`NWConnection` 直连） | ✅ |
| OSD 屏幕镜像（zlib 压缩）+ 触控注入 | ✅ | ✅ | ✅ |
| B 门长曝光计时器 + 全按键遥控面板 | ✅ | ✅（44/43 键） | ✅（全键 + 键盘快捷键） |
| SSE 边拍边传 / 联机热文件夹 | ✅（前台服务 + 悬浮球） | ✅（前台 + 口袋暗屏模式） | ✅（`.nxpart` 原子写入） |
| Metol LUT 实时预览 + `.cube` 编译上传 | ✅ | ✅ | ✅ |
| 自定义快门声（5 款内置 + `.wav/.ogg`） | ✅ | ✅（WAV 本地试听） | ✅ |
| 离线多帧高感降噪（Stack） | ✅（28MP 分块流式） | ✅（防 Jetsam 流式） | ✅（28MP 低内存流式） |
| HTTP 时间同步（`time/sync`） | ✅ | ✅ | ✅ |
| SSH 22 → Telnet 23 / `capdtm` / 守护进程升级 | ✅ | —（第一阶段纯 HTTP 免 SSH） | ✅ |

> **机型兼容性**：**NX500** 已真机实测；**NX1** / **NX300** 按上游源码完成参数自适应（OSD 尺寸 720×480 vs 800×480、EV 按键 keysym 等），尚未真机回归，详见 [docs/model-compatibility.md](docs/model-compatibility.md)。

---

## ⚠️ 前提：相机端需安装第三方组件

原厂 NX500 固件不提供遥控与传图所需的接口，请在相机上安装下列组件之一：

- **[Metol](https://github.com/WApaperplane/metol)**（原 NX-WA，2026-11 起退役 Telnet 23，改用 **Dropbear SSH 22 空密码**；在相机菜单勾选「远程控制 ☑」开启 80/8080 端口）
- **[Reframe](https://github.com/ottokiksmaler/nx500_nx1_modding)**（可先纯连 **8181 无线相簿**；也可刷入本仓库 `reframe-companion/` 极简伴侣包解锁 20fps 取景、遥控、SSE、快门音等全部功能，不改动 Reframe 原生菜单/LUT/2.5K）
- **[nx-remote-controller-mod](https://github.com/mewlips/nx-remote-controller-mod)** 或经典 NX-KS（Telnet 23 端口）

Android 与桌面端自动执行 **SSH 22 优先 → Telnet 23 回退**；iOS 端全程纯 HTTP，无需 SSH。

> ⚠️ 本仓库不包含、也不分发上游固件本体。刷写第三方组件存在保修失效或设备损坏风险，请自行评估。本项目与三星电子无关联。

---

## 下载与安装

前往 **[Releases](https://github.com/Katsiy/NXConnectForNX500/releases)** 下载对应平台安装包：

- **Android**：下载 `NXConnect-2.0.0.apk` 直接安装（Android 7.0 / API 24+）。
- **Windows**：下载 `NXConnect-Desktop-2.0.0-windows-x64-portable.zip`，解压后双击 `NXConnect Desktop.exe` 即可运行（免安装，内置精简 JVM）。
- **Linux**：从 Releases 或 [GitHub Actions](https://github.com/Katsiy/NXConnectForNX500/actions) 下载 `.tar.gz` 便携包或 `.deb` 安装包。
- **macOS**：下载 `.dmg` 拖入应用程序（桌面端无需 Apple ID 签名；首次打开如遇提示请在终端执行 `xattr -cr "/Applications/NXConnect Desktop.app"` 或右键「打开」）。
- **iOS**：使用 Sideloadly 或 AltStore + 免费 Apple ID 侧载 `NXConnect-unsigned.ipa`（见 [iosApp/README.md](iosApp/README.md)）：
  - 首次打开前：设置 → 通用 → VPN 与设备管理 信任 Apple ID，iOS 16+ 开启「开发者模式」，并在弹窗中允许**本地网络**权限。
  - 免费 Apple ID 证书有效期 7 天、最多同时装 3 个侧载 App。

---

## 从源码构建

### 1. Android & Desktop（Windows / Linux / macOS）

需要 **JDK 17+**（桌面打包推荐 JDK 21）与 **Android SDK 35**。

```bash
git clone https://github.com/Katsiy/NXConnectForNX500.git
cd NXConnectForNX500/NXConnect

# 全部单元测试（213 项：:core 16+163, :app 25, :desktop 9）
./gradlew :core:testDebugUnitTest :core:jvmTest :app:testDebugUnitTest :desktop:test

# 构建 Android Debug APK
./gradlew :app:assembleDebug

# 构建跨平台桌面便携包（Windows / Linux / macOS）
./gradlew :desktop:packagePortable

# 桌面端原生安装包（macOS / Linux）
./gradlew :desktop:packageDmg   # macOS
./gradlew :desktop:packageDeb   # Linux
```

签名密钥不进仓库；无 `keystore.properties` 时自动回退 debug 签名。自定义签名见 `tools/make-keystore.ps1`。

### 2. iOS（macOS + Xcode 15+/26 + XcodeGen）

```bash
cd NXConnectForNX500/iosApp
brew install xcodegen   # 或从 XcodeGen Releases 下载预编译包
xcodegen generate --spec project.yml
xcodebuild -project NXConnect.xcodeproj -scheme NXConnect -configuration Release \
  -sdk iphoneos -destination 'generic/platform=iOS' -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" CODE_SIGN_ENTITLEMENTS="" \
  ONLY_ACTIVE_ARCH=NO ARCHS=arm64 build
```

无 Mac 环境可触发 `.github/workflows/ios-unsigned-ipa.yml` 云端打包。

### 3. 离线模拟验证（无需真相机）

```bash
python tools/mock_camera.py                # 双端口模拟相机（支持 --model NX300）
python tools/verify_mock_camera.py         # 协议一致性自检
python tools/verify_nv12.py                # NV12 解码校验
python tools/verify_mock_osd.py            # 多机型 OSD 帧头/增量校验
```

---

## 已知硬件限制

| 限制 | 说明 |
|---|---|
| 电量百分比 | 硬件未暴露精确百分比（仅显示 `Lv` 档位） |
| 镜头信息 | MCB 总线被相机自身进程占用 |
| 参数直写 | `setvar` 仅写影子变量不被曝光引擎消费，改参仍依赖 OSD 镜像 + 按键/触控注入 |
| 取景分辨率 | 由机身决定（NX1/NX500 `720×480`，NX300 `800×480`） |
| 相机吞吐 | 单核机身 HTTP 约 4.5–5 req/s，同时开实时取景与 OSD 镜像会共享带宽 |

---

## 文档索引

| 文档 | 内容 |
|---|---|
| [docs/protocol.md](docs/protocol.md) | 协议契约全文（端口、UDP 发现、NV12、快门时序、CGI 约束） |
| [docs/multiplatform-kmp-plan.md](docs/multiplatform-kmp-plan.md) | KMP 多平台架构设计与演进说明 |
| [docs/osd-mirror.md](docs/osd-mirror.md) · [docs/osd-measurements.md](docs/osd-measurements.md) | 相机屏幕镜像协议与真机实测记录 |
| [docs/capdtm-reference.md](docs/capdtm-reference.md) | 129 个 `usrlist` / 66 个 `varlist` 参数表与实测边界 |
| [docs/model-compatibility.md](docs/model-compatibility.md) | NX500 / NX1 / NX300 机型差异考证 |
| [camera-daemon/](camera-daemon/) · [reframe-companion/](reframe-companion/) | v2 守护进程源码补丁与 Reframe 极简伴侣包 |
| [iosApp/README.md](iosApp/README.md) | iOS 侧载与排查指南 |
| [CHANGELOG.md](CHANGELOG.md) · [CONTRIBUTING.md](CONTRIBUTING.md) | 版本历史与贡献指南 |

---

## 许可证与免责声明

本项目采用 **MIT + NO CLAUDE License（`MITNC-1.0` / `LicenseRef-MITNC-1.0`）**，详见 [LICENSE](LICENSE) 与 [CLAUDE.md](CLAUDE.md)。

关联或交互的上游相机端项目（`nx-remote-controller-mod`、`Metol`、`nx500-reframe`）及其衍生补丁（[camera-daemon/](camera-daemon/)）遵循其原许可证（AGPL-3.0），详见 [NOTICE](NOTICE)。

本项目与 **Samsung Electronics** 无任何关联。"Samsung"、"NX500" 等名称归其各自所有者所有。程序按"有用"目的分发，不提供任何担保，请自行评估刷机与使用风险。
