# 更新日志

> 从 0.16.0 起按版本倒序追加；文件末尾是 0.9.0 → 0.15.0 的早期汇总。

---

## 2.0.0

### 重大里程碑：五端全平台齐发（Android / iOS / Windows / Linux / macOS）

- **KMP `:core` 共享核心架构**：将协议、发现、LUT 17³ 编解码、OSD 校验、NV12 解码、快门音预设、Reframe 8181 客户端等纯逻辑抽离为 Kotlin Multiplatform `:core` 模块，Android 与桌面端共用同一套经过严格单测的核心层。
- **全新三端统一品牌图标**：2048px 超采样重绘银黑微单机身 + 陶土橙快门圈/指示点 + 青/琥珀双层镀膜 6 叶光圈镜头，去除旧版暗蓝方底与第三方字样，同步覆盖 Android 自适应/单色主题图标、iOS 1024×1024 RGB `AppIcon`、Windows `.ico`、macOS `.icns` 与 Linux `.png`。

### Android：5 板块底部导航与现代视觉焕新

- 告别旧版首页堆叠，重构为与 iOS / Windows 架构一致的 **5 板块底部导航**（`连接` / `相册` / `取景` / `边拍边传` / `工具`）：
  - `连接`：精简为标题、内联状态卡、发现/连接卡、机身信息与折叠帮助。
  - `相册`：直拉相机 DCIM 目录列表，点选直进对应照片网格（`EXTRA_FOLDER`）。
  - `取景`：显示机型/分辨率/能力标签，提供对焦 / 快门 / 静音快门快捷按钮与全屏遥控入口。
  - `边拍边传`：完整内联仪表盘（状态灯、进度条、分段筛选、3 列统计与最近文件）。
  - `工具`：汇集 LUT 工坊、自定义快门声、离线多帧降噪与外观切换（`跟随系统 / 浅色 / 深色`）。
- 修复首屏昼夜切换颜色残留与弹窗闪烁问题（`TintUtil` 改传 Activity `context`，主题切换 `post` 执行，并保留当前所在 Tab）。
- 全二级页面统一暖白 `#F6F6F4` / 哑光黑 `#0E0E10` + 细描边圆角卡片体系，修复 LUT `activeBadge` 与降噪 `previewBadge` 对比度问题。

### iOS（原生 SwiftUI，免 SSH / 支持免费 Apple ID 侧载）

- **全套 v1.2 功能补齐**：
  - 实时取景改用原生 **`NWConnection` TCP 直连**（`TCP_NODELAY`、锁定 Wi-Fi、绕开 `URLSession` multipart 缓冲），实机秒连流畅出画面。
  - 新增 **OSD 相机屏幕镜像叠层**（RFC 1950 + Adler-32 校验解压、严格 120 哈希、纯黑透明）、**点击触控注入**、**B 门长曝光计时器**（强制先松 `S2` 再松 `S1`）与 **44/43 键完整遥控面板**。
  - 新增 **LUT 工作室**（17³ CrCbY 实时预览、内置样图 / 相册图 / 相机缩略图、0–100% 滑条对比、48 条 LRU 缓存、`.cube` 17³/33³/65³ 编译上传、收藏/排序/回收站）。
  - 升级 **相册多选批量下载**（目录统计、长按多选、悬浮进度条）与 **边拍边传**（1024px 最新照片低内存预览 + 120 条传输日志）。
  - 新增 **离线多帧高感降噪（Stack）**（流式控内存防 Jetsam、SAD 对齐、抗鬼影融合、保留 EXIF/GPS）。
- 修复 iOS 26 全面屏上下黑边问题（改用自适应日夜 `LaunchScreen.storyboard` 与移除 XcodeGen `info:` 覆盖块），`en` ↔ `zh-Hans` **272 / 272 键 100% 对齐**。

### 桌面端（Windows / Linux / macOS — Compose Multiplatform Desktop）

