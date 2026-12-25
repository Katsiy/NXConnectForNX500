# NXConnect 多端架构与 KMP 迁移蓝图（Android / Windows / iOS）

> **基线版本**：`NXConnect` `v1.2.0`（`versionCode = 40`）｜**工具链**：Kotlin `2.0.21`、AGP `8.7.3`、Gradle `8.11.1`、Temurin JDK `21.0.12.1+1-LTS`（`C:\DsNX\_host\jdk`，目标字节码 JVM 17）
>
> **状态**：架构规划（仅调研与文档，未改动任何业务代码）｜**核心范围**：65 个主 `.kt` 文件、20 个测试 `.kt` 文件（22 个测试套件 / 204 项单测，0 失败 / 0 跳过）、camera-daemon v2（端口 80）与 Reframe Gallery（端口 8181）

---

## 1. 总体结论与多端架构图

### 核心结论

1. **三端共享 `:core`（KMP 单模块）完全可行，且无需推翻现有 Android `v1.2.0`**：现有 65 个主源文件中，**35 个已是纯 JVM（无 `android.*` / `androidx.*` / `R.*`）**，其中 **21 个**可直接或仅改 1–5 行标准库即可进入 `commonMain`；其余 **14 个**可通过 `jvmCommonMain` 中间源集一次编写、同时服务 Android 与 Windows Desktop，并在后续逐步抽离接口进 `commonMain`。
2. **统一 `NxHttpEngine` 接口是一石三鸟的架构支点**：同时解决 **Android 热点绑网卡**（`Network.openConnection`）、**Windows 双网卡源 IP 绑定**（`HttpURLConnection` 无法绑源 IP，可插拔 OkHttp + `BoundSocketFactory`）与 **iOS 无外网相机 Wi-Fi 隔离**（`URLSessionConfiguration.ephemeral` + `allowsCellularAccess = false`），并保留零分配 `ReusableBuffer` 取景快路径。
3. **Windows 桌面端走 Compose Multiplatform JVM（`1.7.3`）**：本机 JDK 21 已自带 `jdk.jpackage` / `jdk.jlink`，一期即可零额外依赖产出 **Portable ZIP**；MSI/EXE 需 WiX Toolset 3.11+（本机未装，建议在 GitHub Actions `windows-latest` 构建）。
4. **iOS 端走 KMP `NXCore.xcframework` + 原生 SwiftUI 壳（`iOS 16.0+`，AltStore / Sideloadly 侧载）**：经清点 camera-daemon v2 与 Reframe 8181 全量 HTTP 端点，**iOS 一期可 100% 免 SSH**，体积控制在 **~6–10 MB IPA**（对比 CMP iOS 的 35–60+ MB），兼顾 macOS 虚拟机编译速度与原生 120 Hz 缩放/相册体验。

### 多端架构图

```mermaid
flowchart TB
    subgraph CORE["core/（Kotlin Multiplatform 单模块）"]
        COMMON["commonMain\n模型 / MiniJson / Nv12Decoder / NxLutCodec\nNxOsd / PyramidAligner / BurstStacker\nNxCamera 协议层（Phase 4）"]
        JVMCOMMON["jvmCommonMain（JVM + Android 共享）\nNxHttp / NxShell / NxSsh(JSch) / NxTelnet\nInflater / Executors 并行调度"]
        ANDROID_M["androidMain\nAndroidHttpBinder / NetworkBinder\nWifiManager 组播锁辅助"]
        JVM_M["jvmMain\nDesktop 网络绑定与 UDP\n无头/空实现平台桥接"]
        IOS_M["iosMain（macOS CI 门控）\nplatform.zlib (libz.tbd) cinterop\n可选 Swift 注入 NxHttpEngine"]

        COMMON --> JVMCOMMON
        JVMCOMMON --> ANDROID_M
        JVMCOMMON --> JVM_M
        COMMON --> IOS_M
    end

    subgraph CLIENTS["客户端壳层"]
        APP[":app — Android v1.2.0\n保留现有 ViewBinding / Services / MediaStore\n30 个 Android 文件 + 3 个测试套件"]
        DESK[":desktop — Windows 10/11\nCompose Multiplatform 1.7.3 (Skia)\n多网卡定向广播 / 热文件夹联机 / .cube 拖拽\nPortable ZIP / MSI / EXE"]
        IOS["iosApp — iOS 16.0+ (SwiftUI)\nAltStore / Sideloadly 无签名 IPA\nURLSession + NWPathMonitor + PHPhotoLibrary\n100% 免 SSH 一期 MVP"]
    end

    ANDROID_M --> APP
    JVM_M --> DESK
    IOS_M -->|"NXCore.xcframework"| IOS

    subgraph CAM["相机侧协议面"]
        D80["Daemon v2 HTTP (:80)\nMJPEG / zlib-OSD / SSE / fs / lut / sound / time"]
        R8181["Reframe Gallery HTTP (:8181)\nhello / info / gallery / thumb / file"]
        SSH22["SSH (:22) / Telnet (:23)\n仅限升级/回滚、v1 兼容、capdtm 直读"]
    end

    APP --> D80
    APP --> R8181
    APP -.->|"按需"| SSH22
    DESK --> D80
    DESK --> R8181
    DESK -.->|"按需"| SSH22
    IOS --> D80
    IOS --> R8181
    IOS -.->|"Phase 2 可选 Citadel"| SSH22
```

---

## 2. `:core` KMP 拆分全景

### 2.1 主源文件三桶分类表（65 个 `.kt` 文件）

#### 桶 A：`commonMain` 就绪 — **21 个**（11 个零改动 + 10 个 1–5 行标准库微调）

