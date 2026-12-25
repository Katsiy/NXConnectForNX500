/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.nxwa.nxconnect.data.CameraInfo
import com.nxwa.nxconnect.data.CameraOverview
import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.desktop.net.DesktopCameraDiscovery
import com.nxwa.nxconnect.desktop.net.DesktopNetworkBinder
import com.nxwa.nxconnect.desktop.net.NicInfo
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.desktop.prefs.DesktopConfig
import com.nxwa.nxconnect.desktop.prefs.DesktopPrefs
import com.nxwa.nxconnect.desktop.prefs.DesktopStrings
import com.nxwa.nxconnect.desktop.prefs.ThemeMode
import com.nxwa.nxconnect.desktop.sound.DesktopSoundPlayer
import com.nxwa.nxconnect.desktop.transfer.AtomicFileWriter
import com.nxwa.nxconnect.desktop.transfer.HotFolderTether
import com.nxwa.nxconnect.desktop.transfer.TetherState
import com.nxwa.nxconnect.lut.NxLutRepo
import com.nxwa.nxconnect.media.Nv12Decoder
import com.nxwa.nxconnect.data.MiniJson
import com.nxwa.nxconnect.net.AutoTransferMode
import com.nxwa.nxconnect.net.CapdtmSnapshot
import com.nxwa.nxconnect.net.FirmwareProfile
import com.nxwa.nxconnect.net.MjpegStream
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxCapdtmReader
import com.nxwa.nxconnect.net.NxDaemonUpdater
import com.nxwa.nxconnect.net.NxHttp
import com.nxwa.nxconnect.net.NxShell
import com.nxwa.nxconnect.sound.NxSoundRepo
import com.nxwa.nxconnect.sound.ShutterSoundPresets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo
import java.awt.Desktop
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Paths
import java.text.SimpleDateFormat
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Date
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam
import javax.imageio.stream.ImageInputStream
import java.util.Locale

enum class NavTab {
    CONNECT, GALLERY, LIVE_VIEW, TETHER, STACK, LUT, SOUND
}

