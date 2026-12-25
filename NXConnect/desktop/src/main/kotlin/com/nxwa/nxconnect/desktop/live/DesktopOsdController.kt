/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.live

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.nxwa.nxconnect.net.CameraProfile
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxOsd
import com.nxwa.nxconnect.net.NxOsdValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Desktop OSD (camera LCD mirror) polling & compositing controller.
 *
 * Mirrors the camera UI overlay via `POST /api/v1/osd/get?z=1` (zlib) or raw fallback
 * through [NxCamera.osd], validates every tile strictly via [NxOsdValidator], maintains
 * persistent raw + colorkeyed RGBA canvases (`720x480` on NX1/NX500, `800x480` on NX300),
 * and publishes double-buffered Skia [ImageBitmap] frames with zero main-thread blocking.
 *
 * Protocol invariants:
 * - Always sends **exactly 120** (`NxOsd.MAX_BLOCKS`) 8-char lowercase hex hashes to prevent
 *   uninitialized-stack reads or buffer overflow in the daemon's `last_hashs[120]`.
 * - Pure black `(R=0, G=0, B=0)` is colorkeyed to transparent alpha (`A=0`); near-black
 *   pixels such as `(1,0,0)` are preserved as opaque (`A=255`).
 * - Incremental hash baseline is never cleared on empty HTTP bodies, 0-block frames, or
 *   retryable network errors; only on [reset], new camera session, or frame-size change.
 */