| 子类 | 文件 | 行数 | 阻塞点 / 迁移改造 |
|---|---|---:|---|
| 零改动（11） | `data/CameraOverview.kt` | 74 | 无（仅 `kotlin.math.abs`） |
| 零改动 | `data/MiniJson.kt` | 239 | 无（零依赖 JSON 解析器） |
| 零改动 | `data/NxNetworkFacts.kt` | 50 | 无 |
| 零改动 | `media/Nv12Decoder.kt` | 252 | 无 |
| 零改动 | `net/CameraMode.kt` | 69 | 无 |
| 零改动 | `net/CameraProfile.kt` | 156 | 无 |
| 零改动 | `net/CapdtmLabels.kt` | 105 | 无 |
| 零改动 | `net/DaemonCaps.kt` | 79 | 无（依赖 `MiniJson`） |
| 零改动 | `net/FirmwareProfile.kt` | 37 | 无 |
| 零改动 | `remote/KeyMap.kt` | 197 | 无 |
| 零改动 | `stack/LinearColorLut.kt` | 74 | 无（`kotlin.math.pow` / `roundToInt`） |
| 微调（10） | `data/Models.kt` | 143 | L52–54 `"%.2f GB".format` 等 → 纯 Kotlin 字节格式化 |
| 微调 | `net/NxBeaconParser.kt` | 84 | L52 `String(raw, off, len, Charsets.UTF_8)` → `decodeToString` |
| 微调 | `net/ListingParser.kt` | 160 | L149 `java.net.URLDecoder.decode` → 纯 Kotlin `percentDecode` |
| 微调 | `net/NxOsd.kt` | 270 | L105 `System.arraycopy` → `.copyInto()`；L234/248 `ByteArrayOutputStream` → 预分配 `ByteArray` |
| 微调 | `net/NxOsdValidator.kt` | 191 | L14–15/105 `java.nio.ByteBuffer` / `ByteOrder.BIG_ENDIAN` → 位移读大端 `u16` |
| 微调 | `lut/NxLutCodec.kt` | 526 | L9–10/137 `BufferedReader(StringReader)` → `lineSequence()`；L312/317/364 `System.arraycopy` → `.copyInto()` |
| 微调 | `sound/ShutterSoundPresets.kt` | 243 | L9/210–241 `ByteArrayOutputStream` + `Charsets.US_ASCII` → 预分配 `ByteArray(44+n)` + `encodeToByteArray()`；L34 `synchronized(cache)` → `Mutex` 或无锁不可变缓存 |
| 微调 | `stack/PyramidAligner.kt` | 492 | L300–301 `Math.round(...)` → `kotlin.math.roundToInt()` |
| 微调 | `stack/StackModels.kt` | 211 | L156/177 `System.arraycopy` → `.copyInto()` |
| 微调 | `net/NxCapdtm.kt` | 210 | L14/46–91 `java.io.IOException` / `@Throws` → `NxException`；L69 `String.format("0x%0…x")` → `.toString(16).padStart(...)` |

#### 桶 B：`jvmCommonMain` / 需 `expect-actual` 或接口抽离 — **14 个**

> **设计要点**：使用 `jvmCommonMain` 作为 `androidMain` 与 `jvmMain` 的公共父源集，避免把 `HttpURLConnection` / `JSch` / `Executors` 在两处重复实现。

| 文件 | 行数 | 精确阻塞导入 / API | Phase 4 目标 |
|---|---:|---|---|
| `net/HttpBinder.kt` | 31 | `java.net.HttpURLConnection` | 留 `jvmCommonMain`，上层改注入 `NxHttpEngine` |
| `net/NxHttp.kt` | 435 | `java.io.{IOException, InputStream, ByteArrayOutputStream}`、`java.net.{HttpURLConnection, URL}`、`java.util.zip.Inflater` (L361)、`Charsets.UTF_8`、`Dispatchers.IO`；`NxException : IOException` (L22) | `ReusableBuffer` 移 `commonMain`；底层 HTTP + `inflateZlib` 走接口/`expect` |
| `net/MjpegStream.kt` | 191 | `java.io.{BufferedInputStream, ByteArrayOutputStream, EOFException, IOException, InputStream}`、`Dispatchers.IO`、依赖 `NxHttp`/`HttpBinder` | JPEG SOI/EOI 边界解析器可抽进 `commonMain` |
| `net/PhotoEventStream.kt` | 218 | `java.io.{BufferedReader, IOException, InputStream, InputStreamReader}`、`Charsets.UTF_8`、`@Synchronized` (L73/91)、`Dispatchers.IO`、依赖 `NxHttp` | SSE 行解析器与去重器可抽进 `commonMain` |
| `net/NxCamera.kt` | 906 | `@Volatile` (L75/80/84)、`Dispatchers.IO`、`Charsets.UTF_8`、`SimpleDateFormat`/`Date`/`Locale.US` (L254/523/695/772)、`URLEncoder` (L808)、`.format` (L801–803)、直调 `NxHttp`（含 `inflateZlib`）与 `NxShell.run` (L675) | 注入 `NxHttpEngine` + `NxShellExecutor` + `NxClock` + `percentEncode` + `inflateZlib` 后移入 `commonMain` |
| `net/NxCapdtmReader.kt` | 127 | `IOException`、`@Volatile` (L47)、`Dispatchers.IO`、依赖 `NxCapdtm`/`NxShell` | 随 `NxShell`/`NxException` 抽离后进 `commonMain` |
| `net/NxShellSession.kt` | 54 | `java.io.{Closeable, IOException}` | 改 Kotlin 2.0 `AutoCloseable` + `NxException` 后进 `commonMain` |
| `net/NxShell.kt` | 229 | `IOException`、`javax.net.SocketFactory`、`@Volatile`、`System.currentTimeMillis()`、`Dispatchers.IO`、`SimpleDateFormat`/`Date`/`Locale.US` (L169–170, L220–223)、直连 `NxSsh`/`NxTelnet` | 留 `jvmCommonMain`，暴露 `NxShellExecutor` |
| `net/NxSsh.kt` | 279 | `com.jcraft.jsch.*`、`java.io.*`、`java.net.{InetSocketAddress, Socket}`、`javax.net.SocketFactory`、`synchronized`、`@Volatile`、`System.currentTimeMillis()`、`Thread`、`Charsets.*` | 纯 `jvmCommonMain`（JSch + `bcprov-jdk18on`） |
| `net/NxTelnet.kt` | 254 | `java.io.{Closeable, IOException, InputStream, OutputStream}`、`java.net.{InetSocketAddress, Socket}`、`javax.net.SocketFactory`、`synchronized`、`@Volatile`、`System.currentTimeMillis()`、`Dispatchers.IO` | 纯 `jvmCommonMain`（老固件回退） |
| `net/NxDaemonUpdater.kt` | 303 | `IOException`、`java.security.MessageDigest` (MD5, L64)、`String.format("%02x")` (L67)、`Dispatchers.IO`、直开 `NxSsh` + `NxShell.socketFactoryProvider()` (L293–301) | `isValidElfBinary` / 版本解析可抽进 `commonMain`；传输与 MD5 走注入/`expect` |
| `lut/NxLutRepo.kt` | 518 | `IOException`、`java.net.URLEncoder` (L497)、`Dispatchers.IO`、`Charsets.UTF_8`、直调 `NxCamera`/`NxShell`/`NxSsh` | 传输抽象后主体移入 `commonMain` |
| `sound/NxSoundRepo.kt` | 286 | `Dispatchers.IO`、`Charsets.UTF_8`、直调 `NxCamera`/`NxShell`/`NxSsh` | 传输抽象后主体移入 `commonMain` |
| `stack/BurstStacker.kt` | 433 | 仅 `java.util.concurrent.{Callable, Executors}` (L14–15, L188/248/254) | 核心算法全纯 Kotlin，封装 10 行 `expect fun parallelFor` 后整体进 `commonMain` |