class DesktopAppState(
    private val scope: CoroutineScope,
    private val prefs: DesktopPrefs = DesktopPrefs(),
) {
    val systemDark: Boolean = isWindowsDarkMode()
    private val soundPlayer = DesktopSoundPlayer()

    var config by mutableStateOf(prefs.load())
        private set
    val strings: DesktopStrings
        get() = DesktopStrings.of(config.lang)

    var selectedTab by mutableStateOf(NavTab.CONNECT)

    // Network & connection
    var nics by mutableStateOf<List<NicInfo>>(emptyList())
    var selectedNic by mutableStateOf<NicInfo?>(null)
    var ipInput by mutableStateOf(config.lastIp)
    var daemonPortInput by mutableStateOf(config.daemonPort.toString())
    var cgiPortInput by mutableStateOf(config.cgiPort.toString())
    var isDiscovering by mutableStateOf(false)
    var statusMessage by mutableStateOf("")
    private var discoverJob: Job? = null

    var camera by mutableStateOf<NxCamera?>(null)
    var cameraInfo by mutableStateOf<CameraInfo?>(null)
    var overview by mutableStateOf<CameraOverview?>(null)
    var capdtmSnapshot by mutableStateOf<CapdtmSnapshot?>(null)
    var firmwareProfile by mutableStateOf(FirmwareProfile.UNKNOWN)
    private var capdtmReader: NxCapdtmReader? = null

    // Daemon v2 management
    var daemonInspection by mutableStateOf<NxDaemonUpdater.Inspection?>(null)
    var daemonBusy by mutableStateOf(false)
    var daemonStatus by mutableStateOf("")

    // Gallery
    private val maxThumbCacheEntries = 96
    var folders by mutableStateOf<List<String>>(emptyList())
    var selectedFolder by mutableStateOf<String?>(null)
    var mediaItems by mutableStateOf<List<MediaEntry>>(emptyList())
    var isLoadingGallery by mutableStateOf(false)
    var galleryStatus by mutableStateOf("")
    val selectedMedia = mutableStateListOf<String>()
    val thumbCache = mutableStateMapOf<String, ImageBitmap>()
    private val thumbOrder = ArrayDeque<String>()
    var viewerEntry by mutableStateOf<MediaEntry?>(null)
    var viewerBitmap by mutableStateOf<ImageBitmap?>(null)
    var viewerLoading by mutableStateOf(false)

    // Live View
    var liveFrame by mutableStateOf<ImageBitmap?>(null)
    var liveStreaming by mutableStateOf(false)
    var liveHighQuality by mutableStateOf(false)
    var liveFps by mutableStateOf(0)
    var liveStatus by mutableStateOf("")
    private var liveJob: Job? = null

    // Tether Hot-Folder
    var tetherState by mutableStateOf(TetherState.IDLE)
    val tetherLog = mutableStateListOf<String>()
    var latestTetherFile by mutableStateOf<File?>(null)
    var latestTetherBitmap by mutableStateOf<ImageBitmap?>(null)
    var latestTetherTime by mutableStateOf<String?>(null)
    private var tetherJob: Job? = null

    // LUT
    var lutState by mutableStateOf<NxLutRepo.CameraLutState?>(null)
    var lutStrength by mutableStateOf(100)
    var lutStatus by mutableStateOf("")
    var lutBusy by mutableStateOf(false)

    // Sound
    var soundState by mutableStateOf<NxSoundRepo.CameraSoundState?>(null)
    var soundStatus by mutableStateOf("")
    var soundBusy by mutableStateOf(false)

    init {
        refreshNics()
    }

    private fun updateConfig(transform: (DesktopConfig) -> DesktopConfig) {
        val next = transform(config)
        config = next
        prefs.save(next)
    }

    fun setTheme(mode: ThemeMode) = updateConfig { it.copy(themeMode = mode) }
    fun setLang(lang: AppLang) = updateConfig { it.copy(lang = lang) }
    fun setDownloadDir(dir: String) = updateConfig { it.copy(downloadDir = dir) }
    fun setTetherMode(mode: AutoTransferMode) = updateConfig { it.copy(tetherMode = mode) }

    fun refreshNics() {
        val list = DesktopNetworkBinder.enumerateIpv4Nics()
        nics = list
        selectedNic = DesktopNetworkBinder.resolveSelection(list, config.preferredNic)
        DesktopNetworkBinder.bindTo(selectedNic)
    }

    fun selectNic(nic: NicInfo?) {
        selectedNic = nic
        DesktopNetworkBinder.bindTo(nic)
        updateConfig { it.copy(preferredNic = nic?.id.orEmpty()) }
    }

    fun cancelDiscovery() {
        discoverJob?.cancel()
        discoverJob = null
        isDiscovering = false
        statusMessage = if (config.lang == AppLang.ZH) "已取消探测" else "Discovery cancelled"
    }

    fun autoDetect() {
        if (isDiscovering) return
        isDiscovering = true
        statusMessage = strings.detecting
        val dPort = daemonPortInput.toIntOrNull()?.takeIf { it in 1..65535 } ?: 80
        val cPort = cgiPortInput.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
        val targetNics = selectedNic?.let { listOf(it) } ?: nics.ifEmpty { DesktopNetworkBinder.enumerateIpv4Nics() }

        discoverJob = scope.launch {
            try {
                when (val res = DesktopCameraDiscovery.discover(targetNics, ipInput, dPort, cPort) { statusMessage = it }) {
                    is DesktopCameraDiscovery.Result.Found -> attachCamera(res)
                    is DesktopCameraDiscovery.Result.NotFound -> statusMessage = res.reason
                }
            } catch (_: CancellationException) {
                // handled by cancelDiscovery()
            } finally {
                isDiscovering = false
                discoverJob = null
            }
        }
    }

    fun connectManual() {
        if (isDiscovering) return
        val ip = ipInput.trim()
        if (ip.isEmpty()) return
        isDiscovering = true
        statusMessage = "Connecting to $ip…"
        val dPort = daemonPortInput.toIntOrNull()?.takeIf { it in 1..65535 } ?: 80
        val cPort = cgiPortInput.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
        discoverJob = scope.launch {
            try {
                val found = DesktopCameraDiscovery.probe(ip, dPort, cPort, tcpTimeoutMs = 1_500)
                if (found != null) {
                    attachCamera(found)
                } else {
                    statusMessage = "No NX500 daemon or Reframe 8181 gallery responded at $ip:$dPort"
                }
            } catch (_: CancellationException) {
                // cancelled by user
            } finally {
                isDiscovering = false
                discoverJob = null
            }
        }
    }

    private fun attachCamera(found: DesktopCameraDiscovery.Result.Found) {
        val cam = NxCamera(
            ip = found.ip,
            port = found.port,
            cgiPort = found.cgiPort,
            isReframeOnly = found.isReframeOnly,
        )
        scope.launch {
            cam.probeDaemonCaps(force = true)
            camera = cam
            cameraInfo = found.info
            firmwareProfile = cam.firmwareProfile
            ipInput = found.ip
            daemonPortInput = found.port.toString()
            cgiPortInput = found.cgiPort.toString()
            updateConfig { it.copy(lastIp = found.ip, daemonPort = found.port, cgiPort = found.cgiPort) }
            statusMessage = "${found.info.model ?: "NX500"} @ ${found.ip}:${found.port}"
            daemonInspection = null
            daemonStatus = ""
            refreshOverview()
            if (!cam.isReframeOnly) {
                refreshDaemonInspection()
            }
            loadFolders()
        }
    }

    fun disconnect() {
        stopLiveView()
        stopTether()
        runCatching { capdtmReader?.disconnect() }
        capdtmReader = null
        camera = null
        cameraInfo = null
        overview = null
        capdtmSnapshot = null
        daemonInspection = null
        daemonStatus = ""
        firmwareProfile = FirmwareProfile.UNKNOWN
        folders = emptyList()
        selectedFolder = null
        mediaItems = emptyList()
        selectedMedia.clear()
        thumbCache.clear()
        thumbOrder.clear()
        viewerEntry = null
        viewerBitmap = null
        latestTetherFile = null
        latestTetherBitmap = null
        latestTetherTime = null
        lutState = null
        soundState = null
        statusMessage = strings.statusDisconnected
    }

    fun refreshOverview() {
        val cam = camera ?: return
        scope.launch {
            val ov = runCatching { cam.readOverview(cam.ip, includeShell = !cam.isReframeOnly) }.getOrNull()
            if (ov != null) overview = ov
            if (!cam.isReframeOnly) {
                val reader = capdtmReader?.takeIf { camera === cam } ?: NxCapdtmReader(cam.ip).also { capdtmReader = it }
                val snap = runCatching { reader.read() }.getOrNull()
                if (camera === cam && snap != null) capdtmSnapshot = snap
            }
        }
    }

    fun syncClock() = syncTime()

    fun syncTime() {
        val cam = camera ?: return
        if (cam.isReframeOnly) {
            statusMessage = if (config.lang == AppLang.ZH) "纯 Reframe 8181 模式不支持时间同步。" else "Clock sync requires daemon v2 or SSH."
            return
        }
        scope.launch {
            val wall = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val resultText = if (cam.daemonCaps.timeSync) {
                try {
                    val enc = URLEncoder.encode(wall, "UTF-8").replace("+", "%20")
                    val r = NxHttp.postBytes("${cam.baseUrl}/api/v1/time/sync?wall=$enc", timeoutMs = 5_000)
                    if (r.code in 200..299) {
                        val o = runCatching { MiniJson.parseObject(r.bytes.toString(Charsets.UTF_8)) }.getOrNull()
                        val ok = o?.let { MiniJson.bool(it, "ok") == true } ?: true
                        val msg = o?.let { MiniJson.str(it, "msg") } ?: wall
                        val rtc = o?.let { MiniJson.bool(it, "rtc_synced") }
                        val rtcSuffix = when (rtc) {
                            true -> " (rtc_synced=true)"
                            false -> " (rtc_synced=false)"
                            null -> ""
                        }
                        if (ok) "Clock synced (HTTP): $msg$rtcSuffix" else "Clock sync failed: $msg"
                    } else {
                        val sshRes = NxShell.setTime(cam.ip)
                        if (sshRes.first) "Clock synced (SSH): ${sshRes.second}" else "Clock sync failed: HTTP ${r.code} / ${sshRes.second}"
                    }
                } catch (e: Exception) {
                    val sshRes = NxShell.setTime(cam.ip)
                    if (sshRes.first) "Clock synced (SSH): ${sshRes.second}" else "Clock sync failed: ${sshRes.second}"
                }
            } else {
                val sshRes = NxShell.setTime(cam.ip)
                if (sshRes.first) "Clock synced (SSH): ${sshRes.second}" else "Clock sync failed: ${sshRes.second}"
            }
            statusMessage = resultText
            refreshOverview()
        }
    }

    fun refreshDaemonInspection() {
        val cam = camera ?: return
        if (cam.isReframeOnly) return
        daemonBusy = true
        scope.launch {
            try {
                val info = NxDaemonUpdater.inspect(cam.ip)
                daemonInspection = info
                if (!info.reachable) {
                    daemonStatus = "SSH inspect unavailable: ${info.error ?: "unreachable"}"
                }
            } finally {
                daemonBusy = false
            }
        }
    }

    fun upgradeDaemonToV2() {
        val cam = camera ?: return
        if (cam.isReframeOnly || daemonBusy) return
        daemonBusy = true
        daemonStatus = "Loading bundled ${NxDaemonUpdater.ASSET_NAME}…"
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    javaClass.getResourceAsStream("/${NxDaemonUpdater.ASSET_NAME}")?.use { it.readBytes() }
                }
                if (bytes == null || bytes.isEmpty()) {
                    daemonStatus = "Bundled binary /${NxDaemonUpdater.ASSET_NAME} not found in desktop resources."
                    return@launch
                }
                val res = NxDaemonUpdater.upgradeToV2(
                    camera = cam,
                    binaryBytes = bytes,
                    onStep = { step -> scope.launch(Dispatchers.Main) { daemonStatus = "Step: $step…" } },
                )
                daemonStatus = if (res.rolledBack) {
                    "${res.message} (rolled back to v1)"
                } else {
                    res.message
                }
                firmwareProfile = cam.firmwareProfile
                daemonInspection = NxDaemonUpdater.inspect(cam.ip)
            } finally {
                daemonBusy = false
            }
        }
    }

    fun rollbackDaemonToV1() {
        val cam = camera ?: return
        if (cam.isReframeOnly || daemonBusy) return
        daemonBusy = true
        daemonStatus = "Restoring v1 daemon backup…"
        scope.launch {
            try {
                val res = NxDaemonUpdater.restoreV1(
                    camera = cam,
                    onStep = { step -> scope.launch(Dispatchers.Main) { daemonStatus = "Step: $step…" } },
                )
                daemonStatus = res.message
                firmwareProfile = cam.firmwareProfile
                daemonInspection = NxDaemonUpdater.inspect(cam.ip)
            } finally {
                daemonBusy = false
            }
        }
    }

    // ---- Gallery ----

    fun loadFolders() {
        val cam = camera ?: return
        isLoadingGallery = true
        galleryStatus = ""
        scope.launch {
            try {
                val list = cam.listFolders()
                folders = list
                val chosen = selectedFolder?.takeIf { it in list } ?: list.lastOrNull()
                selectedFolder = chosen
                if (chosen != null) {
                    loadMedia(chosen)
                } else {
                    mediaItems = emptyList()
                }
            } catch (e: Exception) {
                galleryStatus = "Failed to list folders: ${e.message}"
            } finally {
                isLoadingGallery = false
            }
        }
    }

    fun loadMedia(folder: String) {
        val cam = camera ?: return
        selectedFolder = folder
        selectedMedia.clear()
        isLoadingGallery = true
        scope.launch {
            try {
                val items = cam.listMedia(folder)
                mediaItems = items
                galleryStatus = "${items.size} item(s) in $folder"
                // Prefetch thumbnails gently for first batch only, bounded by LRU cap
                val prefetchLimit = minOf(items.size, maxThumbCacheEntries)
                launch(Dispatchers.IO) {
                    for (i in 0 until prefetchLimit) {
                        val entry = items[i]
                        if (camera !== cam || selectedFolder != folder) break
                        if (thumbCache.containsKey(entry.relPath)) continue
                        if (!entry.isPlainImage && !(entry.isRaw && !cam.isReframeOnly && cam.daemonCaps.rawThumb)) continue
                        val bytes = runCatching { cam.fetchThumb(entry.relPath, width = 320, quality = 75) }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val bmp = decodeToImageBitmap(bytes, maxDim = 400)
                            if (bmp != null) {
                                withContext(Dispatchers.Main) {
                                    putThumbCache(entry.relPath, bmp)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                galleryStatus = "Failed to list $folder: ${e.message}"
            } finally {
                isLoadingGallery = false
            }
        }
    }

    fun toggleSelectMedia(relPath: String) {
        if (!selectedMedia.remove(relPath)) selectedMedia.add(relPath)
    }

    fun selectAllMedia() {
        selectedMedia.clear()
        mediaItems.forEach { selectedMedia.add(it.relPath) }
    }

    fun clearSelection() = selectedMedia.clear()

    fun openViewer(entry: MediaEntry) {
        val cam = camera ?: return
        viewerEntry = entry
        viewerBitmap = thumbCache[entry.relPath]
        viewerLoading = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    if (!cam.isReframeOnly && cam.daemonCaps.rawThumb) {
                        cam.fetchLargePreview(entry.relPath)
                    } else if (entry.isPlainImage) {
                        cam.fetchThumb(entry.relPath, width = 1600, quality = 88)
                    } else {
                        null
                    }
                }
                if (bytes != null && viewerEntry?.relPath == entry.relPath) {
                    viewerBitmap = decodeToImageBitmap(bytes, maxDim = 1800) ?: viewerBitmap
                }
            } catch (e: Exception) {
                galleryStatus = "Preview failed: ${e.message}"
            } finally {
                viewerLoading = false
            }
        }
    }

    fun closeViewer() {
        viewerEntry = null
        viewerBitmap = null
        viewerLoading = false
    }

    fun downloadSelected() {
        val cam = camera ?: return
        val targets = mediaItems.filter { it.relPath in selectedMedia }
        if (targets.isEmpty()) return
        downloadEntries(cam, targets)
    }

    fun downloadOne(entry: MediaEntry) {
        val cam = camera ?: return
        downloadEntries(cam, listOf(entry))
    }

    private fun downloadEntries(cam: NxCamera, entries: List<MediaEntry>) {
        val dir = Paths.get(config.downloadDir)
        scope.launch {
            var ok = 0
            for ((idx, entry) in entries.withIndex()) {
                galleryStatus = "Downloading ${idx + 1}/${entries.size}: ${entry.name}…"
                try {
                    withContext(Dispatchers.IO) {
                        AtomicFileWriter.writeStreamed(dir, entry.name) { writeChunk ->
                            cam.downloadMedia(entry, onProgress = { _, _ -> }, onChunk = writeChunk)
                        }
                    }
                    ok++
                } catch (e: Exception) {
                    galleryStatus = "Error saving ${entry.name}: ${e.message}"
                }
            }
            galleryStatus = "${strings.downloadDone} $ok/${entries.size} → $dir"
        }
    }

    fun openDownloadFolder() {
        runCatching {
            val f = File(config.downloadDir)
            if (!f.exists()) f.mkdirs()
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().open(f)
        }
    }

    // ---- Live View ----

    fun startLiveView() {
        val cam = camera ?: return
        if (cam.isReframeOnly) {
            liveStatus = strings.remoteUnsupported
            return
        }
        stopLiveView()
        liveStreaming = true
        liveStatus = "Connecting…"
        liveJob = scope.launch(Dispatchers.IO) {
            val scale = if (liveHighQuality) 1 else 2
            var frames = 0
            var windowStart = System.currentTimeMillis()
            suspend fun recordFrame(bmp: ImageBitmap, label: String) {
                frames++
                val now = System.currentTimeMillis()
                val elapsed = now - windowStart
                val fpsUpdate = if (elapsed >= 1_000L) {
                    val fps = (frames * 1000L / elapsed).toInt()
                    frames = 0
                    windowStart = now
                    fps
                } else null
                withContext(Dispatchers.Main) {
                    liveFrame = bmp
                    liveStatus = label
                    if (fpsUpdate != null) liveFps = fpsUpdate
                }
            }

            try {
                if (cam.daemonCaps.mjpeg) {
                    cam.streamMjpeg(quality = if (liveHighQuality) 72 else 62, fps = 25, scale = scale) { bytes, len ->
                        val slice = if (len == bytes.size) bytes else bytes.copyOf(len)
                        val bmp = decodeToImageBitmap(slice) ?: return@streamMjpeg
                        recordFrame(bmp, "MJPEG")
                    }
                } else {
                    pollNv12Loop(cam) { bmp -> recordFrame(bmp, "NV12") }
                }
            } catch (_: MjpegStream.UnsupportedException) {
                runCatching { pollNv12Loop(cam) { bmp -> recordFrame(bmp, "NV12") } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    liveStatus = "Stream stopped: ${e.message}"
                    liveStreaming = false
                }
            }
        }
    }

    private suspend fun pollNv12Loop(cam: NxCamera, onBmp: suspend (ImageBitmap) -> Unit) {
        var reusablePixels: IntArray? = null
        while (scope.isActive && liveStreaming) {
            val raw = cam.liveView(low = !liveHighQuality)
            val decoded = Nv12Decoder.decodeFast(raw, raw.size, reusablePixels)
            if (decoded != null) {
                reusablePixels = decoded.pixels
                val bmp = argbToImageBitmap(decoded.pixels, decoded.bitmapWidth, decoded.bitmapHeight)
                onBmp(bmp)
            }
            delay(20)
        }
    }

    fun stopLiveView() {
        liveJob?.cancel()
        liveJob = null
        liveStreaming = false
        liveFps = 0
    }

    fun fireShutter(silent: Boolean = false) {
        val cam = camera ?: return
        if (cam.isReframeOnly) return
        scope.launch {
            runCatching { cam.shutter(silent) }
                .onFailure { liveStatus = "Shutter failed: ${it.message}" }
        }
    }

    fun pressKey(keysym: String) {
        val cam = camera ?: return
        if (cam.isReframeOnly) return
        scope.launch {
            runCatching { cam.sendKey(keysym) }
                .onFailure { liveStatus = "Key failed: ${it.message}" }
        }
    }

    fun setLcd(on: Boolean) {
        val cam = camera ?: return
        if (cam.isReframeOnly) return
        scope.launch {
            runCatching { cam.lcd(on) }
                .onFailure { liveStatus = "LCD failed: ${it.message}" }
        }
    }

    // ---- Tether Hot-Folder ----

    fun startTether() {
        val cam = camera ?: return
        stopTether()
        val folder = Paths.get(config.downloadDir)
        val tether = HotFolderTether(
            camera = cam,
            hotFolder = folder,
            mode = config.tetherMode,
            onState = { st -> scope.launch(Dispatchers.Main) { tetherState = st } },
            onLog = { msg -> scope.launch(Dispatchers.Main) { appendTetherLog(msg) } },
            onSaved = { savedPath ->
                scope.launch(Dispatchers.IO) {
                    val file = savedPath.toFile()
                    val ext = file.extension.lowercase()
                    val bmp = if (ext in setOf("jpg", "jpeg", "png", "bmp", "webp")) {
                        // Subsample 28MP tethered JPEGs down to preview size (prevents 112 MB native bitmap spikes!)
                        runCatching { decodeFileSubsampled(file, maxDim = 1280) }.getOrNull()
                    } else null
                    val ts = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
                    withContext(Dispatchers.Main) {
                        latestTetherFile = file
                        latestTetherTime = ts
                        if (bmp != null) latestTetherBitmap = bmp
                    }
                }
            },
        )
        tetherJob = scope.launch(Dispatchers.IO) { tether.run() }
    }

    fun stopTether() {
        tetherJob?.cancel()
        tetherJob = null
        tetherState = TetherState.IDLE
    }

    private fun appendTetherLog(msg: String) {
        val ts = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        tetherLog.add(0, "[$ts] $msg")
        while (tetherLog.size > 120) tetherLog.removeAt(tetherLog.lastIndex)
    }

    // ---- LUT ----

    fun loadLutState() {
        val cam = camera ?: return
        lutBusy = true
        scope.launch {
            try {
                lutState = NxLutRepo.loadState(cam.ip, camera = cam)
                lutStatus = lutState?.error.orEmpty()
            } catch (e: Exception) {
                lutStatus = e.message ?: "LUT load failed"
            } finally {
                lutBusy = false
            }
        }
    }

    fun applyLut(name: String) {
        val cam = camera ?: return
        lutBusy = true
        scope.launch {
            try {
                val res = NxLutRepo.apply(cam.ip, name, strengthPct = lutStrength, camera = cam)
                lutStatus = res.message
                if (res.ok) lutState = NxLutRepo.loadState(cam.ip, camera = cam)
            } finally {
                lutBusy = false
            }
        }
    }

    fun disableLut() {
        val cam = camera ?: return
        lutBusy = true
        scope.launch {
            try {
                val res = NxLutRepo.off(cam.ip, camera = cam)
                lutStatus = res.message
                if (res.ok) lutState = NxLutRepo.loadState(cam.ip, camera = cam)
            } finally {
                lutBusy = false
            }
        }
    }

    // ---- Sound ----

    fun loadSoundState() {
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                soundState = NxSoundRepo.loadState(cam.ip, camera = cam)
                soundStatus = soundState?.error.orEmpty()
            } finally {
                soundBusy = false
            }
        }
    }

    fun previewPreset(id: String) {
        val bytes = ShutterSoundPresets.wavBytes(id)
        soundPlayer.playWav(bytes) { err -> soundStatus = "Audio error: $err" }
    }

    fun pushPreset(id: String) {
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                val res = NxSoundRepo.upload(cam.ip, ShutterSoundPresets.wavBytes(id), camera = cam)
                soundStatus = res.message
                if (res.ok) soundState = NxSoundRepo.loadState(cam.ip, camera = cam)
            } finally {
                soundBusy = false
            }
        }
    }

    fun importSoundFile(file: File) {
        val bytes = runCatching { file.readBytes() }.getOrElse { e ->
            soundStatus = "Read failed: ${e.message}"
            return
        }
        if (bytes.size > NxSoundRepo.MAX_SOUND_BYTES) {
            soundStatus = "File exceeds 512 KB (${bytes.size / 1024} KB)"
            return
        }
        val fmt = NxSoundRepo.detectFormat(bytes)
        if (fmt == null) {
            soundStatus = "Invalid audio format (requires OggS or RIFF..WAVE)"
            return
        }
        if (fmt == NxSoundRepo.SoundFormat.WAV) {
            soundPlayer.playWav(bytes) { soundStatus = "Preview failed: $it" }
        } else {
            soundStatus = strings.soundOggNotice
        }
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                val res = NxSoundRepo.upload(cam.ip, bytes, camera = cam)
                soundStatus = res.message
                if (res.ok) soundState = NxSoundRepo.loadState(cam.ip, camera = cam)
            } finally {
                soundBusy = false
            }
        }
    }

    fun testSoundOnCamera() {
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                soundStatus = NxSoundRepo.testOnCamera(cam.ip, camera = cam).message
            } finally {
                soundBusy = false
            }
        }
    }

    fun resetSoundToStock() {
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                val res = NxSoundRepo.resetToStock(cam.ip, camera = cam)
                soundStatus = res.message
                if (res.ok) soundState = NxSoundRepo.loadState(cam.ip, camera = cam)
            } finally {
                soundBusy = false
            }
        }
    }

    fun setEshutterEnabled(enabled: Boolean) {
        val cam = camera ?: return
        soundBusy = true
        scope.launch {
            try {
                val res = NxSoundRepo.setEshutterEnabled(cam.ip, enabled, camera = cam)
                soundStatus = res.message
                if (res.ok) soundState = NxSoundRepo.loadState(cam.ip, camera = cam)
            } finally {
                soundBusy = false
            }
        }
    }

    fun shutdown() {
        stopLiveView()
        stopTether()
        runCatching { capdtmReader?.disconnect() }
        capdtmReader = null
        soundPlayer.stop()
    }

    private fun putThumbCache(key: String, bmp: ImageBitmap) {
        thumbOrder.remove(key)
        thumbOrder.addLast(key)
        thumbCache[key] = bmp
        while (thumbOrder.size > maxThumbCacheEntries) {
            val oldest = thumbOrder.removeFirst()
            thumbCache.remove(oldest)
        }
    }

    /**
     * Decodes encoded JPEG/PNG bytes into a Compose [ImageBitmap], eagerly closing the native
     * Skia [SkiaImage] wrapper after rasterizing so off-heap Skia caches don't balloon.
     * Optional [maxDim] downsamples oversized images to keep heap & native RAM bounded.
     */
    private fun decodeToImageBitmap(bytes: ByteArray, maxDim: Int = 0): ImageBitmap? = runCatching {
        if (maxDim > 0 && bytes.size > 512 * 1024) {
            ByteArrayInputStream(bytes).use { bis ->
                val iis = ImageIO.createImageInputStream(bis) ?: return@use null
                return@runCatching decodeStreamSubsampled(iis, maxDim)
            }
        }
        val img = SkiaImage.makeFromEncoded(bytes)
        try {
            val outW = img.width
            val outH = img.height
            if (outW <= 0 || outH <= 0) return@runCatching null
            val bmp = SkiaBitmap()
            bmp.allocPixels(ImageInfo(outW, outH, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
            img.readPixels(bmp)
            bmp.setImmutable()
            bmp.asComposeImageBitmap()
        } finally {
            img.close()
        }
    }.getOrNull()

    private fun decodeFileSubsampled(file: File, maxDim: Int): ImageBitmap? = runCatching {
        val iis = ImageIO.createImageInputStream(file) ?: return@runCatching null
        decodeStreamSubsampled(iis, maxDim)
    }.getOrNull()

    private fun decodeStreamSubsampled(iis: ImageInputStream, maxDim: Int): ImageBitmap? = iis.use { stream ->
        val readers = ImageIO.getImageReaders(stream)
        if (!readers.hasNext()) return@use null
        val reader = readers.next()
        try {
            reader.input = stream
            val w = reader.getWidth(0)
            val h = reader.getHeight(0)
            val longest = maxOf(w, h)
            var sub = 1
            while (longest / sub > maxDim && sub < 16) sub *= 2
            val param: ImageReadParam = reader.defaultReadParam
            if (sub > 1) param.setSourceSubsampling(sub, sub, 0, 0)
            val bi: BufferedImage = reader.read(0, param)
            val bw = bi.width
            val bh = bi.height
            val pixels = IntArray(bw * bh)
            bi.getRGB(0, 0, bw, bh, pixels, 0, bw)
            argbToImageBitmap(pixels, bw, bh)
        } finally {
            reader.dispose()
        }
    }

    private fun argbToImageBitmap(argb: IntArray, width: Int, height: Int): ImageBitmap {
        val buf = ByteBuffer.allocate(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asIntBuffer().put(argb, 0, width * height)
        val bmp = SkiaBitmap()
        bmp.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
        bmp.installPixels(bmp.imageInfo, buf.array(), width * 4)
        bmp.setImmutable()
        return bmp.asComposeImageBitmap()
    }
}