- **内存占用大幅优化**：G1GC 周期回收参数、相册 96 张 LRU 缩略图上限、`ImageIO` `sourceSubsampling` 大图下采样及 Skia `Image` 显式释放（空载 WS **542.8 MB → 251.6 MB**，Private **817.9 MB → 353.4 MB**）。
- 完整支持 **Windows / Linux / macOS** 三端：自动适配系统深色模式、文件管理器定位（Explorer / Finder / xdg-open）、防火墙提示、`.ico` / `.icns` / `.png` 图标。
- 新增 `.github/workflows/desktop-release.yml` CI 构建矩阵（`v*` 标签自动编译 Windows portable `.zip`、Linux `.tar.gz` + `.deb`、macOS `.dmg`）。

### 测试与构建

- **213 项单元测试全绿**（`:core:testDebugUnitTest` 16、`:core:jvmTest` 163、`:app:testDebugUnitTest` 25、`:desktop:test` 9），`:app:lintVitalRelease` 0 致命错误。

---

## 1.2.0

### 新增：四态固件自动识别与纯 Reframe 8181 无线相簿直连

- **四态 `FirmwareProfile` 自动识别**：根据 `/api/v1/caps` 与端口探测自动区分 **纯 Metol**、**Reframe + Metol**、**Reframe + 极简伴侣包**、**纯 Reframe（8181）** 四种机身环境，按需开放/隐藏对应功能入口，并在 `Reframe + Metol` 共存时显示 LUT 冲突提醒条。
- **纯 Reframe 8181 直连**：未安装伴侣包/Metol 时自动探测 8181 端口（`/api/v1/camera/hello`、`/api/v1/camera/info`，自动排除 `service:"rvf"` 模式并优先读 `fw_ver`），支持分页相簿列表、缩略图（含 `.SRW` `204` 降级）与 `%20` 编码原图下载，保留相册浏览与离线高感降噪能力。
- **极简 Reframe 伴侣包（`reframe-companion/`）**：新增独立安装/卸载/打包脚本与 `NX500-Reframe-Companion-v1.2.0.zip`（POSIX `/` 路径、原子替换防 `ETXTBSY`、SSH 安全卸载），在不改动 Reframe 原生菜单/LUT/2.5K 的前提下补齐 `dropbear` + v2 守护进程 + 直方图 + 有声电子快门。

### 新增：自定义快门声（`ShutterSoundActivity`）

- 内置 **5 款纯程序化合成 16-bit 44.1 kHz PCM WAV** 音效（经典单反、旁轴镜间、现代微单、扫街轻柔、胶片过片），支持导入本地 `.ogg/.wav`（魔数校验 + 512 KB 上限流式读取）、手机端异步试听、一键下发至相机、机身试响、有声电子快门开关与一键恢复原厂。
- 走 **v2 HTTP `/api/v1/sound/*` 优先 + SSH `execBytes` 回退**双通道，与 Metol 2.0 及 Reframe 伴侣包完全互通。

### 焕新：纯中性日夜主题与外观切换

- 彻底去除旧版深蓝底色偏色，重绘为 **日间暖白（`#F6F6F4`）+ 暖铜橙** 与 **夜间哑光炭黑（`#0E0E10`）** 中性 `Theme.Material3.DayNight.NoActionBar` 配色，并通过 WCAG AA ≥ 4.5:1 对比度校准；顶栏新增「跟随系统 / 日间 / 夜间」外观切换胶囊，状态栏与导航栏图标随主题自动反色。

### 相机端 v2 守护进程与可靠性加固

- `/api/v1/caps` 新增 `env`、`reframe`、`metol`、`companion`、`shutter_sound`、`hist` 字段；新增 `/api/v1/sound/{state,upload,reset,test,enable,disable}`（POST 405、512 KB 413、非法格式 415、精确 `argv[0]` basename 进程匹配、`EINTR` 重试 + `fsync`/`close` 原子写盘）。
- 合入 `hwclock -w` 状态返回（`rtc_synced`）、`nx_events.c` `inotify_event` 边界检查与 `build-v2.ps1` UTF-8 LF 补丁生成；内置 ELF 更新至 `187,928 B`（MD5 `35bfdd2e0c533ff41947a055d5ccddd3`，`R_ARM_COPY = 0`）。
- 单元测试扩展至 **22 套件 / 204 项测试全绿**（新增 `FirmwareAndSoundTest` 与 14 项 `Reframe8181AndSoundHttpTest`）。