#### 桶 C：`androidMain` / `:app` 专用 — **30 个**

- **应用与崩溃（2）**：`NxApp.kt`、`CrashLog.kt`（`Application` / `Context` / `Log` / `Build` / `File` / `SimpleDateFormat` / `R` / `BuildConfig`）。
- **网络与发现（4）**：`net/AndroidHttpBinder.kt`、`net/NetworkBinder.kt`、`net/CameraDiscovery.kt`（依赖 `Context`/`NetworkCapabilities`/`R.string.*`/`synchronized`；*其中纯候选 IP 排序与 `parseInfo` L519 可拆进 `commonMain`*）、`net/NxUdpDiscovery.kt`（依赖 `WifiManager.MulticastLock` + `DatagramSocket`；*UDP 监听循环剥离 `WifiManager` 后可供 Desktop 复用*）。
- **音频 / 堆栈 / 传输（5）**：`sound/PhoneSoundPlayer.kt`（`MediaPlayer`）、`stack/AndroidBurstPipeline.kt`（`Bitmap*` / `ExifInterface` / `Uri`）、`transfer/AutoTransferService.kt`、`transfer/DownloadService.kt`、`transfer/MediaStoreWriter.kt`（`Service` / `Notification*` / `MediaStore`）。
- **UI 层（19）**：`Adapters.kt`、`EdgeToEdge.kt`、`GalleryActivity.kt`、`ImagePagerAdapter.kt`、`LiveViewView.kt`、`LutActivity.kt`、`LutSamplePhoto.kt`、`MainActivity.kt`、`OsdView.kt`、`RemoteActivity.kt`、`ShutterSoundActivity.kt`、`StackActivity.kt`、`ThemePrefs.kt`、`ThumbLoader.kt`、`TintUtil.kt`、`TransferOverlay.kt`、`UiLabels.kt`、`ViewerActivity.kt`、`ZoomImageView.kt`。

> **关键可见性注意点**
> - `NxLutRepo` 与 `NxSoundRepo` 直接调用了 `NxCamera.kt:124–134` 中声明为 `internal` 的 `httpGet` / `httpPost`。将 `data/`、`net/`（桶 A/B）、`lut/`、`sound/`、`media/`、`remote/`、`stack/` **全部保留在同一个 `:core` 模块内**，可无损保持 `internal` 可见性，避免扩大公开 API 面。
> - `ShutterSoundPresets.kt` 持有 `nameResId: Int, descResId: Int` 但**不导入 `R.`**（Android UI 传入资源 ID）；Desktop 与 iOS 按 `preset.id` 映射本地化文案即可。

---

### 2.2 测试套件迁移表（22 个套件 / 204 项测试 + `TestCamera.kt`）

| 目标位置 | 套件（测试数） | 备注 / 改动 |
|---|---|---|
| **`:core/src/commonTest`**<br>11 套件 / **134 项** | `CameraProfileTest` (16)、`CapdtmParsingTest` (15)、`Nv12DecoderTest` (16)、`CameraJsonParsingTest` (9)、`ListingParserTest` (12)、`NxBeaconParserTest` (7)、`FirmwareAndSoundTest` (4) | 零改动，`org.junit.*` → `kotlin.test.*`（`NxBeaconParserTest` 从 `DiscoveryTest.kt` 拆分） |
| **`:core/src/commonTest`**（微调） | `NxLutCodecTest` (8)、`NxOsdTest` (18)、`NxOsdValidatorTest` (23)、`BurstStackerTest` (6) | 分别替换 L29 `Locale.US` `.format`、`assertThrows`/`assertArrayEquals`、L258 `ByteArrayOutputStream`、L18/220 `java.util.Random` → `kotlin.random.Random` |
| **`:core/src/jvmTest`**<br>8 套件 / **59 项** + `TestCamera.kt` | `NxCameraProtocolTest` (15)、`StaticOnlyCameraTest` (5)、`NxDaemonUpdaterTest` (4)、`NxDaemonV2Test` (6)、`NxShellTransportTest` (8)、`PhotoEventStreamTest` (5)、`Reframe8181AndSoundHttpTest` (14)、`FakeServerDiagnosticTest` (2) | 依赖回环 `ServerSocket`、`TestCamera`、嵌入式 MINA `SshServer`、`Deflater`、`CountDownLatch`/`Executors`/`SimpleDateFormat`；*`PhotoEventStreamTest` 在 SSE 解析器抽离后可再升入 `commonTest`* |
| **`:app/src/test`**<br>3 套件 / **11 项** | `CameraDiscoveryTest` (5)、`DiscoveryAgainstFakeCameraTest` (4)、`StringResourcesSyncTest` (2) | 前两者在 `DiscoveryTest.kt` 中（纯候选 IP 逻辑抽离后可迁 `commonTest`）；`StringResourcesSyncTest` 校验 Android `values{,-zh}/strings.xml` 1:1 键同步（475/475 条），永远留 `:app` |

---

