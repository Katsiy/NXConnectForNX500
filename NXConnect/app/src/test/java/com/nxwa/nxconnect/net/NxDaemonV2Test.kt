/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import com.nxwa.nxconnect.lut.NxLutCodec
import com.nxwa.nxconnect.lut.NxLutRepo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.zip.Deflater
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM integration tests for v2 daemon capabilities, MJPEG streaming,
 * zlib OSD decompression, fast DCIM JSON listing, SRW RAW thumbnails,
 * HTTP Metol LUT management, and HTTP wall-clock sync.
 */
class NxDaemonV2Test {

    private fun fakeJpeg(tag: Byte): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), tag, 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())

    private fun deflateZlib(raw: ByteArray): ByteArray {
        val def = Deflater(Deflater.BEST_SPEED)
        def.setInput(raw)
        def.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!def.finished()) {
            val n = def.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        def.end()
        return out.toByteArray()
    }

    @Test
    fun capsNegotiatesV2AndFallsBackToV1On404() = runBlocking {
        val srv = FakeHttpServer { req ->
            if (req.path == "/api/v1/caps") {
                FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"version":2,"daemon":"nx-rc-v2","mjpeg":true,"osd_z":true,"fs_api":true,"raw_thumb":true,"lut":true,"time_sync":true}"""
                        .toByteArray(),
                )
            } else {
                FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val camV2 = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            val caps = camV2.probeDaemonCaps()
            assertTrue(caps.isV2)
            assertTrue(caps.mjpeg)
            assertTrue(caps.osdZ)
            assertTrue(caps.fsApi)
            assertTrue(caps.rawThumb)
            assertTrue(caps.lut)
            assertTrue(caps.timeSync)
            assertEquals(listOf("MJPEG", "OSD-Z", "RAW", "LUT"), caps.shortFeatureList())
        } finally {
            srv.stop()
        }

        val legacy = FakeHttpServer { FakeHttpServer.Response(code = 404) }.start()
        try {
            val camV1 = NxCamera("127.0.0.1", port = legacy.port, cgiPort = legacy.port)
            val v1Caps = camV1.probeDaemonCaps()
            assertFalse(v1Caps.isV2)
            assertFalse(v1Caps.mjpeg)
            assertFalse(v1Caps.rawThumb)
        } finally {
            legacy.stop()
        }
    }

    @Test
    fun mjpegStreamParsesMultipartFramesWithContentLengthAndWithout() = runBlocking {
        val f1 = fakeJpeg(0x11)
        val f2 = fakeJpeg(0x22)
        val withLen = ByteArrayOutputStream().apply {
            write("--nxframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${f1.size}\r\n\r\n".toByteArray())
            write(f1)
            write("\r\n--nxframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${f2.size}\r\n\r\n".toByteArray())
            write(f2)
            write("\r\n--nxframe--\r\n".toByteArray())
        }.toByteArray()

        val got1 = mutableListOf<ByteArray>()
        MjpegStream.parseFrames(ByteArrayInputStream(withLen)) { buf, len ->
            got1 += buf.copyOf(len)
        }
        assertEquals(2, got1.size)
        assertArrayEquals(f1, got1[0])
        assertArrayEquals(f2, got1[1])

        // Without Content-Length (SOI..EOI scan fallback)
        val noLen = ByteArrayOutputStream().apply {
            write("--nxframe\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
            write(f1)
            write("\r\n--nxframe--\r\n".toByteArray())
        }.toByteArray()
        val got2 = mutableListOf<ByteArray>()
        MjpegStream.parseFrames(ByteArrayInputStream(noLen)) { buf, len ->
            got2 += buf.copyOf(len)
        }
        assertEquals(1, got2.size)
        assertArrayEquals(f1, got2[0])
    }

    @Test
    fun mjpegStreamHttpEndToEnd() = runBlocking {
        val f1 = fakeJpeg(0x33)
        val f2 = fakeJpeg(0x44)
        val body = ByteArrayOutputStream().apply {
            write("--nxframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${f1.size}\r\n\r\n".toByteArray())
            write(f1)
            write("\r\n--nxframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${f2.size}\r\n\r\n".toByteArray())
            write(f2)
            write("\r\n--nxframe--\r\n".toByteArray())
        }.toByteArray()

        val srv = FakeHttpServer { req ->
            if (req.path == "/api/v1/liveview/mjpeg") {
                FakeHttpServer.Response(
                    code = 200,
                    contentType = "multipart/x-mixed-replace; boundary=nxframe",
                    body = body,
                )
            } else {
                FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            val received = mutableListOf<ByteArray>()
            cam.streamMjpeg(quality = 75, fps = 25) { buf, len ->
                received += buf.copyOf(len)
            }
            assertEquals(2, received.size)
            assertArrayEquals(f1, received[0])
            assertArrayEquals(f2, received[1])
        } finally {
            srv.stop()
        }
    }

    @Test
    fun osdZlibDecompressesTransparently() = runBlocking {
        val rawOsd = ByteArray(16_384) { (it % 17).toByte() }
        val compressed = deflateZlib(rawOsd)
        var sawZParam = false

        val srv = FakeHttpServer { req ->
            when (req.path) {
                "/api/v1/caps" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"version":2,"osd_z":true}""".toByteArray(),
                )
                "/api/v1/osd/get" -> {
                    sawZParam = req.query["z"] == "1"
                    FakeHttpServer.Response(
                        code = 200,
                        contentType = "application/octet-stream",
                        headers = mapOf("X-OSD-Encoding" to "zlib"),
                        body = compressed,
                    )
                }
                else -> FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            cam.probeDaemonCaps()
            val inflated = cam.osd()
            assertTrue(sawZParam)
            assertArrayEquals(rawOsd, inflated)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun fsDirlistAndSrwThumbAndTimeSyncWorkOverV2() = runBlocking {
        val srwSmall = fakeJpeg(0x55)
        val srwLarge = fakeJpeg(0x66)
        var syncedWall: String? = null

        val srv = FakeHttpServer { req ->
            when (req.path) {
                "/api/v1/caps" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"version":2,"fs_api":true,"raw_thumb":true,"time_sync":true}""".toByteArray(),
                )
                "/api/v1/fs/dirlist" -> {
                    val p = req.query["p"].orEmpty()
                    val json = if (p == "100PHOTO") {
                        """{"ok":true,"path":"100PHOTO","dirs":[],"files":[{"name":"SAM_4627.SRW","size":45600000,"mtime":1734500000},{"name":"SAM_4627.JPG","size":8123456,"mtime":1734500000}]}"""
                    } else {
                        """{"ok":true,"path":"","dirs":["100PHOTO"],"files":[]}"""
                    }
                    FakeHttpServer.Response(code = 200, contentType = "application/json", body = json.toByteArray())
                }
                "/api/v1/fs/thumb" -> {
                    val bytes = if (req.query["size"] == "large") srwLarge else srwSmall
                    FakeHttpServer.Response(code = 200, contentType = "image/jpeg", body = bytes)
                }
                "/api/v1/time/sync" -> {
                    syncedWall = req.query["wall"]
                    FakeHttpServer.Response(
                        code = 200,
                        contentType = "application/json",
                        body = """{"ok":true,"msg":"2026-12-18 01:23:45"}""".toByteArray(),
                    )
                }
                else -> FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            cam.probeDaemonCaps()

            assertEquals(listOf("100PHOTO"), cam.listFolders())
            val media = cam.listMedia("100PHOTO")
            assertEquals(2, media.size)
            val srw = media.first { it.isRaw }
            assertEquals(45_600_000L, srw.size)
            assertTrue(srw.modified != null)

            assertArrayEquals(srwSmall, cam.fetchThumb("100PHOTO/SAM_4627.SRW", width = 320))
            assertArrayEquals(srwLarge, cam.fetchLargePreview("100PHOTO/SAM_4627.SRW"))

            val (ok, msg) = cam.syncTimeHttp("2026-12-18 01:23:45")
            assertTrue(ok)
            assertEquals("2026-12-18 01:23:45", msg)
            assertEquals("2026-12-18 01:23:45", syncedWall)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun metolLutHttpFastPathEndToEnd() = runBlocking {
        val dummySlot = ByteArray(NxLutCodec.SLOT_BYTES) { 0x42 }
        var appliedName: String? = null
        var appliedStrength: String? = null

        val srv = FakeHttpServer { req ->
            when (req.path) {
                "/api/v1/caps" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"version":2,"lut":true}""".toByteArray(),
                )
                "/api/v1/lut/state" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"supported":true,"active":"strength:portra400@70%","stock":true,"standard":[{"name":"portra400","fav":true},{"name":"velvia50","fav":false}],"vlog":["log_cine"],"trash":["old.bin"]}"""
                        .toByteArray(),
                )
                "/api/v1/lut/file" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/octet-stream",
                    headers = mapOf("X-LUT-Format" to "bin"),
                    body = dummySlot,
                )
                "/api/v1/lut/apply" -> {
                    appliedName = req.query["name"]
                    appliedStrength = req.query["strength"]
                    FakeHttpServer.Response(
                        code = 200,
                        contentType = "application/json",
                        body = """{"ok":true,"msg":"OK applied"}""".toByteArray(),
                    )
                }
                else -> FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = srv.port, cgiPort = srv.port)
            cam.probeDaemonCaps()

            val state = NxLutRepo.loadState("127.0.0.1", camera = cam)
            assertTrue(state.supported)
            assertTrue(state.stockPresent)
            assertEquals("portra400", state.activeBaseName)
            assertEquals(2, state.standard.size)
            assertTrue(state.standard[0].favorite)
            assertTrue(state.standard[0].active)
            assertEquals(listOf("log_cine"), state.vlog.map { it.name })
            assertEquals(listOf("old.bin"), state.trashFiles)

            val dl = NxLutRepo.downloadLutSlot("127.0.0.1", "portra400", NxLutRepo.Domain.STANDARD, camera = cam)
            assertArrayEquals(dummySlot, dl)

            val res = NxLutRepo.apply("127.0.0.1", "portra400", 80, camera = cam)
            assertTrue(res.ok)
            assertEquals("portra400", appliedName)
            assertEquals("80", appliedStrength)
        } finally {
            srv.stop()
        }

        // Verify POST body length on /api/v1/lut/upload using raw ServerSocket
        val rawSrv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val uploadedBytes = java.util.concurrent.atomic.AtomicInteger(0)
        val worker = thread(isDaemon = true) {
            repeat(2) {
                val sock = runCatching { rawSrv.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val inp = s.getInputStream()
                    val hdr = ByteArrayOutputStream()
                    var prev = 0
                    while (true) {
                        val b = inp.read()
                        if (b < 0) break
                        hdr.write(b)
                        prev = (prev shl 8) or (b and 0xFF)
                        if (prev == 0x0D0A0D0A) break
                    }
                    val reqText = hdr.toString("ISO-8859-1")
                    val cl = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
                        .find(reqText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    if (cl > 0) {
                        val buf = ByteArray(cl)
                        var off = 0
                        while (off < cl) {
                            val n = inp.read(buf, off, cl - off)
                            if (n < 0) break
                            off += n
                        }
                        uploadedBytes.set(off)
                    }
                    val body = if (reqText.contains("/api/v1/caps")) {
                        """{"version":2,"lut":true}"""
                    } else {
                        """{"ok":true,"msg":"uploaded"}"""
                    }.toByteArray()
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(resp.toByteArray())
                    s.getOutputStream().write(body)
                    s.getOutputStream().flush()
                }
            }
        }
        try {
            val cam = NxCamera("127.0.0.1", port = rawSrv.localPort, cgiPort = rawSrv.localPort)
            cam.probeDaemonCaps()
            val up = NxLutRepo.uploadLutSlot("127.0.0.1", "my_film", dummySlot, camera = cam)
            assertTrue(up.ok)
            assertEquals(NxLutCodec.SLOT_BYTES, uploadedBytes.get())
        } finally {
            rawSrv.close()
            worker.join(2_000)
        }
    }
}
