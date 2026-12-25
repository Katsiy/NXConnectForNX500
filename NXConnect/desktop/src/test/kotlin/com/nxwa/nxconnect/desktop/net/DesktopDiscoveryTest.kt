/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.net

import com.nxwa.nxconnect.desktop.transfer.AtomicFileWriter
import com.nxwa.nxconnect.net.FirmwareProfile
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.nio.file.Files

class DesktopDiscoveryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun probeV2DaemonResolvesFirmwareProfile() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        try {
            server.createContext("/api/v1/camera/info") { ex ->
                val body = """{"model":"NX500","fw_ver":"1.12","mac_address":"a0:21:95:9f:a1:ab"}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.createContext("/api/v1/caps") { ex ->
                val body = """{"version":2,"daemon":"nx-rc-v2","env":"reframe_companion","reframe":true,"metol":false,"companion":true,"mjpeg":true,"fs_events":true,"shutter_sound":true}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()

            val found = DesktopCameraDiscovery.probe("127.0.0.1", daemonPort = port, cgiPort = port, reframePort = port + 1)
            assertNotNull(found)
            assertFalse(found!!.isReframeOnly)
            assertEquals("NX500", found.info.model)
            assertEquals("1.12", found.info.firmware)
            assertEquals(FirmwareProfile.REFRAME_COMPANION, found.firmwareProfile)
            assertTrue(found.caps.mjpeg)
            assertTrue(found.caps.fsEvents)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun probeReframe8181PrefersFwVerAndRejectsRvf() = runBlocking {
        val galleryServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val gPort = galleryServer.address.port
        val rvfServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val rPort = rvfServer.address.port
        try {
            galleryServer.createContext("/api/v1/camera/hello") { ex ->
                val body = """{"model":"NX500","fw_ver":"1.12","version":"reframe-0.9","service":"gallery"}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            galleryServer.createContext("/api/v1/camera/info") { ex ->
                ex.sendResponseHeaders(404, -1)
                ex.close()
            }
            galleryServer.start()

            rvfServer.createContext("/api/v1/camera/hello") { ex ->
                val body = """{"model":"NX500","fw_ver":"1.12","service":"rvf"}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            rvfServer.start()

            val gallery = DesktopCameraDiscovery.probeReframe("127.0.0.1", reframePort = gPort)
            assertNotNull(gallery)
            assertTrue(gallery!!.isReframeOnly)
            assertEquals("1.12", gallery.info.firmware)
            assertEquals(FirmwareProfile.PURE_REFRAME, gallery.firmwareProfile)

            val rvf = DesktopCameraDiscovery.probeReframe("127.0.0.1", reframePort = rPort)
            assertNull(rvf)
        } finally {
            galleryServer.stop(0)
            rvfServer.stop(0)
        }
    }

    @Test
    fun candidateIpsPrioritizeLastIpAndNicSubnet() {
        val nic = NicInfo(
            id = "wlan0:192.168.43.100",
            name = "wlan0",
            displayName = "Wi-Fi",
            ipv4 = Inet4Address.getByName("192.168.43.100") as Inet4Address,
            broadcast = Inet4Address.getByName("192.168.43.255") as Inet4Address,
            prefixLength = 24,
            isWirelessHint = true,
        )
        val cands = DesktopCameraDiscovery.candidateIps(listOf(nic), lastIp = "192.168.43.55")
        assertEquals("192.168.43.55", cands.first())
        assertTrue(cands.contains("192.168.43.1"))
        assertTrue(cands.contains("192.168.43.90"))
    }

    @Test
    fun atomicFileWriterReplacesCleanlyWithoutLeftoverTemp() {
        val dir = tmp.newFolder("hotfolder").toPath()
        val payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())
        val saved = AtomicFileWriter.writeBytes(dir, "SAM_0001.JPG", payload)
        assertTrue(Files.exists(saved))
        assertFalse(Files.exists(dir.resolve("SAM_0001.JPG${AtomicFileWriter.TEMP_SUFFIX}")))
        assertArrayEquals(payload, Files.readAllBytes(saved))
    }
}