### 2.3 兼容现有工具链的目录与 Gradle / TOML 草案

保持 `settings.gradle.kts` 的 `RepositoriesMode.FAIL_ON_PROJECT_REPOS` 与**仅保留官方源**策略。在 AGP `8.7.3` 下，`:core` 必须使用稳定的 `com.android.library` + `androidTarget()`（不要用 AGP 8.8+ 才成熟的 alpha KMP-Android 插件）。

```text
NXConnect/
├── settings.gradle.kts        # include(":core", ":app", ":desktop")
├── build.gradle.kts           # 声明 kmp / android-library / compose-compiler / compose-mp (apply false)
├── gradle/libs.versions.toml
├── core/
│   ├── build.gradle.kts       # KMP: androidTarget(JVM 17) + jvm(17) + macOS 门控 iosArm64/iosSimulatorArm64
│   └── src/{commonMain,commonTest,jvmCommonMain,jvmMain,jvmTest,androidMain,iosMain}/
├── app/                       # 现有 Android ViewBinding（minSdk 24, compileSdk 35, versionName 1.2.0）
├── desktop/                   # Compose Multiplatform 1.7.3 (Windows 10/11, JDK 21)
│   └── src/main/{kotlin,resources}/  # 复用 app/src/main/assets/nx-remote-controller-daemon-v2 (187,928 B)
└── iosApp/                    # SwiftUI 壳（消费 NXCore.xcframework，macOS 虚拟机 / CI 构建）
```

```toml
# gradle/libs.versions.toml 增量草案（保留既有 kotlin=2.0.21, agp=8.7.3, coroutines=1.8.1）
[versions]
composeMultiplatform = "1.7.3"  # 匹配 Kotlin 2.0.x，要求 AGP >= 8.1.0

[libraries]
kotlinx-coroutines-core  = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-core", version.ref = "coroutines" }
kotlinx-coroutines-swing = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-swing", version.ref = "coroutines" }
# 可选（Windows 双网卡同网段冲突时按源 IP 绑 HTTP）：
okhttp = { group = "com.squareup.okhttp3", name = "okhttp", version = "4.12.0" }
# 可选（Windows 本地预览 .ogg）：
vorbisspi = { group = "com.googlecode.soundlibs", name = "vorbisspi", version = "1.0.3.3" }

[plugins]
android-library       = { id = "com.android.library", version.ref = "agp" }
kotlin-multiplatform  = { id = "org.jetbrains.kotlin.multiplatform", version.ref = "kotlin" }
kotlin-jvm            = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
compose-compiler      = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
compose-multiplatform = { id = "org.jetbrains.compose", version.ref = "composeMultiplatform" }
```

```kotlin
// core/build.gradle.kts 核心骨架
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
}

kotlin {
    jvm("desktop") {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    // Windows 宿主不注册 iOS target，避免本地构建失败；macOS / GitHub Actions 自动产出 XCFramework
    val isMac = System.getProperty("os.name").lowercase().contains("mac")
    if (isMac) {
        val xcf = XCFramework("NXCore")
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            target.binaries.framework {
                baseName = "NXCore"
                isStatic = true
                xcf.add(this)
            }
        }
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        val commonMain by getting {
            dependencies { api(libs.kotlinx.coroutines.core) }
        }
        val commonTest by getting {
            dependencies { implementation(kotlin("test")) }
        }
        val jvmCommonMain by creating {
            dependsOn(commonMain)
            dependencies {
                api(libs.jsch)
                api(libs.bcprov)
            }
        }
        named("desktopMain") { dependsOn(jvmCommonMain) }
        named("androidMain") { dependsOn(jvmCommonMain) }
        named("desktopTest") {
            dependencies {
                implementation(libs.junit)
                implementation(libs.sshd.core)
                implementation(libs.eddsa)
                implementation(libs.slf4j.nop)
            }
        }
    }
}

android {
    namespace = "com.nxwa.nxconnect.core"
    compileSdk = 35
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
```

### 2.4 依赖替换矩阵

| 能力域 | 现状（Android/JVM） | `:core` KMP 策略 | 关键说明 |
|---|---|---|---|
| **协程** | `kotlinx-coroutines-android:1.8.1` | `kotlinx-coroutines-core:1.8.1`（`:app` 保留 `-android`，`:desktop` 加 `-swing`） | 用注入 `ioDispatcher: CoroutineDispatcher` 取代硬编码 `Dispatchers.IO` |
| **HTTP 与网络绑定** | `HttpURLConnection` + `HttpBinder` | 统一抽象轻量 **`NxHttpEngine`** 接口（**优于**引入 Ktor Client） | 一举解三端绑定：Android `Network.openConnection` / Desktop `OkHttp + BoundSocketFactory` / iOS `URLSession(allowsCellularAccess=false)`；且完整保留 `ReusableBuffer` / `getBytesInto` 零分配取景快路径 |
| **zlib 解压** | `java.util.zip.Inflater` | `expect fun inflateZlib(ByteArray): ByteArray` | `jvmCommonMain` 用 `Inflater`；`iosMain` 用 K/N 内建 `platform.zlib`（Apple `libz.tbd`），零第三方依赖 |
| **URL 编解码** | `URLEncoder` / `URLDecoder` | `commonMain` 纯 Kotlin `percentEncode` / `percentDecode` | 顺带消除 `NxCamera.kt:808` 与 `NxLutRepo.kt:497` 的重复实现 |
| **时间与格式化** | `System.currentTimeMillis()`、`SimpleDateFormat`、`.format` | 轻量 `NxClock` 接口 + 纯 Kotlin 数字/十六进制格式化 | 仅 4 处时间戳格式化，无需为轻量需求额外引入 `kotlinx-datetime` |
| **MD5 校验** | `java.security.MessageDigest`（仅 `NxDaemonUpdater:64`） | ~50 行纯 Kotlin MD5（或 iOS `CommonCrypto`） | 仅用于守护进程 ELF 升级包校验 |
| **SSH / Telnet** | `jsch:2.28.8` + `bcprov-jdk18on:1.87` | 抽象可选 **`NxShellTransport`** 接口（默认 `null` / 不支持） | `jvmCommonMain` 提供 JSch/Telnet 实现；iOS 一期免 SSH（v2 HTTP 已全覆盖），二期可接 Swift Citadel |
| **并行降噪调度** | `java.util.concurrent.Executors` | `expect fun parallelFor(...)` | `jvmCommonMain` 走线程池；其他平台回退顺序执行或 `Dispatchers.Default` |
| **单元测试** | `junit:4.13.2` + `sshd-core` | `kotlin("test")` 跑 `commonTest`；`junit` + `sshd-core` 留 `jvmTest` | 每阶段保持 204 项测试全绿 |

