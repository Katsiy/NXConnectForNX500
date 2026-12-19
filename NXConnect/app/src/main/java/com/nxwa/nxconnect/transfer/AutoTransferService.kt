/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.net.AutoTransferMode
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.PhotoEvent
import com.nxwa.nxconnect.net.PhotoEventStream
import com.nxwa.nxconnect.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that listens to the camera's `GET /api/v1/fs/events` SSE stream
 * and automatically downloads newly shot photos into the phone's gallery / Downloads.
 */
class AutoTransferService : Service() {

    data class State(
        val running: Boolean = false,
        val connected: Boolean = false,
        val mode: AutoTransferMode = AutoTransferMode.JPG_ONLY,
        val transferredCount: Int = 0,
        val failedCount: Int = 0,
        val lastPhotoName: String? = null,
        val lastError: String? = null,
        val activeFileName: String? = null,
        val activeBytesDone: Long = 0L,
        val activeBytesTotal: Long = -1L,
        val speedBytesPerSec: Long = 0L,
        val queuedCount: Int = 0,
    ) {
        val progressPercent: Int
            get() = if (activeBytesTotal > 0L) {
                ((activeBytesDone * 100L) / activeBytesTotal).toInt().coerceIn(0, 100)
            } else {
                -1
            }
    }

    companion object {
        private const val CHANNEL_ID = "nx_auto_transfer"
        private const val NOTIF_ID = 4212
        private const val ACTION_START = "com.nxwa.nxconnect.AUTO_TRANSFER_START"
        private const val ACTION_STOP = "com.nxwa.nxconnect.AUTO_TRANSFER_STOP"
        private const val EXTRA_MODE = "mode"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state.asStateFlow()

        fun start(ctx: Context, mode: AutoTransferMode) {
            val intent = Intent(ctx, AutoTransferService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.prefValue)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context) {
            if (!_state.value.running) return
            val intent = Intent(ctx, AutoTransferService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { ctx.startService(intent) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var nm: NotificationManager

    private val queue = Channel<PhotoEvent>(Channel.UNLIMITED)
    private val pendingCount = AtomicInteger(0)
    private val dedup = PhotoEventStream.Deduplicator()
    private var streamJob: Job? = null
    private var workerJob: Job? = null

    @Volatile
    private var currentMode: AutoTransferMode = AutoTransferMode.JPG_ONLY

    @Volatile
    private var lastEventId: Long? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        val mode = AutoTransferMode.fromPref(intent?.getStringExtra(EXTRA_MODE))
        currentMode = mode
        _state.update { it.copy(running = true, mode = mode, lastError = null) }

        startForeground(
            NOTIF_ID,
            buildNotification(getString(R.string.auto_transfer_notif_listening_fmt, modeLabel(mode))),
        )

        if (workerJob?.isActive != true) {
            workerJob = scope.launch { runDownloadWorker() }
        }
        if (streamJob?.isActive != true) {
            streamJob = scope.launch { runSseLoop() }
        } else {
            updateNotification(currentStatusNotifText())
        }

        return START_NOT_STICKY
    }

    private suspend fun runSseLoop() {
        var backoffMs = 1_000L
        while (scope.isActive) {
            val cam = NxApp.camera
            if (cam == null) {
                NxApp.log("边拍边传：相机已断开，自动停止")
                shutdown()
                return
            }
            try {
                cam.streamPhotoEvents(
                    lastEventId = lastEventId,
                    onConnected = {
                        backoffMs = 1_000L
                        _state.update { it.copy(connected = true, lastError = null) }
                        updateNotification(currentStatusNotifText())
                        NxApp.log("边拍边传：SSE 已连接（mode=${currentMode.prefValue}, lastId=${lastEventId ?: "tail"}）")
                    },
                    onEvent = { ev ->
                        if (ev.id > 0L) lastEventId = ev.id
                        val mode = currentMode
                        if (mode.matches(ev) && dedup.markIfNew(ev, mode)) {
                            if (queue.trySend(ev).isSuccess) {
                                val q = pendingCount.incrementAndGet()
                                _state.update { it.copy(queuedCount = q) }
                            }
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: PhotoEventStream.UnsupportedException) {
                val msg = getString(R.string.auto_transfer_notif_unsupported)
                NxApp.log("边拍边传不可用：${e.message}")
                _state.update { it.copy(connected = false, lastError = msg) }
                shutdown()
                return
            } catch (e: Exception) {
                _state.update { it.copy(connected = false, lastError = e.message) }
                updateNotification(getString(R.string.auto_transfer_notif_reconnecting))
                NxApp.log("边拍边传：连接中断，${backoffMs}ms 后重连（${e.message}）")
            }
            delay(backoffMs)
            backoffMs = (backoffMs * 2L).coerceAtMost(8_000L)
        }
    }

    private suspend fun runDownloadWorker() {
        for (ev in queue) {
            val remainingAfterStart = pendingCount.decrementAndGet().coerceAtLeast(0)
            val cam = NxApp.camera ?: break
            val mode = currentMode
            val initialTotal = if (mode == AutoTransferMode.PREVIEW_ONLY) -1L else ev.size
            _state.update {
                it.copy(
                    activeFileName = ev.name,
                    activeBytesDone = 0L,
                    activeBytesTotal = initialTotal,
                    speedBytesPerSec = 0L,
                    queuedCount = remainingAfterStart,
                )
            }
            updateNotification(
                text = getString(R.string.auto_transfer_notif_downloading_fmt, ev.name),
                progress = if (initialTotal > 0L) 0 else -1,
                max = 100,
                indeterminate = initialTotal <= 0L,
            )
            val ok = downloadOne(cam, ev, mode)
            if (ok) {
                _state.update {
                    it.copy(
                        transferredCount = it.transferredCount + 1,
                        lastPhotoName = ev.name,
                        lastError = null,
                        activeFileName = null,
                        activeBytesDone = 0L,
                        activeBytesTotal = -1L,
                        speedBytesPerSec = 0L,
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        failedCount = it.failedCount + 1,
                        activeFileName = null,
                        activeBytesDone = 0L,
                        activeBytesTotal = -1L,
                        speedBytesPerSec = 0L,
                    )
                }
            }
            updateNotification(currentStatusNotifText())
        }
    }

    private suspend fun downloadOne(cam: NxCamera, ev: PhotoEvent, mode: AutoTransferMode): Boolean {
        val displayName = if (mode == AutoTransferMode.PREVIEW_ONLY) {
            "${ev.stem}_preview.jpg"
        } else {
            ev.name
        }
        val target = try {
            MediaStoreWriter.createImageTarget(this, displayName)
        } catch (e: Exception) {
            NxApp.log("边拍边传创建目标失败 $displayName：${e.message}")
            _state.update { it.copy(lastError = e.message) }
            return false
        }

        return try {
            val tStart = System.currentTimeMillis()
            if (mode == AutoTransferMode.PREVIEW_ONLY) {
                val bytes = cam.fetchLargePreview(ev.relPath)
                target.output?.write(bytes)
                val elapsedMs = (System.currentTimeMillis() - tStart).coerceAtLeast(1L)
                val spd = bytes.size * 1000L / elapsedMs
                _state.update {
                    it.copy(
                        activeBytesDone = bytes.size.toLong(),
                        activeBytesTotal = bytes.size.toLong(),
                        speedBytesPerSec = spd,
                    )
                }
            } else {
                val entry = MediaEntry(folder = ev.dir, name = ev.name, size = ev.size)
                var lastUiMs = 0L
                var lastNotifMs = 0L
                cam.downloadMedia(
                    entry = entry,
                    onProgress = { done, total ->
                        val now = System.currentTimeMillis()
                        val effectiveTotal = if (total > 0L) total else ev.size
                        val elapsedMs = (now - tStart).coerceAtLeast(1L)
                        val spd = done * 1000L / elapsedMs
                        if (now - lastUiMs >= 200L || (effectiveTotal > 0L && done >= effectiveTotal)) {
                            lastUiMs = now
                            _state.update {
                                it.copy(
                                    activeBytesDone = done,
                                    activeBytesTotal = effectiveTotal,
                                    speedBytesPerSec = spd,
                                )
                            }
                        }
                        if (now - lastNotifMs >= 700L) {
                            lastNotifMs = now
                            if (effectiveTotal > 0L) {
                                val pct = ((done * 100L) / effectiveTotal).toInt().coerceIn(0, 100)
                                updateNotification(
                                    text = getString(
                                        R.string.auto_transfer_sub_receiving_fmt,
                                        ev.name,
                                        pct,
                                        formatSpeed(spd),
                                    ),
                                    progress = pct,
                                    max = 100,
                                    indeterminate = false,
                                )
                            } else {
                                updateNotification(
                                    text = getString(R.string.auto_transfer_notif_downloading_fmt, ev.name),
                                    progress = 0,
                                    max = 100,
                                    indeterminate = true,
                                )
                            }
                        }
                    },
                    onChunk = { buf, len -> target.output?.write(buf, 0, len) },
                )
            }
            MediaStoreWriter.finish(this, target)
            NxApp.log("边拍边传完成 ${ev.name} → ${target.displayPath}")
            true
        } catch (e: Exception) {
            MediaStoreWriter.abort(this, target)
            NxApp.log("边拍边传失败 ${ev.name}：${e.message}")
            _state.update { it.copy(lastError = e.message) }
            false
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> "%.1f MB/s".format(bytesPerSec / 1024.0 / 1024.0)
        bytesPerSec >= 1024L -> "%d KB/s".format(bytesPerSec / 1024L)
        else -> "%d B/s".format(bytesPerSec.coerceAtLeast(0L))
    }

    private fun currentStatusNotifText(): String {
        val s = _state.value
        val last = s.lastPhotoName
        return if (s.transferredCount > 0 && last != null) {
            getString(R.string.auto_transfer_notif_synced_fmt, s.transferredCount, last)
        } else {
            getString(R.string.auto_transfer_notif_listening_fmt, modeLabel(s.mode))
        }
    }

    private fun modeLabel(mode: AutoTransferMode): String = when (mode) {
        AutoTransferMode.JPG_ONLY -> getString(R.string.auto_transfer_mode_jpg)
        AutoTransferMode.JPG_AND_RAW -> getString(R.string.auto_transfer_mode_jpg_raw)
        AutoTransferMode.PREVIEW_ONLY -> getString(R.string.auto_transfer_mode_preview)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.auto_transfer_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.auto_transfer_notif_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
        text: String,
        progress: Int = -1,
        max: Int = 100,
        indeterminate: Boolean = false,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AutoTransferService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(
                this,
                android.R.drawable.ic_menu_close_clear_cancel,
            ),
            getString(R.string.auto_transfer_stop),
            stopIntent,
        ).build()

        b.setContentTitle(getString(R.string.auto_transfer_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(stopAction)

        if (indeterminate) {
            b.setProgress(0, 0, true)
        } else if (progress >= 0) {
            b.setProgress(max, progress.coerceIn(0, max), false)
        } else {
            b.setProgress(0, 0, false)
        }
        return b.build()
    }

    private fun updateNotification(
        text: String,
        progress: Int = -1,
        max: Int = 100,
        indeterminate: Boolean = false,
    ) {
        try {
            nm.notify(NOTIF_ID, buildNotification(text, progress, max, indeterminate))
        } catch (_: Exception) {
            // Ignore when POST_NOTIFICATIONS is denied
        }
    }

    private fun shutdown() {
        streamJob?.cancel()
        workerJob?.cancel()
        queue.close()
        pendingCount.set(0)
        _state.update {
            it.copy(
                running = false,
                connected = false,
                activeFileName = null,
                activeBytesDone = 0L,
                activeBytesTotal = -1L,
                speedBytesPerSec = 0L,
                queuedCount = 0,
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        nm.cancel(NOTIF_ID)
        stopSelf()
    }

    override fun onDestroy() {
        pendingCount.set(0)
        _state.update {
            it.copy(
                running = false,
                connected = false,
                activeFileName = null,
                activeBytesDone = 0L,
                activeBytesTotal = -1L,
                speedBytesPerSec = 0L,
                queuedCount = 0,
            )
        }
        scope.cancel()
        super.onDestroy()
    }
}