---

## 1.1.0

### 新增：离线多帧高感降噪（28MP 手机端无损堆栈）

针对 NX500 高 ISO 夜景/暗光连拍场景，新增纯离线手机端线性光多帧降噪工作流（首页「高感降噪」入口）：

- **28MP 全分辨率流式对齐与合成**：基于 `BitmapRegionDecoder` 分块流式处理（严控内存峰值），支持 2–16 张连拍照片自动选最锐利参考帧（下采样 Tenengrad 梯度评估，避免高感噪点误判）、金字塔平移对齐、Huber/MAD 鲁棒加权平均与自动踢除抖动废片。
- **对比与无损导出**：内置锁定缩放 A/B 对比视图（按住查看参考原图），支持保留 EXIF 元数据导出至相册；适配小米 HyperOS 相册选择器（`PickMultipleVisualMedia` + 本地缓存暂存）。

### 新增：SSE 实时自动传图与全局悬浮进度球

- **v2 守护进程文件系统事件流（`GET /api/v1/fs/events`）**：相机端 `nx_ext.c` 新增基于 `inotify` 的 SSE 推送接口，并调优 `SO_SNDBUF` 与 `TCP_NODELAY`，降低高速连拍后的传图延迟。
- **全局悬浮传图进度球与通知修复**：新增 `AutoTransferService` 与可拖拽全局悬浮进度球（`TransferOverlay`），边拍边传实时可见进度；修复前台下载通知栏仅按张数跳变的问题，改为精确字节级进度更新。

---

## 1.0.0

- 推出自研 v2 相机守护进程（`nx-remote-controller-mod-v2`）：20fps MJPEG 实时取景、RAW/SRW 预览支持与一键安装/更新相机端脚本。

---

## 0.19.0

### 新增：Metol LUT 滤镜库与实时预览（一期）

对标 LUMIX Lab，打通相机端 Metol `lut.sh` 与 17³ CrCbY 原生 3D LUT 编解码：

- **手机端 LUT 实时预览舞台**：通过 SSH 快速拉取相机 19.7 KB `.bin` 表并本地缓存，按 Metol 同款 BT.601 Full-Range CrCbY 三线性插值引擎渲染到内置色彩样张或手机相册任意照片上；支持**按住对比原图**与 **0–100% 强度滑杆实时预览**。
- **完整相机 LUT 管理**：支持标准域 / 收藏 / V-Log 域筛选、实时搜索、星标收藏、置顶/上下排序、安全移至 `_trash/` 与回收站一键恢复，以及一键应用到相机（支持单表强度自动导出 A17 基准）与还原原厂。
- **手机导入 `.cube` 到相机**：选择本地标准 `.cube`（17³/33³/65³）或 `.bin`，即刻预览效果并在本地编译为 19,712 B 原生槽表，按 Metol 规范（≤12 ASCII 字符、`.tmp` + `sync` 原子写入并清理 NXUI 缓存）推送至相机。

### 优化：实时取景管线大幅提速

- 重写 `Nv12Decoder`：高画质改用无分支 2×2 块循环，低画质新增 `decodeFast` 直接输出原生半分辨率（360×240）交给 GPU 双线性放大，减少 75% CPU 计算与像素拷贝量。
- `NxHttp.getBytesInto` + `LiveViewView` 改为**双线程零分配流水线 + 双缓冲 Bitmap**（网络拉帧与后台解码完全并行，消除每帧 ~1.1 MB 临时内存分配与主线程 `setPixels` 阻塞，解除正常取景 40ms 人为限速，进入遥控页自动开流）。

### 焕新：Material Design 3 界面与文案精简

- 升级深色暗房 M3 调色板与卡片描边层级；首页重构为仪表盘功能卡片（相册 / 遥控 / LUT），连接后精简信息展示并隐藏底部冗余说明。
- 遥控页大幅增大取景器比例、收起默认按键面板、精简悬浮胶囊状态，并移除底部教学长段、OSD 内部推测调试文案及标题栏版本号等噪音信息。