---

## 3. Windows 桌面端方案（Compose Multiplatform `1.7.3`）

### 3.1 宿主环境核实

- `C:\DsNX\_host\jdk` 为 **Temurin OpenJDK `21.0.12.1+1-LTS`**（已含 `jdk.jpackage.jmod`、`jdk.jlink.jmod`、`java.prefs.jmod`、`java.desktop.jmod`、`java.net.http.jmod`、`jdk.crypto.mscapi.jmod`），`JAVA_HOME` 未全局配置，构建脚本需显式设置 `JAVA_HOME=C:\DsNX\_host\jdk`。
- `~/.gradle/caches` 目前 **无 Compose 制品**，且无 `~/.gradle/init.gradle.kts`，首次构建需连通官方源下载依赖。
- 本机 **未安装 WiX Toolset**（`candle.exe` / `light.exe` / `wix.exe`）。

### 3.2 平台适配映射表

| 子系统 | Android (`:app`) | `:core` 共享契约 | Windows Desktop 适配 (`:desktop`) |
|---|---|---|---|
| **多网卡发现与路由绑定** | `NetworkBinder`、`AndroidHttpBinder`、`NxUdpDiscovery`（`MulticastLock`） | `NxHttpEngine`、`HttpBinder`、`NxShell.socketFactoryProvider`、`NxBeaconParser` | 枚举 `NetworkInterface`（`isUp && !isLoopback && !isVirtual`），提供网卡下拉框（默认 Auto，优先无线/无网关口）。**UDP 5681**：绑 `InetSocketAddress(nicAddr, 5681)` 并向 `ifAddr.broadcast` 发**定向广播**（避免 `255.255.255.255` 被路由到有线口）。**SSH/Telnet**：注入 `BoundSocketFactory(nicAddr)`。**HTTP**：`HttpURLConnection` **无法绑定源 IP**，通过 `NxHttpEngine` 插拔 **OkHttp** `.socketFactory(BoundSocketFactory(nicAddr))`，解决双网卡同网段冲突。无需 `MulticastLock`，仅提示首次 Windows 防火墙放行 UDP 5681。 |
| **实时取景 / OSD / 快捷键** | `LiveViewView`、`OsdView`、触控按钮 | `MjpegStream`、`NxHttp.getBytesInto`、`inflateZlib`、`Nv12Decoder`、`NxOsd`、`KeyMap` | 复用 `IntArray` + Skia `org.jetbrains.skia.Bitmap` / `ImageBitmap`（避免逐帧 `BufferedImage` 分配）。MJPEG 用 Skia `Image.makeFromEncoded`（libjpeg-turbo）直解，轻松达 20+ fps；OSD 叠加在持久 `720×480`（NX300 为 `800×480`）RGBA 画布。**键盘映射**：`Space`→S2 快门、`Shift`/`F`→S1 对焦、`S`→静音快门、方向/`Enter`/`Esc`/`Del`/`Tab`/`[` `]`→拨盘菜单，滚轮调参数。 |
| **下载与热文件夹联机拍摄** | `DownloadService`、`AutoTransferService`、`MediaStoreWriter` | `PhotoEventStream`（SSE + 去重）、`NxCamera`（含 Reframe 8181 `%20` 编码） | 经 `NxHttp.download` 写入 `<name>.nxpart`，完成后 `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` 原子重命名——确保 **Lightroom / Capture One 监视文件夹**永不读入半张文件。支持按日期建子目录、`(relPath, size)` 去重、SSE 断线退避重连与 v1/8181 轮询回退。 |
| **LUT 拖拽导入与预览** | `LutActivity`、`LutSamplePhoto` | `NxLutCodec`、`NxLutRepo`、`FirmwareProfile.hasLutConflictWarning` | 在 Compose 窗口挂 AWT `DropTarget`（`DataFlavor.javaFileListFlavor`）支持拖拽 `.cube` / `.bin`（19,652 / 19,712 B），并配原生 `FileDialog` 回退。`Dispatchers.Default` 异步渲染前后对比预览（0–100% 强度滑块）；`REFRAME_METOL` 时弹出冲突警示。 |
| **快门音效试听** | `PhoneSoundPlayer`（`MediaPlayer`） | `NxSoundRepo`、`ShutterSoundPresets`（5 组 16-bit 44.1 kHz WAV） | WAV 预设与本地 `.wav` 走 `javax.sound.sampled.AudioSystem.getClip()`（重播/退出时释放旧 `Clip`）。**OGG 说明**：JDK 原生不支持 Vorbis `.ogg` 解码——可选引入 `vorbisspi`（~100 KB 纯 Java）实现本地试听，或明确提示“本地不可预览，但校验 `OggS` 魔数/≤512 KB 后可正常上传与相机端试听”。 |
| **28MP 多帧降噪** | `StackActivity`、`AndroidBurstPipeline`（`BitmapRegionDecoder` + `ExifInterface`） | `BurstStacker`、`PyramidAligner`、`LinearColorLut`、`StackModels` | 用纯 JVM `javax.imageio.ImageReader`：`sourceSubsampling` 做降采样亮度对齐、`sourceRegion` 做分条解码（解除 Android 内存墙，`stripHeight` 可升至 512–1024 px，并发线程 `2..16`）。输出进单张 `BufferedImage(TYPE_INT_RGB)`（28MP≈112 MB，配 `-Xmx2g`），用原始 JPEG APP1 段拼接无损保留 EXIF 方向/ISO/镜头信息，并提供 100% 分屏放大镜。 |
| **配置与 EN/ZH 单一真值** | `ThemePrefs`（`SharedPreferences`）、`res/values{,-zh}/strings.xml`（各 475 条） | 既有双语资源真值 | 存 `%APPDATA%\NXConnect\config.properties`（`java.util.Properties` + 原子写，比注册表更便携易查），包含主题（跟随系统读 `AppsUseLightTheme`）、语言、上次 IP、首选网卡、下载目录、窗口位置。构建期 Gradle 任务将 `values{,-zh}/strings.xml` 转为 `strings_{en,zh}.properties`，与 Android 保持单一真值。 |

