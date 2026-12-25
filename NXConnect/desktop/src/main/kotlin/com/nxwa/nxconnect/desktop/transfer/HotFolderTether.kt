/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.transfer

import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.net.AutoTransferMode
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.PhotoEvent
import com.nxwa.nxconnect.net.PhotoEventStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.nio.file.Path

enum class TetherState {
    IDLE,
    CONNECTING,
    WATCHING_SSE,
    WATCHING_POLLING,
}

/**
 * Watches the camera for newly captured photos and saves them atomically into a local hot-folder
 * compatible with Lightroom Classic / Capture One Watched Folders.
 *
 * Uses v2 daemon SSE (`/api/v1/fs/events`) with `Last-Event-ID` reconnect backoff when supported,
 * and falls back cleanly to directory polling on v1 daemons or pure Reframe 8181 cameras.
 */
class HotFolderTether(
    private val camera: NxCamera,
    private val hotFolder: Path,
    private val mode: AutoTransferMode,
    private val onState: (TetherState) -> Unit,
    private val onLog: (String) -> Unit,
    private val onSaved: (Path) -> Unit = {},
) {
    private val deduplicator = PhotoEventStream.Deduplicator(512)
    private var lastEventId: Long? = null

    suspend fun run() {
        deduplicator.clear()
        val useSse = !camera.isReframeOnly && camera.daemonCaps.fsEvents
        if (useSse) {
            runSseLoop()
        } else {
            runPollingLoop()
        }
    }

    private suspend fun runSseLoop() {
        var backoffMs = 1_500L
        while (currentCoroutineContext().isActive) {
            onState(TetherState.CONNECTING)
            try {
                camera.streamPhotoEvents(
                    lastEventId = lastEventId,
                    onConnected = {
                        backoffMs = 1_500L
                        onState(TetherState.WATCHING_SSE)
                        onLog("SSE connected (${camera.ip})")
                    },
                    onEvent = { event ->
                        if (event.id > 0L) lastEventId = event.id
                        handleEvent(event)
                    },
                )
            } catch (e: CancellationException) {
                onState(TetherState.IDLE)
                throw e
            } catch (e: PhotoEventStream.UnsupportedException) {
                onLog("SSE unsupported (HTTP ${e.statusCode}); switching to polling")
                runPollingLoop()
                return
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) throw CancellationException("Cancelled", e)
                onLog("SSE interrupted: ${e.message} (retrying in ${backoffMs / 1000}s)")
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(12_000L)
            }
        }
        onState(TetherState.IDLE)
    }

    private suspend fun runPollingLoop() {
        onState(TetherState.WATCHING_POLLING)
        val known = HashSet<String>()
        // Baseline current files so enabling tether only downloads *new* shots
        runCatching {
            val latestFolder = camera.listFolders().lastOrNull()
            if (latestFolder != null) {
                camera.listMedia(latestFolder).forEach { known += it.relPath }
            }
        }
        onLog("Polling baseline ready (${known.size} existing file(s))")

        while (currentCoroutineContext().isActive) {
            delay(3_000L)
            try {
                val folder = camera.listFolders().lastOrNull() ?: continue
                val items = camera.listMedia(folder)
                for (entry in items) {
                    if (!known.add(entry.relPath)) continue
                    val kind = when {
                        entry.isRaw -> "srw"
                        entry.isVideo -> "video"
                        else -> "jpg"
                    }
                    handleEvent(
                        PhotoEvent(
                            id = 0L,
                            dir = entry.folder,
                            name = entry.name,
                            size = entry.size.coerceAtLeast(0L),
                            mtime = 0L,
                            kind = kind,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                onState(TetherState.IDLE)
                throw e
            } catch (e: Exception) {
                onLog("Poll error: ${e.message}")
            }
        }
        onState(TetherState.IDLE)
    }

    private suspend fun handleEvent(event: PhotoEvent) {
        if (!mode.matches(event)) return
        if (!deduplicator.markIfNew(event, mode)) return

        try {
            val savedPath = if (mode == AutoTransferMode.PREVIEW_ONLY) {
                val previewBytes = if (!camera.isReframeOnly && camera.daemonCaps.rawThumb) {
                    camera.fetchLargePreview(event.relPath)
                } else {
                    camera.fetchThumb(event.relPath)
                }
                val outName = event.stem + "_preview.jpg"
                AtomicFileWriter.writeBytes(hotFolder, outName, previewBytes)
            } else {
                val entry = MediaEntry(folder = event.dir, name = event.name, size = event.size)
                AtomicFileWriter.writeStreamed(hotFolder, event.name) { writeChunk ->
                    camera.downloadMedia(entry, onProgress = { _, _ -> }, onChunk = writeChunk)
                }
            }
            onLog("Saved ${savedPath.fileName}")
            onSaved(savedPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLog("Failed ${event.name}: ${e.message}")
        }
    }
}
