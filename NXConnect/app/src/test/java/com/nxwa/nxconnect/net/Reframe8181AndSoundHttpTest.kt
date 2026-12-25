/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.net

import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.sound.NxSoundRepo
import com.nxwa.nxconnect.sound.ShutterSoundPresets
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Pure-JVM JUnit4 HTTP integration tests for:
 *  1. Pure Reframe (port 8181) discovery, paginated gallery listing, `/thumb?f=`,
 *     `/file?f=` space percent-encoding (`%20`, never `+`), and `readReframeOverview`.
 *  2. `NxSoundRepo` HTTP fast-path endpoints when `daemonCaps.shutterSound == true`.
 *
 * Note: AGP's Android unit-test compile classpath excludes `com.sun.net.httpserver`
 * (see `TestCamera.kt`), so this test embeds a minimal `java.net.ServerSocket` HTTP/1.1
 * server that supports POST request bodies, raw query inspection, and 204 No Content.
 */
class Reframe8181AndSoundHttpTest {

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val rawQuery: String?,
        val contentType: String?,
        val body: ByteArray,
    )

    private data class MockResponse(
        val code: Int,
        val contentType: String? = null,
        val body: ByteArray = ByteArray(0),
    )

    private class LocalServer(
        private val socket: ServerSocket,
        val requests: CopyOnWriteArrayList<RecordedRequest>,
        private val pool: java.util.concurrent.ExecutorService,
    ) : AutoCloseable {
        val port: Int get() = socket.localPort
        override fun close() {
            runCatching { socket.close() }
            pool.shutdownNow()
        }
    }

    private fun startServer(
        port: Int = 0,
        handler: (RecordedRequest) -> MockResponse,
    ): LocalServer {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val socket = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(4)
        thread(isDaemon = true, name = "reframe-test-http-${socket.localPort}") {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { handleClient(client, recorded, handler) }
            }
        }
        return LocalServer(socket, recorded, pool)
    }

    private fun handleClient(
        client: Socket,
        recorded: CopyOnWriteArrayList<RecordedRequest>,
        handler: (RecordedRequest) -> MockResponse,
    ) {
        try {
            client.use { c ->
                c.soTimeout = 10_000
                val inp = c.getInputStream()
                val reqLine = readLine(inp) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val rawTarget = parts[1]

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(inp) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLen > 0) {
                    val buf = ByteArray(contentLen)
                    var off = 0
                    while (off < contentLen) {
                        val n = inp.read(buf, off, contentLen - off)
                        if (n < 0) break
                        off += n
                    }
                    if (off == contentLen) buf else buf.copyOf(off)
                } else {
                    ByteArray(0)
                }

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val rawQuery = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else null
                val req = RecordedRequest(
                    method = method,
                    path = path,
                    rawQuery = rawQuery,
                    contentType = headers["content-type"],
                    body = body,
                )
                recorded.add(req)

                val resp = handler(req)
                val out = BufferedOutputStream(c.getOutputStream())
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(resp.code).append(' ').append(reason(resp.code)).append("\r\n")
                if (resp.code == 204) {
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                } else {
                    resp.contentType?.let { sb.append("Content-Type: ").append(it).append("\r\n") }
                    sb.append("Content-Length: ").append(resp.body.size).append("\r\n")
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                    if (resp.body.isNotEmpty()) out.write(resp.body)
                }
                out.flush()
            }
        } catch (_: Exception) {
            // Test server closes cleanly when client disconnects or server stops.
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0 && b != '\n'.code) {
            if (b != '\r'.code) buf.write(b)
            b = input.read()
        }
        return buf.toString("UTF-8")
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    private fun jsonResp(code: Int, json: String): MockResponse = MockResponse(
        code = code,
        contentType = "application/json; charset=utf-8",
        body = json.toByteArray(Charsets.UTF_8),
    )

    private fun bytesResp(code: Int, contentType: String, bytes: ByteArray): MockResponse = MockResponse(
        code = code,
        contentType = contentType,
        body = bytes,
    )

    private fun noContentResp(): MockResponse = MockResponse(code = 204)

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        return rawQuery.split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val idx = pair.indexOf('=')
                if (idx < 0) pair to ""
                else {
                    val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                    k to v
                }
            }
    }

    private fun fakeJpeg(tag: Byte = 0x2A): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        tag, 0x01, 0x02, 0x03, 0xFF.toByte(), 0xD9.toByte(),
    )

    private fun fakeOgg(payloadSize: Int = 64): ByteArray = ByteArray(payloadSize).also {
        it[0] = 'O'.code.toByte()
        it[1] = 'g'.code.toByte()
        it[2] = 'g'.code.toByte()
        it[3] = 'S'.code.toByte()
        it[4] = 0
        it[5] = 2
    }

    private fun fakeWav(payloadSize: Int = 64): ByteArray {
        val total = maxOf(payloadSize, 44)
        return ByteArray(total).also {
            "RIFF".toByteArray(Charsets.US_ASCII).copyInto(it, 0)
            "WAVE".toByteArray(Charsets.US_ASCII).copyInto(it, 8)
            "fmt ".toByteArray(Charsets.US_ASCII).copyInto(it, 12)
        }
    }

    private fun tryBindReframeServer(
        handler: (RecordedRequest) -> MockResponse,
    ): LocalServer? = try {
        startServer(port = CameraDiscovery.REFRAME_PORT, handler = handler)
    } catch (_: BindException) {
        null
    }

    private fun capsCompanionJson(): String =
        """{"version":2,"daemon":"nx-rc-v2","mjpeg":true,"osd_z":true,"fs_api":true,"fs_events":true,"raw_thumb":true,"lut":false,"time_sync":true,"env":"reframe_companion","reframe":true,"metol":false,"companion":true,"shutter_sound":true,"hist":true}"""

    private fun formatBytesCompactExpected(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.0f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    // =========================================================================
    // 1. Pure Reframe 8181 discovery & protocol
    // =========================================================================

    @Test
    fun reframeDiscoveryDetects8181HitsHelloAndInfoAndResolvesPureReframe() = runBlocking {
        val srv = tryBindReframeServer { req ->
            when (req.path) {
                "/api/v1/camera/hello" -> jsonResp(200, """{"model":"NX500","fw_ver":"1.12","service":"media"}""")
                // Real Reframe /api/v1/camera/info returns both fw_ver (camera) and version (server).
                "/api/v1/camera/info" -> jsonResp(
                    200,
                    """{"model":"NX500","fw_ver":"1.12","version":"0.4.1","mac_address":"a0:21:95:9f:a1:ab"}""",
                )
                else -> jsonResp(404, """{"error":"not found"}""")
            }
        }
        assumeTrue("Port ${CameraDiscovery.REFRAME_PORT} is already in use on this host", srv != null)

        srv!!.use { server ->
            val result = CameraDiscovery.verify("127.0.0.1", CameraDiscovery.REFRAME_PORT)
            assertTrue("Expected Found for Reframe 8181, got: $result", result is CameraDiscovery.Result.Found)
            val found = result as CameraDiscovery.Result.Found

            assertEquals("127.0.0.1", found.ip)
            assertEquals(CameraDiscovery.REFRAME_PORT, found.port)
            assertFalse("Pure Reframe must report hasDaemon=false", found.hasDaemon)
            assertTrue("Pure Reframe must report isReframeOnly=true", found.isReframeOnly)
            assertEquals("NX500", found.info.model)
            assertEquals("a0:21:95:9f:a1:ab", found.info.mac)
            assertEquals("1.12", found.info.firmware)

            val paths = server.requests.map { it.path }
            assertEquals(listOf("/api/v1/camera/hello", "/api/v1/camera/info"), paths)

            val cam = NxCamera(
                ip = found.ip,
                port = found.port,
                cgiPort = found.port,
                isReframeOnly = found.isReframeOnly,
            )
            assertEquals(FirmwareProfile.PURE_REFRAME, cam.firmwareProfile)
            assertEquals(DaemonCaps.LEGACY_V1, cam.probeDaemonCaps())
            // Pure Reframe must not probe /api/v1/caps
            assertFalse(server.requests.any { it.path == "/api/v1/caps" })
        }
    }

    @Test
    fun reframeDiscoveryFallsBackToHelloWhenInfoReturns404() = runBlocking {
        val srv = tryBindReframeServer { req ->
            when (req.path) {
                "/api/v1/camera/hello" -> jsonResp(200, """{"model":"NX500","fw_ver":"1.12","service":"media"}""")
                else -> jsonResp(404, """{"error":"not found"}""")
            }
        }
        assumeTrue("Port ${CameraDiscovery.REFRAME_PORT} is already in use on this host", srv != null)

        srv!!.use { server ->
            val result = CameraDiscovery.verify("127.0.0.1", CameraDiscovery.REFRAME_PORT)
            assertTrue("Expected Found via hello fallback, got: $result", result is CameraDiscovery.Result.Found)
            val found = result as CameraDiscovery.Result.Found
            assertTrue(found.isReframeOnly)
            assertFalse(found.hasDaemon)
            assertEquals(CameraDiscovery.REFRAME_PORT, found.port)
            assertEquals("NX500", found.info.model)
            assertEquals("1.12", found.info.firmware)
            assertEquals(listOf("/api/v1/camera/hello", "/api/v1/camera/info"), server.requests.map { it.path })
        }
    }

    @Test
    fun reframeDiscoveryIgnoresHelloWithoutModelField() = runBlocking {
        val srv = tryBindReframeServer { req ->
            when (req.path) {
                "/api/v1/camera/hello" -> jsonResp(200, """{"fw_ver":"1.12"}""")
                else -> jsonResp(404, """{"error":"not found"}""")
            }
        }
        assumeTrue("Port ${CameraDiscovery.REFRAME_PORT} is already in use on this host", srv != null)

        srv!!.use { server ->
            val result = CameraDiscovery.verify("127.0.0.1", CameraDiscovery.REFRAME_PORT)
            assertFalse(
                "Hello missing model must not resolve as Reframe gallery, got: $result",
                result is CameraDiscovery.Result.Found && result.isReframeOnly,
            )
            assertEquals("/api/v1/camera/hello", server.requests.first().path)
        }
    }

    @Test
    fun reframeDiscoveryIgnoresHelloWithRvfService() = runBlocking {
        val srv = tryBindReframeServer { req ->
            when (req.path) {
                "/api/v1/camera/hello" -> jsonResp(200, """{"model":"NX500","fw_ver":"1.12","service":"rvf"}""")
                else -> jsonResp(404, """{"error":"RVF_ONLY"}""")
            }
        }
        assumeTrue("Port ${CameraDiscovery.REFRAME_PORT} is already in use on this host", srv != null)

        srv!!.use { server ->
            val result = CameraDiscovery.verify("127.0.0.1", CameraDiscovery.REFRAME_PORT)
            assertFalse(
                "RVF-only Reframe hello must not resolve as Reframe gallery, got: $result",
                result is CameraDiscovery.Result.Found && result.isReframeOnly,
            )
            assertEquals("/api/v1/camera/hello", server.requests.first().path)
            assertFalse(
                "RVF-only hello must be rejected before probing /api/v1/camera/info",
                server.requests.any { it.path == "/api/v1/camera/info" },
            )
        }
    }

    @Test
    fun reframePaginatedGalleryListFollowsTwoPagesViaNextCursor() = runBlocking {
        startServer { req ->
            if (req.path != "/api/v1/gallery/list") {
                return@startServer jsonResp(404, """{"error":"not found"}""")
            }
            val q = parseQuery(req.rawQuery)
            val dir = q["dir"].orEmpty()
            val offset = q["offset"]?.toIntOrNull() ?: -1
            when {
                dir.isEmpty() && offset == 0 -> jsonResp(
                    200,
                    """{"items":[{"name":"100PHOTO"},{"name":"101PHOTO"}],"next":-1}""",
                )
                dir == "100PHOTO" && offset == 0 -> jsonResp(
                    200,
                    """{"items":[{"name":"SAM_0001.JPG","bytes":123456},{"name":"SAM_0002.SRW","bytes":34567890}],"next":2}""",
                )
                dir == "100PHOTO" && offset == 2 -> jsonResp(
                    200,
                    """{"items":[{"name":"SAM_0003.JPG","bytes":654321}],"next":-1}""",
                )
                else -> jsonResp(404, """{"error":"unexpected query ${req.rawQuery}"}""")
            }
        }.use { server ->
            val cam = NxCamera("127.0.0.1", port = server.port, cgiPort = server.port, isReframeOnly = true)
            assertEquals(FirmwareProfile.PURE_REFRAME, cam.firmwareProfile)

            val folders = cam.listFolders()
            assertEquals(listOf("101PHOTO", "100PHOTO"), folders)

            val media = cam.listMedia("100PHOTO")
            assertEquals(listOf("SAM_0003.JPG", "SAM_0002.SRW", "SAM_0001.JPG"), media.map { it.name })
            assertEquals(654321L, media[0].size)
            assertEquals(34567890L, media[1].size)
            assertTrue(media[1].isRaw)
            assertEquals(123456L, media[2].size)

            val listQueries = server.requests
                .filter { it.path == "/api/v1/gallery/list" }
                .map { parseQuery(it.rawQuery)["dir"].orEmpty() to parseQuery(it.rawQuery)["offset"] }
            assertEquals(
                listOf("" to "0", "100PHOTO" to "0", "100PHOTO" to "2"),
                listQueries,
            )
        }
    }

    @Test
    fun reframeThumbHandles200JpegAnd204NoContentForSrw() = runBlocking {
        val jpegBytes = fakeJpeg(0x77)
        startServer { req ->
            if (req.path != "/thumb") {
                return@startServer jsonResp(404, """{"error":"not found"}""")
            }
            val f = parseQuery(req.rawQuery)["f"].orEmpty()
            when {
                f.endsWith(".JPG", ignoreCase = true) -> bytesResp(200, "image/jpeg", jpegBytes)
                f.endsWith(".SRW", ignoreCase = true) -> noContentResp()
                else -> jsonResp(404, """{"error":"missing"}""")
            }
        }.use { server ->
            val cam = NxCamera("127.0.0.1", port = server.port, cgiPort = server.port, isReframeOnly = true)

            val gotJpg = cam.fetchThumb("100PHOTO/SAM_0001.JPG")
            assertArrayEquals(jpegBytes, gotJpg)

            try {
                cam.fetchThumb("100PHOTO/SAM_0002.SRW")
                fail("Expected NxException for HTTP 204 SRW thumbnail")
            } catch (e: NxException) {
                assertTrue("Expected error message to mention 204, got: ${e.message}", e.message?.contains("204") == true)
            }

            assertEquals(listOf("/thumb", "/thumb"), server.requests.map { it.path })
        }
    }

    @Test
    fun reframeFileEndpointEncodesSpacesAsPercent20NotPlus() = runBlocking {
        val fileBytes = fakeJpeg(0x55) + ByteArray(1024) { it.toByte() }
        startServer { req ->
            if (req.path == "/file") bytesResp(200, "image/jpeg", fileBytes)
            else jsonResp(404, """{"error":"not found"}""")
        }.use { server ->
            val cam = NxCamera("127.0.0.1", port = server.port, cgiPort = server.port, isReframeOnly = true)
            val entry = MediaEntry(folder = "100PHOTO", name = "My Vacation Shot.JPG", size = fileBytes.size.toLong())

            val url = cam.fileUrl(entry.relPath)
            assertTrue("fileUrl must encode spaces as %20: $url", url.contains("My%20Vacation%20Shot.JPG"))
            assertFalse("fileUrl must NOT encode spaces as +: $url", url.contains('+'))

            val out = ByteArrayOutputStream()
            val downloaded = cam.downloadMedia(
                entry = entry,
                onProgress = { _, _ -> },
                onChunk = { buf, len -> out.write(buf, 0, len) },
            )
            assertEquals(fileBytes.size.toLong(), downloaded)
            assertArrayEquals(fileBytes, out.toByteArray())

            assertEquals(1, server.requests.size)
            val req = server.requests[0]
            assertEquals("/file", req.path)
            val rawQuery = req.rawQuery.orEmpty()
            assertTrue("Server rawQuery must contain %20, got: $rawQuery", rawQuery.contains("My%20Vacation%20Shot.JPG"))
            assertFalse("Server rawQuery must NOT contain +, got: $rawQuery", rawQuery.contains('+'))
        }
    }

    @Test
    fun reframeReadOverviewParsesBatterySdFwModelUptimeAndTime() = runBlocking {
        val sdTotal = 32L * 1024L * 1024L * 1024L
        val sdFree = 15L * 1024L * 1024L * 1024L
        val epochSec = 1766534400L
        val expectedTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochSec * 1000L))
        var battPctJson = 78

        startServer { req ->
            if (req.path == "/api/v1/camera/info") {
                jsonResp(
                    200,
                    """{"model":"NX500","fw_ver":"1.12","mac_address":"a0:21:95:9f:a1:ab","battery_percent":$battPctJson,"sd_total_bytes":$sdTotal,"sd_available_bytes":$sdFree,"uptime_seconds":5400,"camera_epoch_seconds":$epochSec}""",
                )
            } else {
                jsonResp(404, """{"error":"not found"}""")
            }
        }.use { server ->
            val cam = NxCamera("127.0.0.1", port = server.port, cgiPort = server.port, isReframeOnly = true)
            val overview = cam.readOverview("127.0.0.1", includeShell = false)

            assertEquals("127.0.0.1", overview.ip)
            assertEquals("NX500", overview.model)
            assertEquals("1.12", overview.firmware)
            assertEquals("a0:21:95:9f:a1:ab", overview.mac)
            assertEquals(78, overview.batteryPercent)
            assertNull(overview.batteryLevel)
            assertEquals(formatBytesCompactExpected(sdTotal), overview.sdTotalText)
            assertEquals(formatBytesCompactExpected(sdFree), overview.sdFreeText)
            assertEquals("1小时30分", overview.uptime)
            assertEquals(expectedTime, overview.cameraTime)
            assertFalse(overview.shellAvailable)
            assertTrue("Expected no error notes, got: ${overview.notes}", overview.notes.isEmpty())

            // Sentinel -1 battery_percent must map to null
            battPctJson = -1
            val overviewUnknownBatt = cam.readOverview("127.0.0.1", includeShell = false)
            assertNull(overviewUnknownBatt.batteryPercent)
        }
    }

    // =========================================================================
    // 2. NxSoundRepo HTTP endpoints (daemonCaps.shutterSound == true)
    // =========================================================================

    private suspend fun makeSoundEnabledCamera(server: LocalServer): NxCamera {
        val cam = NxCamera("127.0.0.1", port = server.port, cgiPort = server.port)
        val caps = cam.probeDaemonCaps(force = true)
        assertTrue("Expected shutterSound capability enabled", caps.shutterSound)
        assertEquals(FirmwareProfile.REFRAME_COMPANION, cam.firmwareProfile)
        return cam
    }

    @Test
    fun soundLoadStateParsesHttpStateJson() = runBlocking {
        startServer { req ->
            when (req.path) {
                "/api/v1/caps" -> jsonResp(200, capsCompanionJson())
                "/api/v1/sound/state" -> jsonResp(
                    200,
                    """{"supported":true,"binary_installed":true,"running":true,"custom":"ogg","custom_bytes":24576,"max_bytes":524288,"paplay":true}""",
                )
                else -> jsonResp(404, """{"ok":false,"msg":"not found"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)
            val state = NxSoundRepo.loadState("127.0.0.1", camera = cam)

            assertTrue(state.supported)
            assertTrue(state.binaryInstalled)
            assertTrue(state.running)
            assertEquals(NxSoundRepo.SoundFormat.OGG, state.customFormat)
            assertEquals(24576L, state.customBytes)
            assertEquals(524288, state.maxBytes)
            assertTrue(state.paplayAvailable)
            assertNull(state.error)

            val stateReq = server.requests.single { it.path == "/api/v1/sound/state" }
            assertEquals("GET", stateReq.method)
        }
    }

    @Test
    fun soundUploadSendsPostWithCorrectContentTypeAndFmtForOggAndWav() = runBlocking {
        startServer { req ->
            when (req.path) {
                "/api/v1/caps" -> jsonResp(200, capsCompanionJson())
                "/api/v1/sound/upload" -> {
                    val fmt = parseQuery(req.rawQuery)["fmt"]
                    jsonResp(200, """{"ok":true,"msg":"uploaded $fmt"}""")
                }
                else -> jsonResp(404, """{"ok":false,"msg":"not found"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)

            val ogg = fakeOgg(128)
            val oggRes = NxSoundRepo.upload("127.0.0.1", ogg, camera = cam)
            assertTrue(oggRes.ok)
            assertEquals("uploaded ogg", oggRes.message)

            val wav = ShutterSoundPresets.wavBytes("slr_classic")
            val wavRes = NxSoundRepo.upload("127.0.0.1", wav, camera = cam)
            assertTrue(wavRes.ok)
            assertEquals("uploaded wav", wavRes.message)

            val uploads = server.requests.filter { it.path == "/api/v1/sound/upload" }
            assertEquals(2, uploads.size)

            assertEquals("POST", uploads[0].method)
            assertEquals("fmt=ogg", uploads[0].rawQuery)
            assertEquals("audio/ogg", uploads[0].contentType)
            assertArrayEquals(ogg, uploads[0].body)

            assertEquals("POST", uploads[1].method)
            assertEquals("fmt=wav", uploads[1].rawQuery)
            assertEquals("audio/wav", uploads[1].contentType)
            assertArrayEquals(wav, uploads[1].body)
        }
    }

    @Test
    fun soundUploadRejectsEmptyOversizeAndInvalidMagicClientSide() = runBlocking {
        startServer { req ->
            when (req.path) {
                "/api/v1/caps" -> jsonResp(200, capsCompanionJson())
                else -> jsonResp(500, """{"ok":false,"msg":"should not be called"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)

            val emptyRes = NxSoundRepo.upload("127.0.0.1", ByteArray(0), camera = cam)
            assertFalse(emptyRes.ok)
            assertTrue(emptyRes.message.contains("Empty", ignoreCase = true))

            val tooBigOgg = fakeOgg(NxSoundRepo.MAX_SOUND_BYTES + 1)
            val bigRes = NxSoundRepo.upload("127.0.0.1", tooBigOgg, camera = cam)
            assertFalse(bigRes.ok)
            assertTrue("Expected 512 KB limit message, got: ${bigRes.message}", bigRes.message.contains("512 KB"))

            val fakeMp3 = "ID3\u0003\u0000not-ogg-or-wav".toByteArray(Charsets.ISO_8859_1)
            val mp3Res = NxSoundRepo.upload("127.0.0.1", fakeMp3, camera = cam)
            assertFalse(mp3Res.ok)
            assertTrue(
                "Expected unsupported format message, got: ${mp3Res.message}",
                mp3Res.message.contains("Unsupported", ignoreCase = true),
            )

            val fakeAvi = ByteArray(32).also {
                "RIFF".toByteArray(Charsets.US_ASCII).copyInto(it, 0)
                "AVI ".toByteArray(Charsets.US_ASCII).copyInto(it, 8)
            }
            val aviRes = NxSoundRepo.upload("127.0.0.1", fakeAvi, camera = cam)
            assertFalse(aviRes.ok)

            // None of the rejected uploads may hit the camera HTTP endpoint
            assertTrue(server.requests.none { it.path == "/api/v1/sound/upload" })
        }
    }

    @Test
    fun soundUploadHandlesServer413_415_405JsonErrorsCleanly() = runBlocking {
        val nextCode = AtomicInteger(413)
        val nextMsg = AtomicReference("payload too large")
        startServer { req ->
            when (req.path) {
                "/api/v1/caps" -> jsonResp(200, capsCompanionJson())
                "/api/v1/sound/upload" -> jsonResp(nextCode.get(), """{"ok":false,"msg":"${nextMsg.get()}"}""")
                else -> jsonResp(404, """{"ok":false,"msg":"not found"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)
            val validWav = fakeWav(128)

            val r413 = NxSoundRepo.upload("127.0.0.1", validWav, camera = cam)
            assertFalse(r413.ok)
            assertEquals("payload too large", r413.message)

            nextCode.set(415)
            nextMsg.set("unsupported media type")
            val r415 = NxSoundRepo.upload("127.0.0.1", validWav, camera = cam)
            assertFalse(r415.ok)
            assertEquals("unsupported media type", r415.message)

            nextCode.set(405)
            nextMsg.set("method not allowed")
            val r405 = NxSoundRepo.upload("127.0.0.1", validWav, camera = cam)
            assertFalse(r405.ok)
            assertEquals("method not allowed", r405.message)

            assertEquals(3, server.requests.count { it.path == "/api/v1/sound/upload" })
        }
    }

    @Test
    fun soundResetTestEnableDisableSendPostToExactPathsAndParseOkMsg() = runBlocking {
        val hitOps = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        startServer { req ->
            if (req.path == "/api/v1/caps") {
                return@startServer jsonResp(200, capsCompanionJson())
            }
            hitOps.add(req.method to req.path)
            when (req.path) {
                "/api/v1/sound/reset" -> jsonResp(200, """{"ok":true,"msg":"reset done"}""")
                "/api/v1/sound/test" -> jsonResp(200, """{"ok":true,"msg":"playing"}""")
                "/api/v1/sound/enable" -> jsonResp(200, """{"ok":true,"msg":"enabled"}""")
                "/api/v1/sound/disable" -> jsonResp(200, """{"ok":true,"msg":"disabled"}""")
                else -> jsonResp(404, """{"ok":false,"msg":"not found"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)

            val resetRes = NxSoundRepo.resetToStock("127.0.0.1", camera = cam)
            assertTrue(resetRes.ok)
            assertEquals("reset done", resetRes.message)

            val testRes = NxSoundRepo.testOnCamera("127.0.0.1", camera = cam)
            assertTrue(testRes.ok)
            assertEquals("playing", testRes.message)

            val enRes = NxSoundRepo.setEshutterEnabled("127.0.0.1", true, camera = cam)
            assertTrue(enRes.ok)
            assertEquals("enabled", enRes.message)

            val disRes = NxSoundRepo.setEshutterEnabled("127.0.0.1", false, camera = cam)
            assertTrue(disRes.ok)
            assertEquals("disabled", disRes.message)

            assertEquals(
                listOf(
                    "POST" to "/api/v1/sound/reset",
                    "POST" to "/api/v1/sound/test",
                    "POST" to "/api/v1/sound/enable",
                    "POST" to "/api/v1/sound/disable",
                ),
                hitOps,
            )
            assertNotNull(hitOps)
        }
    }

    @Test
    fun soundOpsPropagateServerErrorJsonWithoutThrowing() = runBlocking {
        startServer { req ->
            when (req.path) {
                "/api/v1/caps" -> jsonResp(200, capsCompanionJson())
                "/api/v1/sound/test" -> jsonResp(500, """{"ok":false,"msg":"paplay missing"}""")
                else -> jsonResp(404, """{"ok":false,"msg":"not found"}""")
            }
        }.use { server ->
            val cam = makeSoundEnabledCamera(server)
            val res = NxSoundRepo.testOnCamera("127.0.0.1", camera = cam)
            assertFalse(res.ok)
            assertEquals("paplay missing", res.message)
        }
    }
}