### 3.3 Windows 打包与分发对比

| 产物 | Gradle 命令 | 额外前提 | 预计体积（Win x64） | 特点与建议 |
|---|---|---|---|---|
| **Portable ZIP**（一期推荐） | `:desktop:createDistributable` → `Compress-Archive` | **无**（本机 JDK 21 已自带 `jpackage`/`jlink`） | ~95–125 MB（解压 ~180–230 MB） | 免管理员权限、即解压即用、适合离线构建与 GitHub Release |
| **每用户 MSI** | `:desktop:packageMsi` | WiX Toolset 3.11+（本机未装，GH runner 可用） | ~90–120 MB | 开始菜单快捷方式、添加/删除程序、固定 `upgradeUuid` 支持原地升级 |
| **Setup EXE** | `:desktop:packageExe` | WiX Toolset 3.11+ | ~90–120 MB | 同 MSI 载荷 + EXE 引导器 |

- **最小化 JRE（`jlink`）**：显式声明 `java.desktop`、`java.prefs`、`java.logging`、`java.naming`、`jdk.crypto.mscapi`（发版前用 `jdeps --ignore-missing-deps --print-module-deps` 复核）；Skiko Win64 DLL 约占 25–30 MB。JVM 启动参数建议 `-Xmx2g -Dsun.java2d.d3d=false`（规避老显卡 D3D 与 Skia/OpenGL 冲突）并加单实例锁。
- **SmartScreen 与防火墙**：未签名产物会触发 SmartScreen 警告；长期可选 **SignPath.io**（开源免费）或 Azure Trusted Signing，短期文档说明“更多信息 → 仍要运行”并附 SHA-256 校验和。首次 UDP 5681 发现需允许 Windows 防火墙通过。

---

## 4. iOS 方案（`NXCore.xcframework` + 原生 SwiftUI 壳）

### 4.1 v2 端口 80 & Reframe 8181 全量 HTTP 端点清点 → **iOS 一期 100% 免 SSH**

| 服务面 | 端点 | 能力说明 | 需 SSH? |
|---|---|---|---|
| **Daemon v2 (:80)** | `GET /api/v1/caps` | 4 态 `FirmwareProfile`（`reframe_metol` / `reframe_companion` / `pure_metol` / `unknown`）与能力标志 | 否 |
| Daemon v2 (:80) | `GET /api/v1/camera/{info,status}` | 机型、固件、MAC、电池档位（`percent` 恒为 -1）、驱动/模式/HEVC | 否 |
| Daemon v2 (:80) | `GET /api/v1/liveview/{mjpeg,jpeg,get,get_low}` | `multipart/x-mixed-replace; boundary=nxframe`（`scale=1\|2`、`TCP_NODELAY`）与旧 NV12 | 否 |
| Daemon v2 (:80) | `POST /api/v1/osd/get[?z=1]` | zlib 压缩 OSD 差分帧（`X-OSD-Encoding: zlib`）与 raw 回退 | 否 |
| Daemon v2 (:80) | `GET /api/v1/input/inject`、`/inject_keep_alive`、`/shutter/{normal,silent}`、`/lcd/{on,off}`、`/led/{on,off}` | 按键注入（含 S1/S2 长按序列）、触控坐标、静音快门、屏幕与指示灯 | 否 |
| Daemon v2 (:80) | `GET /api/v1/fs/dirlist?p=`、`GET /api/v1/fs/thumb?f=&size=small\|large`、`GET /DCIM/<rel>` | 实时目录列表、零解码 EXIF/MPF/SRW 缩略图（≤2 MB）、原图下载 | 否 |
| Daemon v2 (:80) | `GET /api/v1/fs/events?since=<id>` | inotify SSE 实时拍后推送（64 条环形回放缓冲、`Last-Event-ID`、15 s 心跳、最多 4 客户端） | 否 |
| Daemon v2 (:80) | `GET /api/v1/lut/{state,file}`、`POST /api/v1/lut/{upload,apply,off,fav,move,del,restore}` | Metol LUT 全生命周期（`X-LUT-Format: bin\|cube`、19,652/19,712 B） | 否（仅 v1 守护进程需要） |
| Daemon v2 (:80) | `GET /api/v1/sound/state`、`POST /api/v1/sound/{upload?fmt=ogg\|wav,reset,test,enable,disable}` | 自定义快门音与电子快门音（魔数校验、≤512 KB） | 否（仅 v1 守护进程需要） |
| Daemon v2 (:80) | `POST /api/v1/time/sync?wall=YYYY-MM-DD%20HH:MM:SS` | 写相机时间（`date -s` + `hwclock -w`） | 否（仅 v1 守护进程需要） |
| **Reframe (:8181)** | `GET /api/v1/camera/{hello,info}` | `hello` 辨识 `rvf`；`info` 含电量 %、SD 总/剩余、uptime、相机时钟 | 否 |
| Reframe (:8181) | `GET /api/v1/gallery/list?dir=&offset=`、`GET /thumb?f=`、`GET /file?f=` | 分页相册、缩略图、原图下载 | 否 |
| 旧版 8080 CGI | `GET /cgi-bin/{dirlist,thumb}` | 仅 v1 兼容回退 | 否 |
| **仍需 SSH (:22)** | 守护进程 v1→v2 升级/回滚（`NxDaemonUpdater`）、旧 NX-KS `capdtm getusr` 直读、Metol/v2 守护进程 SD 剩余/uptime/时钟**读取**（`NxCamera.readOverview()`）、Companion Pack 安装、v1 守护进程下的 LUT/音效/校时 | *注：`/api/v1/caps` 虽上报 `hist`，当前无 `/api/v1/hist` HTTP 端点。* | **是**（建议在 daemon v2.1 补一个轻量 **`GET /api/v1/sys/info`**，即可再消掉 SD/uptime/时钟读取对 SSH 的依赖） |