---

## 0.18.1

### 新增：完整英文默认界面 + 中文适配（i18n）与 Android 13+ 应用内语言支持

响应国际用户反馈（非中文系统打开 App 仍显示中文），重构全应用多语言资源结构：

- **默认英文（`res/values/strings.xml`）+ 简体中文（`res/values-zh/strings.xml`）**：非中文 Android 设备默认显示完整英文界面，中文系统继续自动显示中文。
- **Android 13+ Per-App Language**：新增 `res/xml/locales_config.xml` 并在 `AndroidManifest.xml` 声明 `android:localeConfig`，支持在系统「应用语言」中单独切换英文 / 中文。
- **全页面本地化**：新增 UI 层本地化桥接 `UiLabels.kt`（保持 `net/`、`data/`、`remote/` 纯 JVM 可测试），覆盖首页、相机概览、发现进度、遥控与 B 门、按键面板、屏幕镜像状态、相册、大图查看器及前台下载通知栏。
- 新增 `StringResourcesSyncTest` 单元测试，强制校验中英文字符串键集合 1:1 一致且默认英文资源不含残留中文字符，单元测试 155 → **157**。

---

## 0.18.0

### 新增：SSH 22 优先 + Telnet 23 自动回退

响应 **Metol**（原 NX-WA / NX-KS 后期版，2026-11-02 起退役 Telnet 23 与 FTP 21、改用 Dropbear SSH 22）的协议变化，相机 shell 通道改为双协议自动适配：

- 新增统一抽象 `NxShellSession` 与 `NxSsh` 客户端（基于 `mwiede/jsch` + `bcprov-jdk18on`），原生支持 Dropbear 的 **Ed25519 主机密钥**与 **`-B` 空密码登录**（兼容 Android 7.0 / API 24+），通过 SSH `exec` 通道执行命令。
- 重构 `NxShell.openSession` / `NxShell.run` / `NxCapdtm` / `NxCapdtmReader`：**优先连接 SSH（22 端口），失败自动回退 Telnet（23 端口）**，同时消除 `NxShell` 与 `NxTelnet` 之间重复的 Telnet 读取逻辑。
- 为 SSH 与 Telnet 统一注入 `NetworkBinder` 绑定网络的 `SocketFactory`，确保相机热点无外网时不误走蜂窝网络。
- 更新首页引导文案（区分 Metol「远程控制 ☑」+ SSH 22 与经典 NX-KS / Telnet 23）、`README.md` 与 `docs/protocol.md`。
- 新增 `NxShellTransportTest` 端到端单元测试（基于本地嵌入式 Ed25519 SSH 服务器与模拟 Telnet 服务器），单元测试 147 → **155**；并在真实 NX500（Metol `v1.15.12` / Dropbear `2024.86`）实机验证 SSH 22 通过。

### 优化：界面交互与文案打磨

- 主界面折叠「高级端口设置」，仅在非默认端口或手动展开时显示；支持在 IP 输入框按键盘「完成」直接连接。
- 主界面「怎么连上相机」在连接后自动收起并支持点击展开/收起；信息卡片展示命中的「控制通道（SSH 22 / Telnet 23）」，无附加说明时隐藏底部空分隔线。
- 遥控页修复按键面板按钮默认文案与初始展开状态相反的问题，将「相机屏幕镜像」开关放进独立卡片，并精简取景叠加状态栏（去掉开发者调试计时）。
- 精简 `remote_hint` 与遥控提示文案，去掉过时的开发者排障口径。

---

## 0.17.0

### 新增：通过 telnet 直读拍摄参数

相机端有个调试 shell（`st` 命令集），可以**直接读出**当前拍摄参数。
主界面现在会显示真实的 ISO、白平衡、测光、驱动、画质、对焦模式、曝光模式 ——
这些是相机给出的**原始枚举值**（`ISO_100` / `WB_AUTO` …），不需要任何换算，
比"镜像相机屏幕自己看"可靠得多。

