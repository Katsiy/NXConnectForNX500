/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import com.nxwa.nxconnect.data.MiniJson
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * A newly written photo/video file pushed by the camera v2 daemon over
 * `GET /api/v1/fs/events` (Server-Sent Events, backed by exFAT inotify `IN_CLOSE_WRITE`).
 */
data class PhotoEvent(
    val id: Long,
    val dir: String,
    val name: String,
    val size: Long,
    val mtime: Long,
    val kind: String,
) {
    val relPath: String get() = if (dir.isEmpty()) name else "$dir/$name"
    val stem: String get() = name.substringBeforeLast('.', name)
    val isJpeg: Boolean get() = kind.equals("jpg", ignoreCase = true)
    val isRaw: Boolean get() = kind.equals("srw", ignoreCase = true) || kind.equals("raw", ignoreCase = true)
    val isVideo: Boolean get() = kind.equals("video", ignoreCase = true)
}

/** Transfer filter mode for automatic shot-to-phone sync. */
enum class AutoTransferMode(val prefValue: String) {
    JPG_ONLY("jpg_only"),
    JPG_AND_RAW("jpg_and_raw"),
    PREVIEW_ONLY("preview_only"),
    ;

    fun matches(event: PhotoEvent): Boolean = when (this) {
        JPG_ONLY -> event.isJpeg
        JPG_AND_RAW -> event.isJpeg || event.isRaw
        PREVIEW_ONLY -> event.isJpeg || event.isRaw
    }

    companion object {
        fun fromPref(value: String?): AutoTransferMode =
            entries.firstOrNull { it.prefValue == value } ?: JPG_ONLY
    }
}

/**
 * Pure-JVM Server-Sent Events (SSE) client & parser for camera photo notifications.
 */
object PhotoEventStream {

    /** Thrown when the camera daemon does not expose `/api/v1/fs/events` (404/501/503). */
    class UnsupportedException(val statusCode: Int, message: String) : IOException(message)

    /**
     * Bounded LRU deduplicator preventing duplicate saves across SSE reconnects or
     * JPG+SRW paired shots in [AutoTransferMode.PREVIEW_ONLY] mode.
     */
    class Deduplicator(private val maxEntries: Int = 512) {
        private val seen = LinkedHashSet<String>()

        @Synchronized
        fun markIfNew(event: PhotoEvent, mode: AutoTransferMode): Boolean {
            val key = if (mode == AutoTransferMode.PREVIEW_ONLY) {
                "preview:${event.dir}/${event.stem}"
            } else {
                "file:${event.relPath}:${event.size}"
            }
            if (!seen.add(key)) return false
            while (seen.size > maxEntries) {
                val it = seen.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return true
        }

        @Synchronized
        fun clear() {
            seen.clear()
        }
    }

    /**
     * Connects to the SSE endpoint [url] and invokes [onEvent] for each `event: photo`
     * until cancelled or the server closes the stream.
     *
     * Camera daemon sends `: keepalive\n\n` every 15s, so [readTimeoutMs] defaults to 35s
     * to detect silent Wi-Fi drops cleanly without false timeouts.
     */
    suspend fun stream(
        url: String,
        lastEventId: Long? = null,
        binder: HttpBinder = HttpBinder.None,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 35_000,
        onConnected: () -> Unit = {},
        onEvent: suspend (PhotoEvent) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val conn = NxHttp.openStream(url, connectTimeoutMs, readTimeoutMs, binder)
        conn.setRequestProperty("Accept", "text/event-stream")
        conn.setRequestProperty("Cache-Control", "no-cache")
        if (lastEventId != null && lastEventId > 0L) {
            conn.setRequestProperty("Last-Event-ID", lastEventId.toString())
        }
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        try {
            val code = conn.responseCode
            if (code == 404 || code == 501 || code == 503) {
                throw UnsupportedException(code, "Photo events endpoint unavailable (HTTP $code)")
            }
            if (code !in 200..299) {
                throw NxException("Photo events stream HTTP $code: $url")
            }
            onConnected()
            parseEvents(
                input = conn.inputStream,
                isActive = { currentCoroutineContext().isActive },
                onEvent = onEvent,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedException) {
            throw e
        } catch (e: NxException) {
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Photo events stream cancelled", e)
            }
            throw NxException("Photo events stream error: ${e.message}", e)
        } finally {
            cancelHandle?.dispose()
            runCatching { conn.disconnect() }
        }
    }

    /** Pure SSE stream parser exposed internally for deterministic JVM unit tests. */
    internal suspend fun parseEvents(
        input: InputStream,
        isActive: suspend () -> Boolean = { true },
        onComment: (String) -> Unit = {},
        onEvent: suspend (PhotoEvent) -> Unit,
    ) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 4096)
        var eventId: Long? = null
        var eventName: String? = null
        val dataLines = StringBuilder()

        while (isActive()) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) {
                if (dataLines.isNotEmpty()) {
                    val type = eventName ?: "photo"
                    if (type == "photo") {
                        parsePhotoJson(dataLines.toString(), eventId)?.let { onEvent(it) }
                    }
                }
                eventId = null
                eventName = null
                dataLines.setLength(0)
                continue
            }
            if (line.startsWith(":")) {
                onComment(line.substring(1).trim())
                continue
            }
            val colon = line.indexOf(':')
            val field = if (colon >= 0) line.substring(0, colon) else line
            val rawVal = if (colon >= 0) line.substring(colon + 1) else ""
            val value = if (rawVal.startsWith(" ")) rawVal.substring(1) else rawVal
            when (field) {
                "id" -> eventId = value.trim().toLongOrNull()
                "event" -> eventName = value.trim()
                "data" -> {
                    if (dataLines.isNotEmpty()) dataLines.append('\n')
                    dataLines.append(value)
                }
            }
        }
    }

    internal fun parsePhotoJson(json: String, fallbackId: Long? = null): PhotoEvent? = try {
        val o = MiniJson.parseObject(json)
        val name = MiniJson.str(o, "name")?.takeIf { it.isNotEmpty() } ?: return null
        val dir = MiniJson.str(o, "dir") ?: ""
        val id = MiniJson.long(o, "id") ?: fallbackId ?: 0L
        val size = MiniJson.long(o, "size") ?: 0L
        val mtime = MiniJson.long(o, "mtime") ?: 0L
        val kind = MiniJson.str(o, "kind") ?: guessKind(name)
        PhotoEvent(id = id, dir = dir, name = name, size = size, mtime = mtime, kind = kind)
    } catch (_: Exception) {
        null
    }

    private fun guessKind(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "jpg"
        "srw", "dng", "raw" -> "srw"
        "mp4", "mov", "avi" -> "video"
        else -> "other"
    }
}