### 4.2 `NXCore.xcframework` + SwiftUI vs Compose Multiplatform iOS

| 对比维度 | **KMP `NXCore.xcframework` + 原生 SwiftUI（推荐）** | **Compose Multiplatform iOS** |
|---|---|---|
| macOS 虚拟机编译速度 | 快；SwiftUI 增量编译，仅 `:core` 变更时重编 K/N | 慢；每次 UI 修改都触发 K/N + Skia + 资源打包 |
| IPA 体积（对比 Android 8.3 MB APK） | **~6–10 MB** | **~35–60+ MB**（内置 Skiko/Compose 引擎） |
| 相册 / 缩放体验 | 原生 `PHPhotoLibrary`、`PHPickerViewController`、120 Hz `MagnifyGesture`/手势缩放 | 仍需 `UIKitViewController` 包装，滚动与缩放物理感非原生 |
| 深浅中性 UI | 原生语义色、SF Symbols、震动反馈、Dynamic Type | 需手工模拟 iOS 交互细节 |
| AltStore / Sideloadly 体验 | 安装/7 天 Wi-Fi 重签极快，内存占用低 | 大包重签慢，Skia/Metal 存在额外边角风险 |
| 无外网相机 Wi-Fi 隔离 | 原生 `URLSession(allowsCellularAccess=false)` + `NWPathMonitor` | 同样必须回落原生 Swift/Obj-C 绑定引擎 |

### 4.3 AltStore / Sideloadly 免费 Apple ID 权限矩阵

免费 Apple ID 硬限制：**最多 3 个并发侧载 App（含 AltStore）**、**7 天内 10 个 App ID 配额**、**7 天到期重签**、**无 Push / `NEHotspotConfigurationManager` / `NEHotspotNetwork` / Multicast 权限**。

| 能力 / 约束 | 免费 Apple ID 状态 | iOS 落地策略 |
|---|---|---|
| `com.apple.developer.networking.multicast` | **禁用**（需付费+审批） | 放弃 UDP 5681，改 **4 步 HTTP 发现**：(1) 缓存 `last_ip`；(2) POSIX `getifaddrs()`（无需权限）推算子网，优先探测 `.1/.90/.100/.2/.10` 及常见 DHCP；(3) 有限 `/24` HTTP 并发扫（并发 24–32、超时 1.0–1.2 s，总耗时 ~2.5–4 s，扫 :80 `info` + :8181 `hello`）；(4) 手动 IP/端口 |
| `NSLocalNetworkUsageDescription` | 允许（iOS 14+ 必配） | `Info.plist` 填写清晰中文/英文说明；首次请求 LAN 前弹预提示引导允许 |
| `NSPhotoLibraryAddUsageDescription` | 允许 | 仅申请写入权限保存照片（`PHPhotoLibrary`）；Phase 2 叠图选用 `PHPickerViewController` 免全库权限 |
| 明文 HTTP（`192.168.x.x`） | 允许（ATS 配置） | 配置 `NSAppTransportSecurity` → `NSAllowsLocalNetworking = true`（可辅以 `NSAllowsArbitraryLoads = true` 兜底） |
| 蜂窝与无外网相机 Wi-Fi 并存 | **支持**（免特权） | 专用 `URLSessionConfiguration.ephemeral`：`allowsCellularAccess = false`、`allowsConstrainedNetworkAccess = false`、`allowsExpensiveNetworkAccess = true`、`waitsForConnectivity = false`；配合 `NWPathMonitor(requiredInterfaceType: .wifi)`；原始 TCP 用 `NWParameters.tcp` 禁止 `.cellular` |
| 后台保活与长连接 | **不允许**常驻后台 | **前台联机自动传输**：SSE 开启时设 `isIdleTimerDisabled = true` + 变暗“口袋联机”遮罩；切后台时申请 `beginBackgroundTask`（~30 s 缓冲）安全落盘，存 `lastEventId`，回前台携带 `Last-Event-ID` 衔接 daemon 64 条回放缓冲 |
| 最低系统与体积 | 自由选定 | **`iOS 16.0`**（原生支持 `NavigationStack`、`URLSession.bytes(for:)` 流式解析 SSE/MJPEG）；开启 `DEAD_CODE_STRIPPING = YES` 与 `-O`，目标 **~6–10 MB IPA**，避免 App Group/扩展浪费 App ID 配额 |
| 7 天重签体验 | 硬限制 | 记录安装时间戳于 `UserDefaults`，在设置/关于页温和提示剩余天数；引导配置 AltServer / Sideloadly Wi-Fi 自动续签 |

### 4.4 macOS 虚拟机编译无签名 `.ipa`（与可选 GitHub Actions）

```bash
# 0) 若启用 KMP :core，仅在 :core 变更时重编（确保 macOS 虚拟机日常迭代飞快）
./gradlew :core:assembleNXCoreReleaseXCFramework

# 1) 无需付费开发者账号，直接编译真机 arm64 .app
xcodebuild -scheme NXConnect -configuration Release -sdk iphoneos \
  -derivedDataPath build CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO \
  ONLY_ACTIVE_ARCH=NO ARCHS=arm64 build

# 2) 打包无签名 .ipa，拖入 Windows 侧 Sideloadly 或 AltStore 签名安装
mkdir -p build/Payload
cp -R build/Build/Products/Release-iphoneos/NXConnect.app build/Payload/
(cd build && zip -qry ../NXConnect-unsigned.ipa Payload)
```

> **可选 CI**：新增 `.github/workflows/ios-unsigned-ipa.yml`（`macos-latest`，`workflow_dispatch` / `v*-ios` 标签触发），带 Gradle 缓存执行上述步骤并通过 `actions/upload-artifact` 导出 `NXConnect-unsigned.ipa`，大幅减轻本地 macOS 虚拟机 RAM/CPU 压力。

---

## 5. 分阶段实施路线图与核心风险防坑清单

### 分阶段实施路线图（每一步保持 Android `v1.2.0` + 204 项单测全绿）

