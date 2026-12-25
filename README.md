# NXConnectForNX500

**把三星 NX500 相机连上 Android / iOS / Windows / Linux / macOS** —— 浏览 SD 卡、下载照片与 RAW、低延迟实时取景、
遥控快门与 B 门长曝光、**镜像相机屏幕并触控操作相机菜单**、Metol LUT 工作室、自定义快门声与离线多帧高感降噪。

> **跨平台支持一览（v2.0.0）**
> - **Android**（7.0+，API 24+）：5 板块底部导航（连接 / 相册 / 取景 / 边拍边传 / 工具），支持 SSH 22 → Telnet 23、一键升级 v2 守护进程。
> - **iOS**（16.0+）：原生 SwiftUI（纯 HTTP 免 SSH，支持 AltStore / Sideloadly 免费 Apple ID 侧载），`NWConnection` 原生 TCP 实时取景，含 OSD、B 门、`.cube` LUT 预览与离线多帧降噪。
> - **Windows / Linux / macOS**：基于 Compose Multiplatform Desktop（JVM 21）与共享 KMP `:core`，支持多网卡探测、联机热文件夹、实时 LUT 工坊、OSD 触控与 28MP 多帧降噪。

> **机型兼容性**
> NX1 的底层与 NX500 基本一致，因此应该也可直接使用本项目。
> NX300、NX3000 等机型尚未适配；若刷入了支持 Telnet 的固件也可尝试，但无法保证体验。
>
> **v0.16.0 起会按机型自适应**：OSD 帧尺寸（NX1/NX500 是 720×480，NX300 是 800×480）、
> 曝光补偿键的 keysym（NX1 用 `XF86WWW`，其余 `XF86Reload`）、
> 自定义模式与 Wi-Fi 模式键的可见性。
> 其中 **NX500 已真机实测**；NX1 / NX300 的规格来自上游源码与官方发布包考证，
> **尚未在本项目里真机验证**。遇到问题欢迎开 issue，附上机型、固件版本与诊断脚本输出，
> 详见 [docs/model-compatibility.md](docs/model-compatibility.md)。

