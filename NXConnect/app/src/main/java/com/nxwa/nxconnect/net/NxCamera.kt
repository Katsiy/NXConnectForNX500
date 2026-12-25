/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 <https://www.gnu.org/licenses/>。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import com.nxwa.nxconnect.data.CameraInfo
import com.nxwa.nxconnect.data.CameraOverview
import com.nxwa.nxconnect.data.CameraStatus
import com.nxwa.nxconnect.data.DirListing
import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.data.MiniJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * NX500 相机客户端。
 *
 * 端点契约全部来自相机端源码（nx-remote-controller-daemon + NX-WA 的 8080 CGI），
 * 详见工程根目录的 NX500_PROTOCOL.md。
 *
 * 两个端口的分工：
 *  - [port] 80   : daemon —— 实时取景、按键注入、快门、状态、/DCIM 原图
 *  - [cgiPort] 8080: busybox httpd + CGI —— 实时目录列表、缩略图、拍摄参数
 *
 * 两个端口都可覆盖：真机是 80/8080，但用 PC 上的模拟相机联调时通常是 8081/8082。
 *
 * **本类是纯 JVM 的**（只依赖 org.json 与 java.net），网络绑定通过 [binder] 注入，
 * 因此可以在单元测试里直接对着一个本地 HTTP 服务器跑真实实现。
 */