1. **Phase 0 — `:core` KMP 骨架与零风险迁移（~0.5–1 天）**
   - 在 `settings.gradle.kts` / `libs.versions.toml` 引入 `:core`（`kotlin-multiplatform` + `android-library` + `jvm("desktop")` + `jvmCommonMain` + macOS 门控 iOS target）。
   - 迁入桶 A 零改动 **11 个文件** + **7 个测试套件（79 项）**，再完成 **10 个微调文件** + **4 个测试套件（55 项）** → `commonTest` 达 **134 项**。
   - 随后将桶 B **14 个文件** + `jvmTest` **8 个套件（59 项）+ `TestCamera.kt`** 原样迁入 `jvmCommonMain` / `jvmTest`，`:app` 仅保留 30 个 Android/UI 文件与 3 个测试套件（11 项）。
   - **验收**：`:core:desktopTest` + `:app:testDebugUnitTest` 总计 204 项全绿；`:app:assembleDebug` 产物功能等价。

2. **Phase 1 — 平台接缝抽象（为 Windows 双网卡与 iOS `NXCore.xcframework` 解耦）**
   - 落地统一 `NxHttpEngine`（保留 `ReusableBuffer`）、`inflateZlib`、`percentEncode`/`percentDecode`、`NxClock`、`NxShellTransport`、`parallelFor`，并抽离 SSE/MJPEG 解析器与 `CameraDiscovery` 纯候选 IP 算法。
   - 将 `NxCamera`、`NxLutRepo`、`NxSoundRepo`、`NxCapdtmReader`、`BurstStacker` 推进至 `commonMain`（`PhotoEventStreamTest` + `CameraDiscoveryTest` 可一并升入 `commonTest`）。
   - **验收**：Android 实机热点绑定与 LiveView 帧率无回退，204 项单测全绿。

3. **Windows Phase 1–4（Compose Multiplatform `1.7.3`）**
   - **Phase 1 — MVP（~2–3 天）**：中性日夜/系统主题、EN/ZH 单一真值、多网卡下拉 + UDP 5681 定向广播 + `BoundSocketFactory`/OkHttp `NxHttpEngine`、4 态识别、相册/缩放预览、`.nxpart` 原子热文件夹联机拍摄、**Portable ZIP**。
   - **Phase 2 — 取景、键盘遥控与音效（~2 天）**：Skia `ImageBitmap` MJPEG 20+ fps + zlib OSD + 快捷键映射、`javax.sound.sampled` WAV 试听（+ 可选 `vorbisspi`）、复用内置 ELF 做 daemon v2 升级/回滚。
   - **Phase 3 — 创意工具（~2 天）**：`.cube`/`.bin` 拖拽导入 + 实时强度预览 + `REFRAME_METOL` 警告、`ImageReader` 分条 28MP 降噪 + 原始 APP1 EXIF 拷贝 + 100% 放大镜。
   - **Phase 4 — v1.0 打磨与 CI（~1–2 天）**：GitHub Actions `windows-latest` 自动跑 `jdeps` 审计、产出 MSI + Portable ZIP + SHA-256、托盘后台联机、崩溃日志（`%APPDATA%\NXConnect\crash.log`）、SmartScreen/防火墙说明。

4. **iOS Phase 1–2（`NXCore.xcframework` + 原生 SwiftUI）**
   - **Phase 1 — 100% 免 SSH MVP**：`getifaddrs()` 有限 `/24` 扫网段 + `allowsCellularAccess = false` + 4 态识别、相册/零解码缩略图/原图保存 `PHPhotoLibrary`、MJPEG 取景 + zlib OSD + S1/S2 快门、前台 SSE 联机 + `beginBackgroundTask` + `Last-Event-ID` + 口袋联机、纯 HTTP LUT / 快门音 / 校时、7 天重签提醒与无签名 `.ipa` CI。
   - **Phase 2 — 可选进阶**：在 daemon v2.1 补充 `GET /api/v1/sys/info` 进一步消除 SSH 依赖；可选接入纯 Swift **Citadel** SSH 启用守护进程升级/回滚与 `capdtm` 直读；使用 `CoreImage` / `Metal` / `Accelerate` 实现高速低内存原生 28MP 降噪；视免费 ID 配额评估本地 Live Activity。

### 核心风险与防坑清单

| 风险 | 影响 | 缓解策略 |
|---|---|---|
| **Windows 宿主无法链接 iOS 二进制** | 本地 Gradle 加 iOS target 会报错 | 按 `os.name` 动态门控 `iosArm64`/`iosSimulatorArm64`，Windows 只验证元数据/JVM/Android，由 macOS CI 构建 `NXCore.xcframework` |
| **Android 热点绑网卡失效** | 双卡/开数据手机连相机后请求走蜂窝 | **禁止**盲目替换 `HttpURLConnection` 为 Ktor CIO；必须经 `NxHttpEngine` 保留 `Network.openConnection` 与 `SocketFactory` |
| **`HttpURLConnection` 无法绑源 IP** | Windows 双网卡同网段冲突时走错网卡 | Desktop 版 `NxHttpEngine` 在用户锁定网卡/网段冲突时切换到 OkHttp + `BoundSocketFactory` |
| **`NxException : IOException` 涟漪** | 改继承链破坏 `catch (_: IOException)` | 用 `expect open class NxIoException` 或统一在重构 PR 中一次性收敛捕获点 |
| **LiveView 零分配退化** | 单核 NX500 帧率暴跌、GC 抖动 | `NxHttpEngine` 接口必须保留 `getBytesInto(url, ReusableBuffer)` 原位读取签名 |
| **无 `androidTest` UI 回归网** | 重构容易误伤界面交互 | `:core` 抽出期间冻结 `:app` 的 19 个 ViewBinding UI 文件，仅调整 import 与依赖 |
| **Windows UDP 广播与防火墙** | `255.255.255.255` 走错网卡或被拦截 | 必须发网卡子网定向广播（`ifAddr.broadcast`），并内置防火墙提示文案 |
| **iOS 免费签名 7 天失效 / 禁后台 / 禁组播** | 体验中断或编译失败 | HTTP 扫网段替代 UDP 5681；前台口袋联机 + `Last-Event-ID` 补传；设置页温和倒计时提醒 |
