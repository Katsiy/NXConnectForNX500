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
package com.nxwa.nxconnect.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.media.Nv12Decoder
import com.nxwa.nxconnect.net.MjpegStream
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxHttp
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 高性能 NV12 实时取景视图：双线程零分配流水线 + 双缓冲 Bitmap。
 *
 * 管线架构：
 *  - **Fetch 协程（IO）**：复用双 `ReusableBuffer` 零分配直读 HTTP Keep-Alive 帧流，
 *    读完立即把缓冲推给解码端并发起下一帧请求，网络传输与解码完全并行。
 *  - **Decode 协程（Default）**：按 2×2 无分支快路径解码（低画质直接输出 360×240 原生半分辨率，
 *    由 GPU 双线性平滑放大，减少 75% CPU 计算与像素拷贝），写入后台 Bitmap 后原子切换指针。
 *  - **主线程 `onDraw`**：只做单次硬件加速 `canvas.drawBitmap`，无像素拷贝、零阻塞。
 */
class LiveViewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    companion object {
        private const val MAX_CONSECUTIVE_FAILURES = 6
        private const val DEFAULT_OSD_W = 720
        private const val DEFAULT_OSD_H = 480
    }

    private data class RawFrame(
        val buffer: NxHttp.ReusableBuffer,
        val length: Int,
        val lowRequested: Boolean,
    )

    @Volatile
    var lowQuality: Boolean = false

    var osdFrameW: Int = DEFAULT_OSD_W
        set(value) {
            if (value <= 0 || value == field) return
            field = value
            updateViewport()
        }

    var osdFrameH: Int = DEFAULT_OSD_H
        set(value) {
            if (value <= 0 || value == field) return
            field = value
            updateViewport()
        }

    /** 请求起点的最小间隔；正常模式为 0ms（释放相机硬件帧率上限），叠加模式按需轻度节流。 */
    @Volatile
    var minFrameIntervalMs: Long = 0L
        set(value) {
            require(value >= 0L)
            field = value
        }

    var onStatus: ((String) -> Unit)? = null
    var onStopped: ((String) -> Unit)? = null

    var onViewportChanged: ((RectF, Boolean) -> Unit)? = null
        set(value) {
            field = value
            updateViewport()
        }

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    @Volatile
    private var frontBitmap: Bitmap? = null

    @Volatile
    private var displaySourceW: Int = 0

    @Volatile
    private var displaySourceH: Int = 0

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val destination = RectF()

    val isRunning: Boolean get() = job?.isActive == true

    var liveFps: Double = 0.0
        private set

    /** 截取当前取景帧副本（可供 LUT 预览使用）。 */
    fun captureCurrentFrame(): Bitmap? {
        val bmp = frontBitmap ?: return null
        if (bmp.isRecycled) return null
        return runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
    }

    fun start() {
        if (isRunning) return
        val previous = job
        job = scope.launch {
            previous?.join()
            val camera = NxApp.camera
            if (camera == null) {
                stop(context.getString(R.string.lv_not_connected))
                return@launch
            }

            if (!camera.hasProbedCaps) {
                camera.probeDaemonCaps()
            }

            if (camera.daemonCaps.mjpeg) {
                val fellBack = runMjpegPipeline(camera)
                if (!fellBack) return@launch
            }

            runNv12Pipeline(camera)
        }
    }

    /**
     * v2 守护进程 NEON MJPEG 连续流管线：
     *  - IO 协程全速排空 TCP 接收缓冲并投入 `Channel.CONFLATED`（只保留最新一帧，绝不积压旧帧）；
     *  - Default 协程异步解码 JPEG（复用 `inBitmap` 双缓冲零 GC），主线程零阻塞渲染；
     *  - HQ 走 720×480 `q=68`（~11 KB/帧），LQ 走 360×240 `q=62` `scale=2`（~4.5 KB/帧，超低延迟）。
     *
     * @return true 表示端点不可用（404/503），调用方应回落到 v1 NV12 管线。
     */
    private suspend fun runMjpegPipeline(camera: NxCamera): Boolean {
        var failures = 0
        var fellBack = false

        try {
            while (scope.isActive) {
                val wantLow = lowQuality
                val q = if (wantLow) 62 else 68
                val scale = if (wantLow) 2 else 1
                val fpsTarget = if (minFrameIntervalMs > 0L) {
                    (1000L / minFrameIntervalMs).toInt().coerceIn(5, 25)
                } else {
                    if (wantLow) 30 else 25
                }
                var qualityChanged = false
                val latestJpeg = Channel<ByteArray>(Channel.CONFLATED)

                try {
                    coroutineScope {
                        val decodeJob = launch(Dispatchers.Default) {
                            var backBitmap: Bitmap? = null
                            var frames = 0
                            var lastFpsAt = SystemClock.elapsedRealtime()
                            var firstFrame = true

                            for (jpegBytes in latestJpeg) {
                                val opts = BitmapFactory.Options().apply {
                                    inMutable = true
                                    inPreferredConfig = Bitmap.Config.ARGB_8888
                                    val reuse = backBitmap
                                    if (reuse != null && !reuse.isRecycled && reuse !== frontBitmap) {
                                        inBitmap = reuse
                                    }
                                }
                                val decoded = try {
                                    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                                } catch (_: IllegalArgumentException) {
                                    opts.inBitmap = null
                                    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                                } ?: continue

                                decoded.density = Bitmap.DENSITY_NONE
                                val prevFront = frontBitmap
                                val dispW = decoded.width * scale
                                val dispH = decoded.height * scale
                                val geomChanged = displaySourceW != dispW || displaySourceH != dispH
                                displaySourceW = dispW
                                displaySourceH = dispH
                                frontBitmap = decoded
                                backBitmap = if (prevFront != null && !prevFront.isRecycled &&
                                    prevFront.isMutable && prevFront !== decoded &&
                                    prevFront.width == decoded.width && prevFront.height == decoded.height
                                ) {
                                    prevFront
                                } else {
                                    null
                                }

                                if (geomChanged) {
                                    withContext(Dispatchers.Main.immediate) { updateViewport() }
                                }
                                postInvalidate()

                                frames++
                                val now = SystemClock.elapsedRealtime()
                                val window = now - lastFpsAt
                                if (firstFrame || geomChanged || window >= 1000L) {
                                    val fps = frames * 1000.0 / window.coerceAtLeast(1L)
                                    val qLabel = context.getString(
                                        if (wantLow) R.string.quality_lq else R.string.quality_hq,
                                    )
                                    val status = "$qLabel · MJPEG · " + String.format(Locale.US, "%.1f fps", fps)
                                    withContext(Dispatchers.Main.immediate) {
                                        liveFps = fps
                                        onStatus?.invoke(status)
                                    }
                                    frames = 0
                                    lastFpsAt = now
                                    firstFrame = false
                                }
                            }
                        }

                        try {
                            camera.streamMjpeg(quality = q, fps = fpsTarget, scale = scale) { bytes, length ->
                                if (lowQuality != wantLow) {
                                    qualityChanged = true
                                    throw QualitySwitchException()
                                }
                                failures = 0
                                latestJpeg.trySend(bytes.copyOf(length))
                            }
                        } finally {
                            latestJpeg.close()
                        }
                        decodeJob.join()
                    }
                    // 正常 EOF，轻等后重连
                    if (!qualityChanged) delay(120L)
                } catch (_: QualitySwitchException) {
                    continue
                } catch (e: MjpegStream.UnsupportedException) {
                    NxApp.log("MJPEG 端点不可用（HTTP ${e.statusCode}），回落到 v1 NV12")
                    fellBack = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    val reason = context.getString(
                        R.string.lv_request_failed_fmt,
                        e.message ?: e.javaClass.simpleName,
                    )
                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        withContext(Dispatchers.Main.immediate) { stop(reason) }
                        return false
                    }
                    withContext(Dispatchers.Main.immediate) {
                        onStatus?.invoke(
                            context.getString(
                                R.string.lv_retrying_fmt,
                                "$failures/$MAX_CONSECUTIVE_FAILURES",
                            ),
                        )
                    }
                    NxApp.log(reason)
                    delay(250L)
                } finally {
                    latestJpeg.close()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            NxApp.log("MJPEG 取景异常：${t.javaClass.simpleName}: ${t.message}")
            runCatching {
                com.nxwa.nxconnect.CrashLog.record(NxApp.ctx(), "LiveViewView-MJPEG", t)
            }
            stop(context.getString(R.string.lv_stopped_error_fmt, t.javaClass.simpleName))
        }
        return fellBack
    }

    private class QualitySwitchException : Exception()

    private suspend fun runNv12Pipeline(camera: NxCamera) {
            // 双缓冲池：2 个 ReusableBuffer 在 Fetch 与 Decode 之间循环流转，零大对象分配
            val freeBuffers = Channel<NxHttp.ReusableBuffer>(2)
            freeBuffers.trySend(NxHttp.ReusableBuffer(520 * 1024))
            freeBuffers.trySend(NxHttp.ReusableBuffer(520 * 1024))
            val filledFrames = Channel<RawFrame>(1)

            try {
                coroutineScope {
                    // ---- 1) 解码与双缓冲绘制协程（后台 Default 线程） ----
                    val decodeJob = launch(Dispatchers.Default) {
                        var pixelBuf: IntArray? = null
                        var backBitmap: Bitmap? = null
                        var frames = 0
                        var lastFpsAt = SystemClock.elapsedRealtime()
                        var firstFrame = true
                        var decodeFailures = 0

                        for (raw in filledFrames) {
                            val decoded = try {
                                Nv12Decoder.decodeFast(raw.buffer.data, raw.length, pixelBuf)
                            } finally {
                                // 解码完成（或失败）立即归还字节缓冲给网络协程
                                freeBuffers.trySend(raw.buffer)
                            }

                            if (decoded == null) {
                                decodeFailures++
                                val reason = context.getString(R.string.lv_unrecognized_frame, "${raw.length} B")
                                if (decodeFailures >= MAX_CONSECUTIVE_FAILURES) {
                                    withContext(Dispatchers.Main.immediate) { stop(reason) }
                                    break
                                }
                                withContext(Dispatchers.Main.immediate) { onStatus?.invoke(reason) }
                                continue
                            }

                            decodeFailures = 0
                            pixelBuf = decoded.pixels

                            val bw = decoded.bitmapWidth
                            val bh = decoded.bitmapHeight
                            val curBack = backBitmap
                            val targetBmp = if (curBack == null || curBack.isRecycled ||
                                curBack.width != bw || curBack.height != bh || curBack === frontBitmap
                            ) {
                                Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                                    .apply { density = Bitmap.DENSITY_NONE }
                            } else {
                                curBack
                            }

                            targetBmp.setPixels(decoded.pixels, 0, bw, 0, 0, bw, bh)

                            val prevFront = frontBitmap
                            val geomChanged = displaySourceW != decoded.displayWidth ||
                                displaySourceH != decoded.displayHeight
                            displaySourceW = decoded.displayWidth
                            displaySourceH = decoded.displayHeight

                            // 原子交换前后台 Bitmap，主线程直接绘制新帧
                            frontBitmap = targetBmp
                            backBitmap = if (prevFront != null && !prevFront.isRecycled &&
                                prevFront.width == bw && prevFront.height == bh && prevFront !== targetBmp
                            ) {
                                prevFront
                            } else {
                                null
                            }

                            if (geomChanged) {
                                withContext(Dispatchers.Main.immediate) { updateViewport() }
                            }
                            postInvalidate()

                            frames++
                            val now = SystemClock.elapsedRealtime()
                            val window = now - lastFpsAt
                            if (firstFrame || geomChanged || window >= 1000L) {
                                val fps = frames * 1000.0 / window.coerceAtLeast(1L)
                                val q = context.getString(
                                    if (decoded.spec.low) R.string.quality_lq else R.string.quality_hq,
                                )
                                val status = "$q · " + String.format(Locale.US, "%.1f fps", fps)
                                withContext(Dispatchers.Main.immediate) {
                                    liveFps = fps
                                    onStatus?.invoke(status)
                                }
                                frames = 0
                                lastFpsAt = now
                                firstFrame = false
                            }
                        }
                    }

                    // ---- 2) 网络拉帧协程（IO 线程，全速流水线） ----
                    val fetchJob = launch(Dispatchers.IO) {
                        var failures = 0
                        try {
                            while (isActive) {
                                check(NxApp.camera === camera) { "Camera connection changed" }
                                val started = SystemClock.elapsedRealtime()
                                val wantLow = lowQuality
                                val buf = freeBuffers.receive()
                                val len = try {
                                    camera.liveViewInto(low = wantLow, target = buf)
                                } catch (e: CancellationException) {
                                    freeBuffers.trySend(buf)
                                    throw e
                                } catch (e: Exception) {
                                    freeBuffers.trySend(buf)
                                    failures++
                                    val reason = context.getString(
                                        R.string.lv_request_failed_fmt,
                                        e.message ?: e.javaClass.simpleName,
                                    )
                                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                                        withContext(Dispatchers.Main.immediate) { stop(reason) }
                                        break
                                    }
                                    withContext(Dispatchers.Main.immediate) {
                                        onStatus?.invoke(
                                            context.getString(
                                                R.string.lv_retrying_fmt,
                                                "$failures/$MAX_CONSECUTIVE_FAILURES",
                                            ),
                                        )
                                    }
                                    NxApp.log(reason)
                                    pace(started, 250L)
                                    continue
                                }

                                coroutineContext.ensureActive()
                                check(NxApp.camera === camera) { "Camera connection changed" }

                                if (len <= 0) {
                                    freeBuffers.trySend(buf)
                                    failures = 0
                                    withContext(Dispatchers.Main.immediate) {
                                        onStatus?.invoke(context.getString(R.string.lv_unavailable))
                                    }
                                    pace(started, 250L)
                                    continue
                                }

                                failures = 0
                                // 若解码端积压了上一帧，丢弃旧帧保持最低延迟，并归还其缓冲
                                val stale = filledFrames.tryReceive().getOrNull()
                                if (stale != null) freeBuffers.trySend(stale.buffer)
                                filledFrames.send(RawFrame(buf, len, wantLow))
                                pace(started)
                            }
                        } finally {
                            filledFrames.close()
                        }
                    }

                    fetchJob.join()
                    decodeJob.join()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                NxApp.log("取景线程异常：${t.javaClass.simpleName}: ${t.message}")
                runCatching {
                    com.nxwa.nxconnect.CrashLog.record(NxApp.ctx(), "LiveViewView", t)
                }
                stop(context.getString(R.string.lv_stopped_error_fmt, t.javaClass.simpleName))
            } finally {
                filledFrames.close()
                freeBuffers.close()
            }
    }

    private suspend fun pace(started: Long, retryDelay: Long = 0L) {
        val wait = maxOf(retryDelay, minFrameIntervalMs - (SystemClock.elapsedRealtime() - started))
        if (wait > 0L) delay(wait)
    }

    fun stop(reason: String? = null) {
        job?.cancel()
        if (reason != null) onStopped?.invoke(reason)
    }

    suspend fun stopAndJoin() {
        val previous = job
        stop()
        previous?.join()
        if (job === previous) job = null
    }

    private fun updateViewport() {
        val sourceW = if (displaySourceW > 0) displaySourceW else osdFrameW
        val sourceH = if (displaySourceH > 0) displaySourceH else osdFrameH
        val availableW = width - paddingLeft - paddingRight
        val availableH = height - paddingTop - paddingBottom
        if (availableW <= 0 || availableH <= 0) {
            destination.setEmpty()
        } else {
            val scale = minOf(availableW.toFloat() / sourceW, availableH.toFloat() / sourceH)
            val w = sourceW * scale
            val h = sourceH * scale
            val left = paddingLeft + (availableW - w) / 2f
            val top = paddingTop + (availableH - h) / 2f
            destination.set(left, top, left + w, top + h)
        }
        val compatible = sourceW.toLong() * osdFrameH == sourceH.toLong() * osdFrameW
        onViewportChanged?.invoke(RectF(destination), compatible)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateViewport()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!scope.isActive) scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        updateViewport()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val bmp = frontBitmap ?: return
        if (!bmp.isRecycled && !destination.isEmpty) {
            canvas.drawBitmap(bmp, null, destination, paint)
        }
    }

    override fun onDetachedFromWindow() {
        stop()
        scope.cancel()
        frontBitmap = null
        super.onDetachedFromWindow()
    }
}