- 新增 `NxTelnet`：最小 telnet 客户端（IAC 协商过滤、提示符匹配、NUL 剔除）。
- 新增 `NxCapdtm` / `NxCapdtmReader` / `CapdtmLabels`：`st cap capdtm` 封装与中文标签。
- **可选能力**：原厂固件没有 telnet，只有装了相机端组件才有。
  拿不到时静默跳过，界面上不会出现错误提示。
- 单元测试 132 → **147**。

### 一处重要澄清：`capdtm` 参数一直都能读

此前文档里写着"`capdtm` 只能读到 1 个参数，无法读写曝光参数，只能靠屏幕镜像"。
**这个结论是错的**：`usrlist` 里参数叫 `USERDATA_ISO`，但 `getusr` 只认
**去掉 `USERDATA_` 前缀的短名**（`ISO`）。带前缀返回 `Invalid argument[2]`，
看起来就像参数不存在。我们当初探的全是带前缀的名字，于是误判了很久。

实测 `usrlist` 有 **129 个参数**、`varlist` 有 **66 个变量**
（含 `VARIABLE_AV` / `TV` / `SV` / `EVC` / `BULBTIME` / `S2PUSHED`）。
完整表与实测记录见 [docs/capdtm-reference.md](docs/capdtm-reference.md)。

### 未做：直接读写曝光三要素

`setvar` 能改并回读，但**只改了影子变量**：写越界值 `0x7FFF` 也能原样读回、
相机不做范围校验 —— 曝光引擎没有消费它。

`getvar` 读出来的 `AV/TV/SV/EVC` 同样不可信。三组对照实验（S 档 f/22、M 档 f/8、
以及取景流活跃时）读数**逐字节相同**；`varlist` 里 61 个变量在两种状态下也完全一致。
它们既不是用户设定值，也不是取景测光值，而是不会被更新的寄存器。

反过来 `getusr` 已被证实**跟得上真实状态**（模式 S→M、ISO 变化都准确反映），
所以界面只用它。

⚠️ **而且这条只读通路有个致命限制**（2026-10-22 查清）：`st cap` 只在**相机 app
关闭时**才有输出；app 正常运行（拍摄界面）时它 0.4 秒返回零输出、连 usage 都不打。
所以本版的 telnet 参数显示**实际只在相机 app 未运行时生效**，属于诊断性质。

光圈控制的研究结论：Wi-Fi 下没有 PTP/IP（15740 关闭），`0x1102` 是相机→镜头的
卡口协议、主机发不了；`st cap lens oper_iris` 受同一限制且是工厂调试命令。
**光圈/快门仍只能靠按键注入 + OSD 镜像**，详见
[docs/capdtm-reference.md](docs/capdtm-reference.md) 第 6、8、9 节。

---

## 0.16.0

### 按机型自适应（NX1 / NX300）

原来 OSD 帧尺寸、叠加比例、EV 键 keysym、可用模式键全都按 NX500 写死。
现在集中到一个「机型档案」（`net/CameraProfile.kt`），按 `/api/v1/camera/info`
的 `model` 字段选择：

| 机型 | OSD 帧 | 块数 | EV 键 | 自定义模式 | Wi-Fi 模式 |
|---|---|---|---|---|---|
| NX500（已实测） | 720×480 | 108 | `XF86Reload` | 有 | 无 |
| NX1（未验证） | 720×480 | 108 | `XF86WWW` | 有 | 无 |
| NX300（未验证） | 800×480 | 120 | `XF86Reload` | 无 | 有（`F3`） |
| 未知机型 | 720×480 | 108 | `XF86Reload` | 有 | 无 |

- **OSD 校验器改为以响应帧头为准**：不再要求帧尺寸等于 720×480，改为
  「块尺寸必须是协议常量 80×40 + 帧尺寸能被块整除 + 块数 ≤ 120（服务端数组上限）」。
