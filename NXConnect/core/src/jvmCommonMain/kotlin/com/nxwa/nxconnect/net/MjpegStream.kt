/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Pure-JVM `multipart/x-mixed-replace` MJPEG stream client & parser.
 *
 * Fast path: parses each part's `Content-Length` header and reads exact JPEG frame bytes
 * directly into a reusable [ByteArray] buffer (zero per-frame heap churn at 20+ fps).
 * Fallback path: if a server omits `Content-Length`, scans for SOI (`FF D8`)..EOI (`FF D9`).
 */
object MjpegStream {

    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024
    private const val MAX_HEADER_LINES = 16

    /** Exception indicating the MJPEG endpoint is unsupported (404/503) so caller should fall back to v1 NV12. */
    class UnsupportedException(val statusCode: Int, message: String) : IOException(message)

    /**
     * Connects to [url] and invokes [onFrame] for every JPEG frame until cancelled or stream ends.
     *
     * Note: the [ByteArray] passed to [onFrame] is reused on the next frame; callers that hand it
     * to another thread must copy the slice `0 until length` or decode synchronously inside [onFrame].
     */
    suspend fun stream(
        url: String,
        binder: HttpBinder = HttpBinder.None,
        connectTimeoutMs: Int = 4_000,
        readTimeoutMs: Int = 5_000,
        onFrame: suspend (bytes: ByteArray, length: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val conn = NxHttp.openStream(url, connectTimeoutMs, readTimeoutMs, binder)
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val cancelHandle = job?.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        try {
            val code = conn.responseCode
            if (code == 404 || code == 501 || code == 503) {
                throw UnsupportedException(code, "MJPEG endpoint unavailable (HTTP $code)")
            }
            if (code !in 200..299) {
                throw NxException("MJPEG stream HTTP $code: $url")
            }
            val input = BufferedInputStream(conn.inputStream, 32 * 1024)
            parseFrames(input, isActive = { currentCoroutineContext().isActive }, onFrame = onFrame)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedException) {
            throw e
        } catch (e: NxException) {
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw CancellationException("MJPEG stream cancelled", e)
            throw NxException("MJPEG stream error: ${e.message}", e)
        } finally {
            cancelHandle?.dispose()
            runCatching { conn.disconnect() }
        }
    }

    /** Pure stream parser exposed internally for deterministic JVM unit tests. */
    internal suspend fun parseFrames(
        input: InputStream,
        isActive: suspend () -> Boolean = { true },
        onFrame: suspend (bytes: ByteArray, length: Int) -> Unit,
    ) {
        var frameBuf = ByteArray(64 * 1024)
        val lineBuf = ByteArrayOutputStream(128)

        while (isActive()) {
            // 1) Seek to part boundary line starting with "--"
            var line: String?
            do {
                line = readHeaderLine(input, lineBuf) ?: return
            } while (!line.startsWith("--"))

            // End-of-stream closing boundary ("--boundary--")
            if (line.endsWith("--") && line.length > 4) return

            // 2) Read part headers until blank line
            var contentLength = -1
            var headerLines = 0
            while (headerLines++ < MAX_HEADER_LINES) {
                val h = readHeaderLine(input, lineBuf) ?: return
                if (h.isEmpty()) break
                val colon = h.indexOf(':')
                if (colon > 0 && h.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = h.substring(colon + 1).trim().toIntOrNull() ?: -1
                }
            }

            // 3) Read JPEG payload
            if (contentLength in 1..MAX_FRAME_BYTES) {
                if (frameBuf.size < contentLength) {
                    frameBuf = ByteArray(nextPow2(contentLength))
                }
                readFully(input, frameBuf, contentLength)
                if (isJpeg(frameBuf, contentLength)) {
                    onFrame(frameBuf, contentLength)
                }
            } else if (contentLength < 0) {
                // Fallback when Content-Length is omitted: scan FF D8 .. FF D9
                val len = readJpegByMarkers(input, lineBuf)
                if (len <= 0) return
                val bytes = lineBuf.toByteArray()
                if (isJpeg(bytes, len)) {
                    onFrame(bytes, len)
                }
            }
        }
    }

    private fun readHeaderLine(input: InputStream, scratch: ByteArrayOutputStream): String? {
        scratch.reset()
        var prev = -1
        var count = 0
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (count == 0) null else scratch.toString("ISO-8859-1").trimEnd('\r')
            }
            if (b == '\n'.code) {
                return scratch.toString("ISO-8859-1").trimEnd('\r')
            }
            if (count < 512) scratch.write(b)
            prev = b
            count++
            if (count > 2048 && prev == '\r'.code) return ""
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray, length: Int) {
        var off = 0
        while (off < length) {
            val n = input.read(dst, off, length - off)
            if (n < 0) throw EOFException("Unexpected EOF in MJPEG frame ($off/$length)")
            off += n
        }
    }

    private fun readJpegByMarkers(input: InputStream, out: ByteArrayOutputStream): Int {
        out.reset()
        var prev = -1
        // Find FF D8
        while (true) {
            val b = input.read()
            if (b < 0) return -1
            if (prev == 0xFF && b == 0xD8) {
                out.write(0xFF)
                out.write(0xD8)
                break
            }
            prev = b
        }
        prev = -1
        while (out.size() < MAX_FRAME_BYTES) {
            val b = input.read()
            if (b < 0) return -1
            out.write(b)
            if (prev == 0xFF && b == 0xD9) return out.size()
            prev = b
        }
        return -1
    }

    private fun isJpeg(buf: ByteArray, len: Int): Boolean =
        len >= 4 && buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte()

    private fun nextPow2(n: Int): Int {
        var v = 64 * 1024
        while (v < n && v < MAX_FRAME_BYTES) v = v shl 1
        return v.coerceAtLeast(n)
    }
}