[![build](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml/badge.svg)](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml)
![tests](https://img.shields.io/badge/tests-213%20passing-brightgreen)
![license](https://img.shields.io/badge/license-MITNC--1.0-blue)

---

## 它能做什么


| 功能 | 说明 |
|---|---|
| **四态机身自动识别 & Reframe 8181 直连** | 自动区分 **纯 Metol / Reframe + Metol / Reframe + 极简伴侣包 / 纯 Reframe（8181）**；纯 Reframe 无伴侣包也可直连 8181 浏览相册与下载原片 |
| **相册浏览与 RAW 预览** | 按目录浏览相机 SD 卡；搭配 v2 守护进程可**零解码直出 `.SRW` RAW 网格缩略图与 1616×1080 全屏高清预览**（零黑屏渐进加载 + 邻页预取） |
| **下载与边拍边传** | 原图与 RAW（SRW）原片下载（精确字节级进度）；v2 下支持 **`inotify` SSE 自动传图** 与可拖拽全局悬浮进度球 |
| **离线多帧高感降噪** | 首页「高感降噪」支持 2–16 张 28MP 连拍手机端分块流式对齐、去鬼影线性光堆栈降噪、锁定缩放 A/B 对比与 EXIF 保留导出 |
| **实时取景** | 搭配 v2 守护进程走 **NEON MJPEG 连续流（~20 fps 低延迟，HQ 720×480 / LQ 360×240）**；旧版固件自动回退双线程 NV12 |
| **Metol LUT 工作室** | 手机端实时预览相机内 3D LUT（按住对比原图、0–100% 强度滑块）、收藏/排序/回收站、导入本地 `.cube` 编译上传 |
| **自定义快门声** | 内置 5 款合成 16-bit 44.1 kHz WAV 音效，支持导入本地 `.ogg/.wav`（≤512 KB）、手机试听、机身试响、有声电子快门开关与恢复原厂 |
| **快门 / B 门长曝光** | 对焦 + 释放；B 门支持 App 内计时与关屏省电 |
| **相机屏幕镜像（OSD）** | **把相机自己的屏幕投到手机上并操作相机菜单**；v2 下支持 **26× zlib 压缩** |
| **一键升级相机端 v2 守护进程** | App 内置 188 KB v2 二进制，连接后可经 SSH **一键自动备份原版（`.bak.v1`）→ MD5 校验 → 原子部署 → 自检（失败自动回滚）**，随时支持一键还原原版 v1（源码与补丁见 [camera-daemon/](camera-daemon/)） |
| **日夜中性配色** | Material 3 DayNight 纯中性暖白 / 哑光炭黑主题，顶栏一键切换「跟随系统 / 日间 / 夜间」 |
| **遥控按键** | 30 个按键（P/A/S/M、ISO、白平衡、测光、转盘……），映射自相机机身实体键 |
| **自动同步时间** | 连接后静默同步相机时钟（v2 优先走 HTTP 毫秒同步并回传 `rtc_synced`，老版走 SSH 22 → Telnet 23 回退） |
| **直读拍摄参数** | 主界面显示真实 ISO、白平衡、测光、驱动、画质、对焦模式（需 SSH 22 / Telnet 23） |

程序主界面

<img width="720" height="1600" alt="9c5d055f5330453cb2bd976cd0345f5a" src="https://github.com/user-attachments/assets/95a7fc32-3962-42bb-aa9a-0211ee7d9cb2" />

照片传输界面

<img width="640" height="1422" alt="cb16500c54e44a722e53c5bb1fee3943_720" src="https://github.com/user-attachments/assets/fd726ee6-2b97-4e92-a25b-3babd89b1834" />

遥控界面

<img width="432" height="960" alt="72aac18b7df2a29cf74c9f265590edee" src="https://github.com/user-attachments/assets/c92d2ff0-d534-4072-b85a-758289b95c34" />

相机屏幕镜像（OSD）—— 这是**相机自己的屏幕**经 OSD 接口取回来的样子：

![相机菜单](docs/images/osd_menu.png)

左侧是分组标签，右侧是「照片尺寸 / 画质 / ISO / 自定义 ISO / OLED 颜色」。
App 把这张画面叠加在实时取景之上，于是你能一边看构图、一边用手机按键在相机菜单里改参数。

## ⚠️ 前提：相机端必须装第三方组件

**原厂 NX500 固件不提供本 App 需要的一切接口。** 你必须在相机上安装下列组件之一
（它们都包含同一个遥控服务）：

- [nx-remote-controller-mod](https://github.com/mewlips/nx-remote-controller-mod)
- [Metol](https://github.com/WApaperplane/metol)（原 NX-WA，基于 NX-KS 演进）或经典 NX-KS（https://github.com/ottokiksmaler/nx500_nx1_modding）

启用方式取决于所装组件：
- **Metol（2026-11 起）**：在相机主菜单勾选「远程控制 ☑」开启相册与遥控（80/8080 端口）；系统调试通道已从 Telnet（23）退役并改为开机自启 **Dropbear SSH（22 端口，空密码）**。
- **经典 NX-KS / nx-remote-controller-mod**：按相机 `MOBILE` 键或在菜单开启遥控 / Telnet（23 端口）并连上 Wi-Fi。

本 App 会自动尝试 **SSH 22 优先 → Telnet 23 回退**，新老版本无需手动切换。

**本仓库不包含、也不分发这些组件**，请自行从上游获取。
它们与本项目无隶属关系，各自以自己的许可证发布（详见 [NOTICE](NOTICE)）。

> ⚠️ 给相机写入第三方组件**可能使保修失效，并存在损坏设备的风险**。请自行评估。
> 本项目与三星无关联，未获其授权。

---

## 安装

1. 从 [Releases](https://github.com/Katsiy/NXConnectForNX500/releases) 下载 APK
2. 手机上允许"安装未知来源应用"，安装
3. 相机开热点 → 手机连上该热点 → 打开 App → 点"连接"

要求 **Android 7.0 (API 24) 及以上**。

**首次连接**：App 会自动搜索相机（UDP 广播 + 全段扫描兜底）。
搜不到可以手动填 IP。

---

## 已知限制（都是相机硬件的限制，不是"没做"）

这几条在开发过程中逐一实测确认过：

| 限制 | 原因 |
|---|---|
| **拿不到电量百分比** | 硬件不提供。`st bat get_soc` 返回 `ret=-1`，sysfs 只有一个无意义的 `capacity=1330` |
| **拿不到镜头信息** | MCB 总线被相机自身 App 占用，`st cap lens` 报 `Cann't execute capture command over MCB!` |
| **改参数仍靠屏幕镜像 + 按键注入** | 相机端有 `setvar` 接口，但实测它只写影子变量（给 TV 写 `0x7FFF` 也能原样回读、相机不做任何范围校验），曝光引擎并未消费，所以**还没有可用的直接写入通路** |
| **参数读写的真实情况** | ① `getusr`（ISO / 白平衡 / 测光 / 驱动 / 画质 / 对焦模式）**可读且准确**——之前的"只能读 1 个参数"是参数名多带了 `USERDATA_` 前缀导致的误判；② `getvar` 的 AV/TV/SV/EVC **不跟踪相机状态**，读数与屏幕不符；③ `setvar` 只改影子变量，相机不校验也不消费。详见 [docs/capdtm-reference.md](docs/capdtm-reference.md) |
| **取景分辨率固定**（NX1/NX500 720×480，NX300 800×480） | 相机只提供两档（`/liveview/get` 与 `/liveview/get_low`），没有第三档 |
| **相机端 HTTP 吞吐约 4.5~5 请求/秒** | 相机是单核，相机自身 App 常驻占 59% CPU。取景与屏幕镜像同时开时会分掉这个预算 |

**相机屏幕的"变化帧"需要整屏重绘，一次约 0.7 秒** —— 这是相机端的物理上限，
所以操作菜单时会有约半秒的延迟感，属正常现象。

---

## 从源码构建

```bash
git clone https://github.com/Katsiy/NXConnectForNX500.git
cd NXConnectForNX500/NXConnect

# 单元测试（204 个）
./gradlew :app:testDebugUnitTest

# 构建
./gradlew :app:assembleDebug
```

需要 **JDK 17+** 与 **Android SDK 35 / build-tools 35.0.0**。

**签名**：仓库不含签名密钥。没有 `keystore.properties` 时会自动回退到 debug 签名，
贡献者无需任何配置即可构建。想用自己的密钥：

```powershell
pwsh tools/make-keystore.ps1
```

---

## 没有相机时也能验证

`tools/` 下有离线工具，**不需要相机**：

```bash
# 模拟相机（双端口，含真实缩略图生成、快门后自动新增照片、OSD 屏幕镜像）
python tools/mock_camera.py

# 协议一致性自检
python tools/verify_mock_camera.py

# NV12 取景解码算法校验（Kotlin 实现 vs 标准 BT.601）
python tools/verify_nv12.py

# 多机型 OSD 校验：分别以 NX500 / NX1 / NX300 身份起 mock，
# 检查帧头尺寸、块数（108 / 120）、长度公式与增量行为
python tools/verify_mock_osd.py
```

> `mock_camera.py` 的 `--model` 参数会改变 OSD 与 `camera/info` 的机型相关字段，
> 可以用它在没有 NX1 / NX300 的情况下回归多机型适配：
> `python tools/mock_camera.py --model NX300`

`tools/camera/` 下是 **40 个真机诊断脚本**，需要相机在线。
它们假设相机端 telnet（23）与 FTP（21）可用 —— 那两个服务由相机端组件提供，不是原厂自带。

---

## 文档

| 文档 | 内容 |
|---|---|
| [docs/protocol.md](docs/protocol.md) | **协议契约全文** —— 端口架构、UDP 发现、NV12 两种布局、快门时序、CGI 约束。改协议层前必读 |
| [docs/osd-mirror.md](docs/osd-mirror.md) | 相机屏幕镜像的协议与实现要点 |
| [docs/osd-measurements.md](docs/osd-measurements.md) | OSD 的真机实测数据（含对照实验与结论修正过程） |
| [docs/feasibility-EFH.md](docs/feasibility-EFH.md) | 几个功能的可行性实测与结论（含做不了的） |
| [docs/capdtm-reference.md](docs/capdtm-reference.md) | 拍摄参数读写参考（129 个 `usrlist` / 66 个 `varlist` 参数表与实测边界） |
| [docs/model-compatibility.md](docs/model-compatibility.md) | 机型差异考证（NX500 / NX1 / NX300） |
| [docs/camera-side-input-failure.md](docs/camera-side-input-failure.md) | 历史排障记录（主结论已修正：按键注入实测可用，含快门时序验证） |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 参与开发前请读 |

---

## 这个项目怎么来的

NX500 的遥控协议资料散落在各处，且大多已过时或语焉不详。
本项目的做法是：**读上游开源实现的源码理解协议语义 → 在真机上逐项验证 →
把实测数字写进代码注释和单元测试**。

所以代码里会有很多看似"奇怪"的常量和解释它们来历的注释
（例如 OSD 的长度公式 `12 + N × 12808`）。那些都是实测值，
单元测试里也有对应的**数学自检**，请不要"顺手优化"掉。

---

## 许可证

**MIT + NO CLAUDE License（`MITNC-1.0` / `LicenseRef-MITNC-1.0`）**。详见 [LICENSE](LICENSE) 与 [CLAUDE.md](CLAUDE.md)。

> 第三方与上游组件说明：本仓库关联或交互的外部相机端项目（如 `nx-remote-controller-mod`、`Metol`、`nx500-reframe`）及其各自衍生代码（如 [camera-daemon/](camera-daemon/) 中面向 `nx-remote-controller-mod` 的补丁）仍遵循其上游原有的许可证（AGPL-3.0）。详见 [NOTICE](NOTICE)。

---

## 免责声明

本项目与 **Samsung Electronics** 无任何关联，未获其授权、赞助或认可。
"Samsung"、"NX500" 等名称是其各自所有者的商标，仅用于说明兼容性。

使用本项目需要给相机写入第三方组件，**这可能使保修失效，并存在损坏设备（变砖）
的风险**。作者不对任何设备损坏、数据丢失或其他损失负责。

本程序按"有用"的目的分发，但**不提供任何担保**，甚至不包含适销性或特定用途
适用性的默示担保。请自行评估风险。