- **`hashs` 恒定发 120 组**（960 字符），不随机型变化 —— 服务端按请求体长度
  写入 `last_hashs[120]`，少发会让多出的块拿未初始化栈值比较（每次重发），
  多发会写越界（栈溢出）。120 是唯一安全值。
- **叠加比例按机型校验**：NX300 的 800×480 是 5:3，若仍按 3:2 判断会直接禁用叠加。

### 验证工具

- `tools/mock_camera.py` 新增 **OSD 端点**（`POST /api/v1/osd/get`），并按
  `--model` 产生 720×480/108 块或 800×480/120 块。
- `tools/verify_mock_osd.py`：无需相机验证三种机型的帧头、块数、长度公式与增量行为
  （27 项检查）。
- 单元测试 110 → **132**。

### 说明

NX1 / NX300 的规格来自上游 `nx-remote-controller-mod` 的源码与官方发布包考证
（两个发布包里的守护进程二进制**字节完全相同**，机型只在运行时判断），
**尚未在本项目里真机验证**。考证过程见
[docs/model-compatibility.md](docs/model-compatibility.md)。

---

## 0.9.0 → 0.15.0（早期汇总）

## 新增功能

**遥控按键面板（30 个键，可展开）**
分三组：曝光参数（ISO / 白平衡 / 测光 / 对焦模式 / 对焦触发 / 景深预览）、
导航与转盘（方向键 / OK / MENU / Fn / 播放 / 删除 / 主副转盘 / 滚轮 / 录制）、
拍摄模式与驱动（P/A/S/M / 智能 / 场景 / SAS / 自定义 1-2 / 单张 / 连拍 / 高速连拍 / 定时 / 包围）。

**「相机屏幕」镜像**
把相机自己的屏幕投到手机上，**可以直接操作相机菜单改曝光参数**，
并同时显示取景画面 —— 构图与参数面板一起看得到。

**空状态插图**
相册没有照片时显示插图与提示，不再是一行灰字。

**「曝光补偿」与「AE 锁定」改为按住生效**
用 keydown/keyup 实现，配合转盘调节才和机身手感一致（单击会立刻松开，转盘无效）。

**B 门时可选自动关相机屏幕**，省电并避免漏光。

**遥控期间手机屏幕常亮**，长曝光时能盯着计时。

---

## 修复

| 问题 | 说明 |
|---|---|
| **取景高清画质偏慢** | `HttpURLConnection` 默认缓冲约 8 KB，518 KB 的一帧要读 63 次。改成 64 KB 分块，实测网络耗时从 **288 ms 降到约 199 ms** |
| **遥控页按键全部发灰、像被禁用** | Material 3 填充按钮的默认文字色是半透明灰，直接用在"深色底 + 仅描边"的按钮上观感就是禁用。改为显式状态列表（正常亮色 / 按下变暗 / 禁用才灰） |
| **顶部三个切换按钮高矮不一** | 长文字折成两行把行撑高。改为定高 + 强制单行 + 省略号 |
| **顶栏被手机状态栏挡住** | 四个页面（连接 / 相册 / 遥控 / 看图）统一改为由根布局消费系统 inset，不再依赖各个视图自己解释 padding |
| **状态卡片三行文字被裁切** | 背景圆角是 100 dp，三行高度约 48 dp 时两侧被挤成尖角并切字。改为 10 dp |
| **叠加模式下帧率偏低**（2.5 → 4.1 fps） | 解除了 400 ms 的请求间隔限制（实测证明该限制没有依据） |

---

## 说明

- **实时取景与相机屏幕镜像可以同时开**，但两路流共用相机的处理能力。
  相机端 HTTP 的吞吐上限实测约 **4.5~5 fps**，所以两者同开时各自的更新率会相应降低。
- **镜像是"读屏幕"而不是"读参数"**：相机端不提供读取曝光参数的接口（实测无
  `vconf`、无参数查询端点、`capdtm` 只能读 1 个参数），
  所以当前 ISO / 快门 / 光圈等数值**只能通过「相机屏幕」看到**，无法在 App 内独立显示。
- 相机屏幕的变化帧需要整屏重绘，**一次约 0.7 秒**，这是相机端的物理上限。