class NxCamera(
    val ip: String,
    val port: Int = PORT,
    val cgiPort: Int = CGI_PORT,
    private val binder: HttpBinder = HttpBinder.None,
    val isReframeOnly: Boolean = false,
) {

    companion object {
        const val PORT = 80
        const val CGI_PORT = 8080

        /** liveview 单请求超时：源码里 JS 用 3s，这里给 4s 留余量 */
        const val LIVEVIEW_TIMEOUT_MS = 4_000
    }

    /**
     * 第二轮真机已验证两路可以并行；各路内部仍串行，最多各一个预览请求在途。
     * 页面取消时阻塞 HTTP 未必立即返回，因此锁必须属于 Camera，不能属于某个页面。
     * 这里只隔离预览流，不锁按键、快门或 B 门请求，也不改变它们的时序。
     */
    private val liveViewRequestMutex = Mutex()
    private val osdRequestMutex = Mutex()

    val baseUrl: String get() = if (port == 80) "http://$ip" else "http://$ip:$port"
    val cgiUrl: String get() = if (cgiPort == 80) "http://$ip" else "http://$ip:$cgiPort"

    // ---------------------------------------------------------------- 元信息

    /**
     * 当前相机的机型档案（OSD 帧尺寸、EV keysym、可用模式等）。
     *
     * 由 [info] 成功返回后按 `model` 字段更新；未读过信息时按 NX500 规格。
     * UI 用它决定：叠加层比例、`LiveViewView.osdFrameW/H`、按键面板内容。
     */
    @Volatile
    var profile: CameraProfile = CameraProfile.NX500
        private set

    /** 相机端守护进程 v2 能力表（由 [probeDaemonCaps] 协商，旧版 daemon 自动回落为 LEGACY_V1） */
    @Volatile
    var daemonCaps: DaemonCaps = DaemonCaps.LEGACY_V1
        private set

    @Volatile
    private var capsProbed: Boolean = false

    val hasProbedCaps: Boolean get() = capsProbed

    /** 4 态固件生态画像：纯 Reframe / Reframe+伴侣包 / 纯 Metol / Reframe+Metol */
    val firmwareProfile: FirmwareProfile
        get() = if (isReframeOnly) FirmwareProfile.PURE_REFRAME else daemonCaps.firmwareProfile

    /**
     * 协商守护进程 v2 能力（`GET /api/v1/caps`）。
     * 纯 Reframe 模式无 80 端口 daemon，直接返回 [DaemonCaps.LEGACY_V1]；
     * 旧版 daemon 返回 404 时静默回退，永不抛异常。
     */
    suspend fun probeDaemonCaps(force: Boolean = false): DaemonCaps = withContext(Dispatchers.IO) {
        if (isReframeOnly) {
            daemonCaps = DaemonCaps.LEGACY_V1
            capsProbed = true
            return@withContext daemonCaps
        }
        if (capsProbed && !force) return@withContext daemonCaps
        val negotiated = try {
            val r = NxHttp.getBytes("$baseUrl/api/v1/caps", 2_000, binder)
            if (r.code == 200 && r.bytes.isNotEmpty()) {
                DaemonCaps.parse(r.bytes.toString(Charsets.UTF_8))
            } else {
                DaemonCaps.LEGACY_V1
            }
        } catch (_: Exception) {
            DaemonCaps.LEGACY_V1
        }
        daemonCaps = negotiated
        capsProbed = true
        if (negotiated.isV2) {
            NxLog("检测到 v2 守护进程（${negotiated.daemon}，env=${negotiated.env}）：${negotiated.shortFeatureList().joinToString(" · ")}")
        }
        negotiated
    }

    /** 供同模块组件（如 NxLutRepo）复用当前相机的 HTTP 网络绑定发起 GET 请求。 */
    internal suspend fun httpGet(pathAndQuery: String, timeoutMs: Int = 10_000): NxBinary =
        NxHttp.getBytes("$baseUrl$pathAndQuery", timeoutMs, binder)

    /** 供同模块组件（如 NxLutRepo）复用当前相机的 HTTP 网络绑定发起 POST 请求。 */
    internal suspend fun httpPost(
        pathAndQuery: String,
        body: ByteArray = ByteArray(0),
        contentType: String = "application/octet-stream",
        timeoutMs: Int = 15_000,
    ): NxBinary = NxHttp.postBytes("$baseUrl$pathAndQuery", body, contentType, timeoutMs, binder)

    suspend fun info(): CameraInfo {
        val text = NxHttp.getText("$baseUrl/api/v1/camera/info", 3_000, binder)
        return parseInfo(text).also { profile = CameraProfile.of(it.model) }
    }

    suspend fun status(): CameraStatus {
        val text = NxHttp.getText("$baseUrl/api/v1/camera/status", 3_000, binder)
        return parseStatus(text)
    }

    /**
     * 解析 `/api/v1/camera/info`。
     * 真机字段名是 `fw_ver` / `mac_address`（不是 swagger 描述的 firmware/mac），
     * 这里同时兼容两种写法。
     */
    internal fun parseInfo(text: String): CameraInfo = try {
        val o = MiniJson.parseObject(text)
        CameraInfo(
            model = MiniJson.strAny(o, "model", "camera", "modelName"),
            firmware = MiniJson.strAny(o, "fw_ver", "firmware", "version", "firmwareVersion"),
            mac = MiniJson.strAny(o, "mac_address", "mac", "macAddress"),
            raw = text,
        )
    } catch (e: Exception) {
        CameraInfo(raw = text)
    }

    /**
     * 解析 `/api/v1/camera/status`。
     *
     * 真机字段名是蛇形（`battery_charging` / `battery_percent` / `battery_level`），
     * 并且 **`battery_percent = -1` 表示未知** —— 负值一律报 null，避免 UI 显示"-1%"。
     */
    internal fun parseStatus(text: String): CameraStatus = try {
        val o = MiniJson.parseObject(text)
        CameraStatus(
            batteryPercent = MiniJson.intAny(o, "battery_percent", "batteryPercent", "battery")
                ?.takeIf { it >= 0 },
            batteryLevel = MiniJson.intAny(o, "battery_level", "batteryLevel"),
            charging = MiniJson.boolAny(o, "battery_charging", "batteryCharging", "charging"),
            mode = MiniJson.strAny(o, "mode"),
            drive = MiniJson.strAny(o, "drive"),
            hevc = MiniJson.strAny(o, "hevc"),
            cameras = MiniJson.stringList(o["cameras"]),
            raw = text,
        )
    } catch (e: Exception) {
        CameraStatus(raw = text)
    }

    // ----------------------------------------------------------------- 相册

    /**
     * 实时目录列表。
     *
     * 两级回退，覆盖三种相机固件状态：
     *  1. 8080 `dirlist` CGI（装了 NX-WA / NX-KS 的相机；**每次都实时 readdir**，首选）
     *  2. 80 端口 `/DCIM` 的 HTML 目录页（mewlips daemon 的 mongoose / busybox httpd 目录列表；
     *     注意 daemon 版是**启动快照**，新拍照片可能不出现）
     *
     * 源码依据：dirlist-cgi 每次请求实时 readdir SD 卡；daemon 目录页只在启动时生成一次。
     */
    suspend fun listDir(path: String = ""): DirListing = withContext(Dispatchers.IO) {
        // ---- 0a) 纯 Reframe 无线相簿（8181 /api/v1/gallery/list 分页列目录） ----
        if (isReframeOnly) {
            return@withContext listReframeDir(path)
        }

        // ---- 0b) v2 daemon 原生 /api/v1/fs/dirlist（单次返回目录+文件名+真实字节数） ----
        if (daemonCaps.fsApi) {
            try {
                val url = "$baseUrl/api/v1/fs/dirlist?p=" + urlEncode(path)
                val r = NxHttp.getBytes(url, 8_000, binder)
                if (r.code == 200 && r.bytes.isNotEmpty()) {
                    val parsed = parseV2DirListing(r.bytes.toString(Charsets.UTF_8), path)
                    if (parsed != null) return@withContext parsed
                }
            } catch (_: Exception) {
                // 回落到 8080 CGI / HTML 目录页
            }
        }

        // ---- 1) 8080 CGI ----
        val cgiErr = try {
            val url = "$cgiUrl/cgi-bin/dirlist?p=" + urlEncode(path)
            val text = NxHttp.getText(url, 8_000, binder)
            val o = MiniJson.parseObject(text)
            if (MiniJson.bool(o, "ok") == true) {
                return@withContext DirListing(
                    path = MiniJson.str(o, "path") ?: path,
                    dirs = MiniJson.stringList(o["dirs"]),
                    files = MiniJson.stringList(o["files"]),
                )
            }
            MiniJson.str(o, "err") ?: "unknown"
        } catch (e: Exception) {
            e.message ?: "8080 不可用"
        }

        // ---- 2) 80 端口 HTML 目录页 ----
        try {
            val html = NxHttp.getText("$baseUrl/DCIM/" + path.trim('/'), 8_000, binder)
            val listing = parseHtmlListing(html, path)
            if (listing != null) return@withContext listing
        } catch (e: Exception) {
            // 落到下面统一报错
        }

        DirListing(path, emptyList(), emptyList(), ok = false, err = "无法列目录：$cgiErr")
    }

    /** 解析 v2 守护进程 `/api/v1/fs/dirlist` 的 JSON 响应（含文件大小与修改时间）。 */
    internal fun parseV2DirListing(text: String, fallbackPath: String): DirListing? {
        val o = MiniJson.parseObject(text)
        if (MiniJson.bool(o, "ok") != true) return null
        val dirs = MiniJson.stringList(o["dirs"])
        val files = mutableListOf<String>()
        val sizes = LinkedHashMap<String, Long>()
        val modified = LinkedHashMap<String, String>()
        val dateFmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        for (item in MiniJson.arr(o["files"]).orEmpty()) {
            when (item) {
                is String -> files += item
                is Map<*, *> -> {
                    val m = MiniJson.obj(item) ?: continue
                    val name = MiniJson.str(m, "name") ?: continue
                    files += name
                    MiniJson.long(m, "size")?.takeIf { it >= 0 }?.let { sizes[name] = it }
                    MiniJson.long(m, "mtime")?.takeIf { it > 0 }?.let { sec ->
                        modified[name] = dateFmt.format(java.util.Date(sec * 1000L))
                    }
                }
            }
        }
        return DirListing(
            path = MiniJson.str(o, "path") ?: fallbackPath,
            dirs = dirs,
            files = files,
            sizes = sizes,
            modified = modified,
        )
    }

    /**
     * 解析 mongoose / busybox httpd 风格的目录页（委托给 [ListingParser]，便于单测）。
     */
    internal fun parseHtmlListing(html: String, path: String): DirListing? {
        val parsed = ListingParser.parse(html) ?: return null
        return DirListing(
            path = path,
            dirs = parsed.dirs,
            files = parsed.files,
            sizes = parsed.sizes,
            modified = parsed.modified,
        )
    }

    /**
     * 取某个目录下每个文件的真实字节数。
     *
     * 为什么需要单独一步：8080 的 `dirlist` **只返回文件名**，而真机目录里全是
     * 19–34MB 的 `.SRW` RAW —— 用户点「下载所选」之前必须知道要拉多少数据。
     * 大小只在 80 端口的 mongoose 目录页里有（带脚本的表格）。
     *
     * @return 文件名 → 字节数；拿不到时返回空表（不影响浏览）
     */
    /** 纯 Reframe 无线相簿（8181）分页列目录。 */
    private suspend fun listReframeDir(path: String): DirListing {
        val cleanPath = path.trim('/')
        val dirs = mutableListOf<String>()
        val files = mutableListOf<String>()
        val sizes = LinkedHashMap<String, Long>()
        var offset = 0
        var pages = 0
        try {
            while (pages < 50) {
                pages++
                val url = "$baseUrl/api/v1/gallery/list?dir=" + urlEncode(cleanPath) + "&offset=$offset"
                val r = NxHttp.getBytes(url, 8_000, binder)
                if (r.code !in 200..299 || r.bytes.isEmpty()) {
                    return DirListing(cleanPath, emptyList(), emptyList(), ok = false, err = "HTTP ${r.code}")
                }
                val o = MiniJson.parseObject(r.bytes.toString(Charsets.UTF_8))
                for (item in MiniJson.arr(o["items"]).orEmpty()) {
                    val m = MiniJson.obj(item) ?: continue
                    val name = MiniJson.str(m, "name") ?: continue
                    if (cleanPath.isEmpty()) {
                        dirs += name
                    } else {
                        files += name
                        MiniJson.long(m, "bytes")?.takeIf { it >= 0 }?.let { sizes[name] = it }
                    }
                }
                val next = MiniJson.intAny(o, "next") ?: -1
                if (next < 0 || next <= offset) break
                offset = next
            }
            return DirListing(path = cleanPath, dirs = dirs, files = files, sizes = sizes)
        } catch (e: Exception) {
            return DirListing(cleanPath, emptyList(), emptyList(), ok = false, err = e.message ?: "Reframe gallery error")
        }
    }

    suspend fun fetchFolderSizes(folder: String): Pair<Map<String, Long>, Map<String, String>> =
        withContext(Dispatchers.IO) {
            if (isReframeOnly) return@withContext emptyMap<String, Long>() to emptyMap<String, String>()
            try {
                val html = NxHttp.getText("$baseUrl/DCIM/" + folder.trim('/'), 10_000, binder)
                val parsed = ListingParser.parse(html, onlyMedia = false)
                if (parsed == null) {
                    emptyMap<String, Long>() to emptyMap<String, String>()
                } else {
                    parsed.sizes to parsed.modified
                }
            } catch (e: Exception) {
                NxLog("读取 $folder 文件大小失败：${e.message}")
                emptyMap<String, Long>() to emptyMap<String, String>()
            }
        }

    /**
     * 轻量日志钩子。
     * 协议层刻意不依赖 Android（可被 JVM 单测直接跑），所以日志由真机侧注入
     * （见 `NxApp.connect` 里接到 [com.nxwa.nxconnect.NxApp.log]）。
     */
    var logger: ((String) -> Unit)? = null

    private fun NxLog(msg: String) {
        logger?.invoke(msg)
    }

    /** 列出 DCIM 根下的所有相片目录（按名称倒序 = 最新在前） */
    suspend fun listFolders(): List<String> {
        val root = listDir("")
        if (!root.ok) throw NxException("读取 DCIM 失败：${root.err}")
        return root.dirs.sortedDescending()
    }

    /** 列出某目录下的媒体文件（照片+视频+RAW），按序号倒序 = 最新在前 */
    suspend fun listMedia(folder: String): List<MediaEntry> {
        val listing = listDir(folder)
        if (!listing.ok) throw NxException("读取 $folder 失败：${listing.err}")
        return listing.files
            .filter { MediaEntry.isMedia(it) }
            .sortedWith(
                compareByDescending<String> { MediaEntry.sequenceOf(it) ?: -1 }
                    .thenByDescending { it },
            )
            .map {
                MediaEntry(
                    folder = folder,
                    name = it,
                    size = listing.sizes[it] ?: -1L,
                    modified = listing.modified[it],
                )
            }
    }

    /**
     * 缩略图 URL。
     * 注意：thumb-cgi 失败时也返回 HTTP 200 + text/plain "thumb error: …"，
     * 调用方必须检查 Content-Type（[fetchThumb] 已代劳）。
     */
    fun thumbUrl(relPath: String, width: Int = 400, quality: Int = 82): String {
        val w = width.coerceIn(64, 1024)
        val q = quality.coerceIn(50, 95)
        return "$cgiUrl/cgi-bin/thumb?f=" + urlEncode(relPath) + "&w=$w&q=$q"
    }

    /** 原图 URL（80 端口静态文件服务，或纯 Reframe 8181 `/file?f=`） */
    fun fileUrl(relPath: String): String =
        if (isReframeOnly) "$baseUrl/file?f=" + urlEncode(relPath)
        else "$baseUrl/DCIM/" + relPath.split('/').joinToString("/") { urlEncode(it) }

    /** v2 零解码内嵌缩略图 URL（同时支持 JPG 与 .SRW RAW） */
    fun v2ThumbUrl(relPath: String, large: Boolean = false): String =
        "$baseUrl/api/v1/fs/thumb?f=" + urlEncode(relPath) + "&size=" + if (large) "large" else "small"

    /**
     * 取缩略图。纯 Reframe 走 8181 `/thumb?f=`；
     * v2 守护进程优先走零解码 `/api/v1/fs/thumb`（支持 JPG 与 .SRW RAW），
     * 失败或旧版守护进程自动回落到 8080 `/cgi-bin/thumb`。
     */
    suspend fun fetchThumb(relPath: String, width: Int = 400, quality: Int = 82): ByteArray {
        if (isReframeOnly) {
            val r = NxHttp.getBytes("$baseUrl/thumb?f=" + urlEncode(relPath), 15_000, binder)
            if (r.code == 200 && r.isJpeg) return r.bytes
            throw NxException("Reframe 缩略图不可用（HTTP ${r.code}）：$relPath")
        }
        if (daemonCaps.fsApi) {
            val large = width >= 800
            try {
                val r = NxHttp.getBytes(v2ThumbUrl(relPath, large), 15_000, binder)
                if (r.code in 200..299 && r.isJpeg) return r.bytes
            } catch (_: Exception) {
                // 对非 RAW 图片允许回落到 8080 CGI
            }
            if (MediaEntry("", relPath.substringAfterLast('/')).isRaw) {
                throw NxException("无法提取 RAW 内嵌缩略图：$relPath")
            }
        }
        val r = NxHttp.getBytes(thumbUrl(relPath, width, quality), 20_000, binder)
        if (!r.isJpeg) {
            val msg = r.bytes.toString(Charsets.UTF_8).take(150)
            throw NxException("缩略图生成失败：$msg")
        }
        return r.bytes
    }

    /** v2 高清内嵌预览（1616×1080 ~600 KB，同时支持 .JPG 与 .SRW RAW 全屏看图）。 */
    suspend fun fetchLargePreview(relPath: String): ByteArray {
        val r = NxHttp.getBytes(v2ThumbUrl(relPath, large = true), 25_000, binder)
        if (r.code !in 200..299 || !r.isJpeg) {
            throw NxException("无法提取高清预览（HTTP ${r.code}）：$relPath")
        }
        return r.bytes
    }

    /** 下载原图，边下边回调 */
    suspend fun downloadMedia(
        entry: MediaEntry,
        onProgress: (Long, Long) -> Unit,
        onChunk: (ByteArray, Int) -> Unit,
    ): Long = NxHttp.download(fileUrl(entry.relPath), 180_000, binder, onProgress, onChunk)

    // ----------------------------------------------------------------- 遥控

    /**
     * 取一帧实时画面。
     *
     * 用严格模式：端点不存在时立即抛异常并说明原因，而不是把 404 正文当帧返回
     * （后者会让 UI 刷好几帧才报"无法识别的取景帧"，误导排查方向）。
     *
     * 用 keep-alive：取景是每秒多次的高频请求，一次性连接每次都要重新握手，
     * 在单核相机上这部分开销不可忽略（用户实测只有 1–2fps）。
     */
    suspend fun liveView(low: Boolean = false): ByteArray = liveViewRequestMutex.withLock {
        val path = if (low) "/api/v1/liveview/get_low" else "/api/v1/liveview/get"
        NxHttp.getBytesStrict("$baseUrl$path", LIVEVIEW_TIMEOUT_MS, binder, keepAlive = true)
    }

    /** 零分配取景读取，直接写入复用缓冲区 [target] 并返回实际读取字节数。 */
    suspend fun liveViewInto(low: Boolean, target: NxHttp.ReusableBuffer): Int = liveViewRequestMutex.withLock {
        val path = if (low) "/api/v1/liveview/get_low" else "/api/v1/liveview/get"
        NxHttp.getBytesInto("$baseUrl$path", target, LIVEVIEW_TIMEOUT_MS, binder, keepAlive = true)
    }

    /** v2 NEON MJPEG 连续流地址（scale=1 原分辨率 720×480；scale=2 半分辨率 360×240 极速低延迟） */
    fun mjpegUrl(quality: Int = 68, fps: Int = 25, scale: Int = 1): String {
        val q = quality.coerceIn(25, 95)
        val f = fps.coerceIn(1, 30)
        val s = scale.coerceIn(1, 2)
        return "$baseUrl/api/v1/liveview/mjpeg?q=$q&fps=$f&scale=$s"
    }

    /** 消费 v2 MJPEG 连续取景流，每收到一帧 JPEG 回调 [onFrame]。 */
    suspend fun streamMjpeg(
        quality: Int = 68,
        fps: Int = 25,
        scale: Int = 1,
        onFrame: suspend (bytes: ByteArray, length: Int) -> Unit,
    ) = MjpegStream.stream(
        url = mjpegUrl(quality, fps, scale),
        binder = binder,
        onFrame = onFrame,
    )

    /** v2 新照片 SSE 事件流地址（默认从当前游标尾部开始，仅推送之后新拍的照片）。 */
    fun eventsUrl(since: Long? = null): String =
        if (since != null && since >= 0L) "$baseUrl/api/v1/fs/events?since=$since"
        else "$baseUrl/api/v1/fs/events"

    /** 消费 v2 新照片 SSE 推送流，支持 `Last-Event-ID` 断线补发。 */
    suspend fun streamPhotoEvents(
        lastEventId: Long? = null,
        since: Long? = null,
        onConnected: () -> Unit = {},
        onEvent: suspend (PhotoEvent) -> Unit,
    ) = PhotoEventStream.stream(
        url = eventsUrl(since),
        lastEventId = lastEventId,
        binder = binder,
        onConnected = onConnected,
        onEvent = onEvent,
    )

    /** v2 毫秒级 HTTP 时间同步（替代 SSH date -s）。 */
    suspend fun syncTimeHttp(
        wallTime: String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date()),
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val r = httpPost("/api/v1/time/sync?wall=" + urlEncode(wallTime), timeoutMs = 5_000)
            if (r.code !in 200..299) return@withContext false to "HTTP ${r.code}"
            val o = MiniJson.parseObject(r.bytes.toString(Charsets.UTF_8))
            val ok = MiniJson.bool(o, "ok") == true
            val msg = MiniJson.str(o, "msg") ?: wallTime
            ok to msg
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * OSD 是唯一的 POST 接口。
     *
     * `hashs` 是客户端当前持有的各块哈希，**长度必须是 120 组 × 8 位**（见下）。
     * 默认值保留无参调用的兼容性，只适合首帧；连续轮询必须传入更新后的哈希。
     * 空体表示暂不可用，由 UI 重试；这里不调用解析器。
     *
     * ## 为什么固定 120 组而不是按机型
     *
     * 守护进程的 `osd_http_send()` 用 `int last_hashs[NUM_BLOCKS]`（**120**，栈上定长）
     * 接收，并按请求体长度 `(body.len - 6) / 8` 逐项写入：
     *
     * - 发**少于** 120 组 → 超出部分保留未初始化的栈值，比较必然不等 → 那些块每次重发
     * - 发**多于** 120 组 → 写越界，栈溢出
     * - **正好 120 组** → 对 108 块的 NX500，多出的 12 组写进数组内且循环只用到前 108 项，安全
     *
     * 所以 120 是唯一与机型无关的安全值。
     */
    suspend fun osd(
        hashs: String = NxOsd.buildHashsParam(IntArray(NxOsd.MAX_BLOCKS), NxOsd.MAX_BLOCKS),
    ): ByteArray = osdRequestMutex.withLock {
        require(
            hashs.length == NxOsd.MAX_BLOCKS * 8 &&
                hashs.all { it in '0'..'9' || it in 'a'..'f' },
        ) {
            "OSD hashs 必须是 ${NxOsd.MAX_BLOCKS} 组 8 位小写十六进制哈希" +
                "（收到 ${hashs.length} 字符）"
        }
        if (daemonCaps.osdZ) {
            val (raw, enc) = NxHttp.postFormBytesWithHeader(
                "$baseUrl/api/v1/osd/get?z=1",
                "hashs=$hashs",
                "X-OSD-Encoding",
                5_000,
                binder,
                keepAlive = true,
            )
            if (raw.isNotEmpty() && enc.equals("zlib", ignoreCase = true)) {
                NxHttp.inflateZlib(raw)
            } else {
                raw
            }
        } else {
            NxHttp.postFormBytesStrict(
                "$baseUrl/api/v1/osd/get",
                "hashs=$hashs",
                5_000,
                binder,
                keepAlive = true,
            )
        }
    }

    /** 注入一次按键（键名见 KeyMap，X11 keysym） */
    suspend fun sendKey(keysym: String) {
        NxHttp.getText("$baseUrl/api/v1/input/inject?key=" + urlEncode(keysym), 4_000, binder)
    }

    suspend fun keyDown(keysym: String) {
        NxHttp.getText("$baseUrl/api/v1/input/inject?keydown=" + urlEncode(keysym), 4_000, binder)
    }

    suspend fun keyUp(keysym: String) {
        NxHttp.getText("$baseUrl/api/v1/input/inject?keyup=" + urlEncode(keysym), 4_000, binder)
    }

    /** 保活：相机长时间无操作会休眠，遥控期间应定期调用 */
    suspend fun keepAlive() {
        NxHttp.getText("$baseUrl/api/v1/input/inject_keep_alive", 4_000, binder)
    }

    /**
     * 快门。
     *
     * 相机端实现是 `st cap capdtm setusr ADJUSTSHUTTERTYPE 0x750000/0x750001`，
     * 即**可能只切换快门类型而不触发拍摄**（详见 NX500_PROTOCOL.md 3.1）。
     * 调用方应准备按键注入（S2 = Super_R）作为回退。
     */
    suspend fun shutter(silent: Boolean = false) {
        NxHttp.getText("$baseUrl/api/v1/shutter/" + if (silent) "silent" else "normal", 6_000, binder)
    }

    suspend fun lcd(on: Boolean) {
        NxHttp.getText("$baseUrl/api/v1/lcd/" + if (on) "on" else "off", 4_000, binder)
    }

    suspend fun led(on: Boolean) {
        NxHttp.getText("$baseUrl/api/v1/led/" + if (on) "on" else "off", 4_000, binder)
    }

    suspend fun mouseClick(x: Int, y: Int) {
        NxHttp.getText("$baseUrl/api/v1/input/inject?mousemove=$x-$y", 4_000, binder)
        NxHttp.getText("$baseUrl/api/v1/input/inject?mousedown=1", 4_000, binder)
        NxHttp.getText("$baseUrl/api/v1/input/inject?mouseup=1", 4_000, binder)
    }

    /**
     * 读取相机概览（主界面信息面板用）。
     *
     * 数据来源分两层，失败的字段留 null 而不是抛异常：
     *  - **HTTP（可靠）**：机型/固件/MAC 来自 `/api/v1/camera/info`，
     *    电量档位/充电/模式来自 `/api/v1/camera/status`
     *  - **shell（需要相机端装了 mod 的 SSH 22 或 Telnet 23）**：相机时间、时间偏差、SD 卡空间、uptime
     *
     * 真机实测的限制（会写进 notes 让用户知道为什么某些项是未知）：
     *  - `battery_percent` 恒为 -1：相机硬件不暴露百分比，只能给档位
     *  - `drive`/`mode` 可能是 `UNKNOWN`：daemon 读不到
     *  - **镜头信息拿不到**：`st cap lens` 返回
     *    `Cann't execute capture command over MCB!`（相机 App 正占用 MCB 总线）
     */
    suspend fun readOverview(ip: String, includeShell: Boolean = true): CameraOverview =
        withContext(Dispatchers.IO) {
            if (isReframeOnly) return@withContext readReframeOverview(ip)
            val notes = mutableListOf<String>()
            var info: CameraInfo? = null
            var status: CameraStatus? = null

            try {
                info = info()
            } catch (e: Exception) {
                notes += "读取机型信息失败：${e.message?.take(60)}"
            }
            try {
                status = status()
            } catch (e: Exception) {
                notes += "读取状态失败：${e.message?.take(60)}"
            }

            var shellOk = false
            var shellTransport: String? = null
            var camTime: String? = null
            var drift: Long? = null
            var sdFree: String? = null
            var sdTotal: String? = null
            var uptime: String? = null

            if (includeShell) {
                val res = NxShell.run(
                    ip,
                    listOf(
                        "date '+%Y-%m-%d %H:%M:%S %Z'",
                        "df -h /mnt/mmc 2>/dev/null | tail -n 1",
                        "cat /proc/uptime",
                    ),
                )
                if (res.ok) {
                    shellOk = true
                    shellTransport = res.transport
                    NxLog("相机系统信息已读取（通道：${res.transport ?: "unknown"}）")
                    val lines = res.output.lines().map { it.trim() }
                    camTime = lines.firstOrNull {
                        it.matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}.*"""))
                    }
                    // 时间偏差按**墙上时间**算：相机时区可能设错，
                    // 用户关心的是"相机显示的时间是否等于手机时间"
                    camTime?.let { ct ->
                        drift = runCatching {
                            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                            val cam = fmt.parse(ct.substring(0, 19))
                            val phoneWall = fmt.parse(fmt.format(java.util.Date()))
                            if (cam != null && phoneWall != null) (cam.time - phoneWall.time) / 1000 else null
                        }.getOrNull()
                    }
                    // df 行形如：/dev/mmcblk1p1 15G 3.1G 12G 21% /opt/storage/sdcard
                    lines.firstOrNull { it.contains("%") && it.split(Regex("\\s+")).size >= 5 }?.let { dfLine ->
                        val parts = dfLine.split(Regex("\\s+"))
                        if (parts.size >= 4) {
                            sdTotal = parts[1]
                            sdFree = parts[3]
                        }
                    }
                    lines.firstOrNull { it.matches(Regex("""\d+\.\d+ \d+\.\d+""")) }?.let { up ->
                        up.split(' ').firstOrNull()?.toDoubleOrNull()?.let { secs ->
                            val h = (secs / 3600).toInt()
                            val m = ((secs % 3600) / 60).toInt()
                            uptime = if (h > 0) "${h}小时${m}分" else "${m}分"
                        }
                    }
                } else {
                    notes += "读取相机系统信息失败：${res.error}（时间同步需要相机端 SSH 22 或 Telnet 23 可用）"
                }
            }

            if (status?.batteryPercent == null) {
                notes += "相机硬件不提供电量百分比，只能显示档位"
            }

            CameraOverview(
                ip = ip,
                model = info?.model,
                firmware = info?.firmware,
                mac = info?.mac,
                batteryLevel = status?.batteryLevel,
                batteryPercent = status?.batteryPercent,
                charging = status?.charging,
                mode = status?.mode,
                drive = status?.drive,
                cameraTime = camTime,
                timeDriftSeconds = drift,
                sdFreeText = sdFree,
                sdTotalText = sdTotal,
                uptime = uptime,
                shellAvailable = shellOk,
                shellTransport = shellTransport,
                notes = notes,
            )
        }

    /** 纯 Reframe 无线相簿（8181 `/api/v1/camera/info`）概览读取。 */
    private suspend fun readReframeOverview(ip: String): CameraOverview {
        val notes = mutableListOf<String>()
        var model: String? = null
        var fw: String? = null
        var mac: String? = null
        var battPct: Int? = null
        var camTime: String? = null
        var sdFree: String? = null
        var sdTotal: String? = null
        var uptime: String? = null
        try {
            val raw = NxHttp.getText("$baseUrl/api/v1/camera/info", 3_000, binder)
            val o = MiniJson.parseObject(raw)
            model = MiniJson.strAny(o, "model")
            fw = MiniJson.strAny(o, "fw_ver", "version")
            mac = MiniJson.strAny(o, "mac", "mac_address")
            battPct = MiniJson.intAny(o, "battery_percent")?.takeIf { it in 0..100 }
            MiniJson.long(o, "sd_total_bytes")?.takeIf { it > 0 }?.let { sdTotal = formatBytesCompact(it) }
            MiniJson.long(o, "sd_available_bytes")?.takeIf { it >= 0 }?.let { sdFree = formatBytesCompact(it) }
            MiniJson.long(o, "uptime_seconds")?.takeIf { it >= 0 }?.let { secs ->
                val h = (secs / 3600).toInt()
                val m = ((secs % 3600) / 60).toInt()
                uptime = if (h > 0) "${h}小时${m}分" else "${m}分"
            }
            MiniJson.long(o, "camera_epoch_seconds")?.takeIf { it > 1_000_000_000L }?.let { ep ->
                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                camTime = fmt.format(java.util.Date(ep * 1000L))
            }
            profile = CameraProfile.of(model)
        } catch (e: Exception) {
            notes += "读取 Reframe 相簿信息失败：${e.message?.take(60)}"
        }
        return CameraOverview(
            ip = ip,
            model = model,
            firmware = fw,
            mac = mac,
            batteryLevel = null,
            batteryPercent = battPct,
            charging = null,
            mode = null,
            drive = null,
            cameraTime = camTime,
            timeDriftSeconds = null,
            sdFreeText = sdFree,
            sdTotalText = sdTotal,
            uptime = uptime,
            shellAvailable = false,
            shellTransport = null,
            notes = notes,
        )
    }

    private fun formatBytesCompact(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.0f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun urlEncode(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ------------------------------------------------------------- 能力探测

    /**
     * 运行期探测相机端到底装了什么。
     * 三种形态的判据：
     *  - daemonOk    : `/api/v1/camera/info` 有响应 → 装了 nx-remote-controller-mod / NX-KS / NX-WA
     *  - cgiDirlistOk: 8080 `/cgi-bin/dirlist` 返回合法 JSON → 装了 NX-WA 的 8080 服务群
     *  - cgiThumbOk  : 8080 `/cgi-bin/thumb` 返回 image/jpeg → 缩略图可用
     */
    suspend fun detectCapabilities(): CameraCapabilities = withContext(Dispatchers.IO) {
        if (isReframeOnly) {
            return@withContext CameraCapabilities(
                mode = CameraMode.STATIC_ONLY,
                daemonOk = false,
                cgiDirlistOk = true,
                cgiThumbOk = true,
                notes = emptyList(),
                daemonCaps = DaemonCaps.LEGACY_V1,
            )
        }
        val notes = mutableListOf<String>()

        val daemonOk = try {
            val t = NxHttp.getText("$baseUrl/api/v1/camera/info", 3_000, binder)
            t.isNotBlank() && (t.trimStart().startsWith("{") || t.contains("model", true))
        } catch (e: Exception) {
            false
        }

        val v2Caps = if (daemonOk) probeDaemonCaps(force = true) else DaemonCaps.LEGACY_V1

        var cgiDirlistOk = v2Caps.fsApi
        if (!cgiDirlistOk) {
            try {
                val cgiText = NxHttp.getText("$cgiUrl/cgi-bin/dirlist?p=", 6_000, binder)
                cgiDirlistOk = try {
                    MiniJson.bool(MiniJson.parseObject(cgiText), "ok") == true
                } catch (e: Exception) {
                    false
                }
            } catch (e: Exception) {
                // 8080 不存在：正常，说明只装了 80 端口的 daemon
            }
        }

        // 目录是否可读（既可能是 CGI，也可能是 HTML 目录页回退）
        val listing = try {
            listDir("")
        } catch (e: Exception) {
            null
        }
        val listingOk = listing?.ok == true
        if (listingOk && listing!!.dirs.isEmpty() && listing.files.isEmpty()) {
            notes += "目录列表为空：SD 卡未插或 DCIM 为空"
        }

        var thumbOk = false
        if (listingOk) {
            try {
                val firstFolder = listFolders().firstOrNull()
                if (firstFolder != null) {
                    val firstMedia = listMedia(firstFolder).firstOrNull { it.isImage }
                    if (firstMedia != null) {
                        try {
                            fetchThumb(firstMedia.relPath, 320, 75)
                            thumbOk = true
                        } catch (e: NxException) {
                            notes += "缩略图生成失败（相机端 convert 可能缺失）：${e.message?.take(60)}"
                        }
                    } else {
                        notes += "未找到可做缩略图自检的图片"
                    }
                }
            } catch (e: Exception) {
                notes += "缩略图自检跳过：${e.message?.take(60)}"
            }
        }

        val mode = when {
            daemonOk && listingOk -> CameraMode.FULL_MOD
            listingOk || daemonOk -> CameraMode.STATIC_ONLY
            else -> CameraMode.STOCK
        }
        if (mode == CameraMode.STOCK) {
            notes += "端口 80 无可用服务：请在相机端启用遥控服务（见 README 的「前提」一节）"
        }

        CameraCapabilities(
            mode = mode,
            daemonOk = daemonOk,
            cgiDirlistOk = cgiDirlistOk,
            cgiThumbOk = thumbOk,
            notes = notes,
            daemonCaps = v2Caps,
        )
    }
}