class DesktopOsdController(
    private val idleIntervalMs: Long = 1_400L,
    private val activeIntervalMs: Long = 220L,
    private val burstWindowMs: Long = 2_400L,
    private val retryDelayMs: Long = 400L,
) {
    /** Latest composited transparent OSD frame, or null before first non-empty frame. */
    var frame by mutableStateOf<ImageBitmap?>(null)
        private set

    var frameWidth by mutableStateOf(CameraProfile.NEW_FRAME_W)
        private set

    var frameHeight by mutableStateOf(CameraProfile.FRAME_H)
        private set

    var isRunning by mutableStateOf(false)
        private set

    var hasCompleteFrame by mutableStateOf(false)
        private set

    var fps by mutableStateOf(0)
        private set

    var status by mutableStateOf("")
        private set

    var lastChangedBlocks by mutableStateOf(0)
        private set

    var usingZlib by mutableStateOf(false)
        private set

    @Volatile
    private var burstUntilMs: Long = 0L

    private val resetPending = AtomicBoolean(false)
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    private var workerScope: CoroutineScope? = null
    private var pollJob: Job? = null

    // Persistent worker-thread state (never mutated on the UI thread)
    private var canvasW = CameraProfile.NEW_FRAME_W
    private var canvasH = CameraProfile.FRAME_H
    private var rawCanvas = NxOsd.newCanvas(canvasW, canvasH)
    private var rgbaPixels = IntArray(canvasW * canvasH)
    private val hashes = IntArray(NxOsd.MAX_BLOCKS)
    private val received = BooleanArray(NxOsd.MAX_BLOCKS)

    // Double-buffered Skia backing storage so Compose never draws a bitmap mid-write
    private var imageInfo = ImageInfo(canvasW, canvasH, ColorType.BGRA_8888, ColorAlphaType.PREMUL)
    private var backBytes = arrayOf(ByteArray(canvasW * canvasH * 4), ByteArray(canvasW * canvasH * 4))
    private var backBitmaps = arrayOf(createSkiaBitmap(imageInfo), createSkiaBitmap(imageInfo))
    private var backIndex = 0

    private val blockCount: Int
        get() = (canvasW / CameraProfile.BLOCK_W) * (canvasH / CameraProfile.BLOCK_H)

    /** Accelerate polling temporarily after a remote key press or touch click. */
    fun pokeBurst() {
        burstUntilMs = System.currentTimeMillis() + burstWindowMs
        wakeChannel.trySend(Unit)
    }

    /** Start incremental OSD mirroring for [camera]. Safe to call repeatedly. */
    fun start(camera: NxCamera, modelHint: String? = null) {
        if (camera.isReframeOnly) {
            status = "OSD unavailable in Pure Reframe mode"
            return
        }
        stop()

        val profile = CameraProfile.of(modelHint ?: camera.profile.model)
        usingZlib = camera.daemonCaps.osdZ
        isRunning = true
        status = "Waiting for OSD…"
        fps = 0
        lastChangedBlocks = 0

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        workerScope = scope
        pollJob = scope.launch {
            resetBuffersLocked(profile.osdFrameW, profile.osdFrameH)
            withContext(Dispatchers.Main) {
                frameWidth = profile.osdFrameW
                frameHeight = profile.osdFrameH
                hasCompleteFrame = false
                frame = null
            }

            var frameCounter = 0
            var windowStart = System.currentTimeMillis()
            var firstFrameReceived = false
            burstUntilMs = System.currentTimeMillis() + burstWindowMs

            while (isActive) {
                try {
                    if (resetPending.getAndSet(false)) {
                        resetBuffersLocked(canvasW, canvasH)
                        withContext(Dispatchers.Main) {
                            hasCompleteFrame = false
                            frame = null
                        }
                    }

                    // Always send exactly 120 hashes (daemon last_hashs[120] invariant)
                    val hashsParam = NxOsd.buildHashsParam(hashes, NxOsd.MAX_BLOCKS)
                    val raw = camera.osd(hashsParam)
                    if (!isActive) break

                    if (raw.isEmpty()) {
                        // Camera not emitting OSD yet; preserve hashes and retry softly
                        withContext(Dispatchers.Main) {
                            if (!firstFrameReceived) status = "OSD standby…"
                        }
                        waitNextTick(retryDelayMs)
                        continue
                    }

                    val parsed = withContext(Dispatchers.Default) {
                        NxOsdValidator.parseStrict(raw)
                    }
                    if (!isActive) break

                    val changed = parsed.blocks.size
                    if (changed > 0) {
                        val published = withContext(Dispatchers.Default) {
                            applyFrameAndRender(parsed)
                        }
                        firstFrameReceived = true
                        frameCounter++
                        val now = System.currentTimeMillis()
                        val elapsed = now - windowStart
                        val fpsUpdate = if (elapsed >= 1_000L) {
                            val value = (frameCounter * 1_000L / elapsed).toInt()
                            frameCounter = 0
                            windowStart = now
                            value
                        } else {
                            null
                        }
                        val completeNow = (0 until blockCount).all { received[it] }
                        val wNow = canvasW
                        val hNow = canvasH
                        val zNow = camera.daemonCaps.osdZ
                        withContext(Dispatchers.Main) {
                            frame = published
                            frameWidth = wNow
                            frameHeight = hNow
                            hasCompleteFrame = completeNow
                            lastChangedBlocks = changed
                            usingZlib = zNow
                            status = if (zNow) "OSD zlib" else "OSD raw"
                            if (fpsUpdate != null) fps = fpsUpdate
                        }
                    } else {
                        // Zero dirty blocks: keep canvas & hashes untouched
                        val now = System.currentTimeMillis()
                        if (now - windowStart >= 1_500L) {
                            val value = (frameCounter * 1_000L / (now - windowStart)).toInt()
                            frameCounter = 0
                            windowStart = now
                            withContext(Dispatchers.Main) {
                                fps = value
                                lastChangedBlocks = 0
                            }
                        }
                    }

                    val interval = if (System.currentTimeMillis() < burstUntilMs) {
                        activeIntervalMs
                    } else {
                        idleIntervalMs
                    }
                    waitNextTick(interval)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NxOsd.OsdParseException) {
                    withContext(Dispatchers.Main) {
                        status = "OSD frame skipped: ${e.message?.take(48)}"
                    }
                    waitNextTick(retryDelayMs)
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        status = "OSD retry: ${e.message?.take(48)}"
                    }
                    waitNextTick(retryDelayMs)
                }
            }
        }
    }

    /** Stop polling and cancel any in-flight OSD request. */
    fun stop() {
        pollJob?.cancel()
        pollJob = null
        workerScope?.cancel()
        workerScope = null
        isRunning = false
        fps = 0
        lastChangedBlocks = 0
        while (wakeChannel.tryReceive().isSuccess) Unit
    }

    /** Force a full-frame refresh on the next poll without restarting the coroutine. */
    fun reset() {
        resetPending.set(true)
        hasCompleteFrame = false
        frame = null
        pokeBurst()
    }

    /**
     * Apply validated dirty tiles onto both [rawCanvas] (protocol state via [NxOsd.Frame.applyTo])
     * and [rgbaPixels] (display buffer with strict pure-black colorkeying), then pack into the
     * inactive double-buffered Skia [ImageBitmap] and return it for atomic UI swap.
     */
    private fun applyFrameAndRender(parsed: NxOsd.Frame): ImageBitmap {
        if (parsed.frameW != canvasW || parsed.frameH != canvasH) {
            resetBuffersLocked(parsed.frameW, parsed.frameH)
        }

        val w = canvasW
        val bw = parsed.blockW
        val bh = parsed.blockH

        // 1. Update display RGBA IntArray with strict black colorkey (R=G=B=0 -> A=0)
        for ((index, block) in parsed.blocks) {
            val src = block.rgba
            var p = 0
            for (row in 0 until bh) {
                val dy = block.y + row
                if (dy < 0 || dy >= canvasH) {
                    p += bw * 4
                    continue
                }
                var dstIdx = dy * w + block.x
                for (col in 0 until bw) {
                    val r = src[p].toInt() and 0xFF
                    val g = src[p + 1].toInt() and 0xFF
                    val b = src[p + 2].toInt() and 0xFF
                    p += 4
                    // Threshold strictly 0: RGB=(1,0,0) remains visible.
                    rgbaPixels[dstIdx++] = if (r == 0 && g == 0 && b == 0) {
                        0x00000000
                    } else {
                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            if (index in received.indices) received[index] = true
        }

        // 2. Keep protocol canvas & incremental hashes in sync via NxOsd helpers
        parsed.applyTo(rawCanvas)
        parsed.updateHashes(hashes)

        // 3. Copy IntArray into the back byte buffer (little-endian ARGB int -> BGRA_8888 bytes)
        val slot = backIndex
        backIndex = 1 - backIndex
        val byteBuf = ByteBuffer.wrap(backBytes[slot]).order(ByteOrder.LITTLE_ENDIAN)
        byteBuf.asIntBuffer().put(rgbaPixels, 0, w * canvasH)

        val skiaBmp = backBitmaps[slot]
        skiaBmp.installPixels(imageInfo, backBytes[slot], w * 4)
        return skiaBmp.asComposeImageBitmap()
    }

    private fun resetBuffersLocked(w: Int, h: Int) {
        if (w != canvasW || h != canvasH) {
            canvasW = w
            canvasH = h
            rawCanvas = NxOsd.newCanvas(w, h)
            rgbaPixels = IntArray(w * h)
            imageInfo = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.PREMUL)
            backBytes = arrayOf(ByteArray(w * h * 4), ByteArray(w * h * 4))
            backBitmaps = arrayOf(createSkiaBitmap(imageInfo), createSkiaBitmap(imageInfo))
            backIndex = 0
        } else {
            rawCanvas.fill(0)
            rgbaPixels.fill(0)
        }
        hashes.fill(0)
        received.fill(false)
    }

    private suspend fun waitNextTick(delayMs: Long) {
        withTimeoutOrNull(delayMs.coerceAtLeast(16L)) {
            wakeChannel.receive()
        }
    }

    private fun createSkiaBitmap(info: ImageInfo): SkiaBitmap =
        SkiaBitmap().apply { allocPixels(info) }
}
