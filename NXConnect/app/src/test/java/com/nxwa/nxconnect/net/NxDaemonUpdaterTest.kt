/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.command.AbstractCommandSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [NxDaemonUpdater]: ELF & MD5 validation, inspection parsing,
 * end-to-end SSH upload + checksum verification + live `/api/v1/caps` health check,
 * auto-rollback on unhealthy v2, and manual v1 restore.
 */
class NxDaemonUpdaterTest {

    private fun fakeElf(size: Int = 70_000): ByteArray = ByteArray(size) { i ->
        when (i) {
            0 -> 0x7F.toByte()
            1 -> 'E'.code.toByte()
            2 -> 'L'.code.toByte()
            3 -> 'F'.code.toByte()
            else -> (i and 0xFF).toByte()
        }
    }

    private fun startMockSsh(onCommand: (cmd: String, stdin: ByteArray) -> Pair<Int, String>): SshServer {
        val sshd = SshServer.setUpDefaultServer()
        sshd.host = "127.0.0.1"
        sshd.port = 0
        val kp = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA).generateKeyPair()
        sshd.signatureFactories = listOf(BuiltinSignatures.ed25519)
        sshd.keyPairProvider = KeyPairProvider { _ -> listOf(kp) }
        sshd.passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
            user == "root" && pass.isEmpty()
        }
        sshd.setCommandFactory { _, command ->
            object : AbstractCommandSupport(command, null) {
                override fun run() {
                    val stdin = ByteArrayOutputStream()
                    if (command.contains("cat >")) {
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = inputStream.read(buf)
                            if (n < 0) break
                            stdin.write(buf, 0, n)
                        }
                    }
                    val (exitCode, out) = onCommand(command, stdin.toByteArray())
                    outputStream.write(out.toByteArray(Charsets.UTF_8))
                    outputStream.flush()
                    onExit(exitCode)
                }
            }
        }
        sshd.start()
        return sshd
    }

    @Test
    fun elfAndMd5AndInspectionParsing() {
        val elf = fakeElf()
        assertTrue(NxDaemonUpdater.isValidElfBinary(elf))
        assertFalse(NxDaemonUpdater.isValidElfBinary(ByteArray(100)))
        assertEquals(32, NxDaemonUpdater.md5Hex(elf).length)

        val insp = NxDaemonUpdater.parseInspection(
            "ARCH=armv7l\nDAEMON=/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon\nBAK=1\nLAUNCHER=1\n",
        )
        assertTrue(insp.canUpgrade)
        assertTrue(insp.canRestore)
        assertTrue(insp.hasLauncherScript)

        val wrongArch = NxDaemonUpdater.parseInspection("ARCH=x86_64\nDAEMON=/opt/x\nBAK=0\nLAUNCHER=0\n")
        assertFalse(wrongArch.canUpgrade)
        assertFalse(wrongArch.canRestore)
    }

    @Test
    fun upgradeSucceedsOverSshAndVerifiesCaps() = runBlocking {
        val elf = fakeElf()
        var uploaded = ByteArray(0)
        var swapped = false

        val sshd = startMockSsh { cmd, stdin ->
            when {
                cmd.contains("uname -m") ->
                    0 to "ARCH=armv7l\nDAEMON=/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon\nBAK=0\nLAUNCHER=1\n"
                cmd.contains("cat >") -> {
                    uploaded = stdin
                    0 to ""
                }
                cmd.contains("md5sum") ->
                    0 to "SIZE=${uploaded.size}\nMD5=${NxDaemonUpdater.md5Hex(uploaded)}\n"
                cmd.contains("mv -f") -> {
                    swapped = true
                    0 to ""
                }
                else -> 0 to ""
            }
        }
        val http = FakeHttpServer { req ->
            if (req.path == "/api/v1/caps" && swapped) {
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
            val cam = NxCamera("127.0.0.1", port = http.port, cgiPort = http.port)
            val res = NxDaemonUpdater.upgradeToV2(
                camera = cam,
                binaryBytes = elf,
                sshPort = sshd.port,
                verifyPolls = 3,
                verifyDelayMs = 20L,
            )
            assertTrue(res.message, res.ok)
            assertFalse(res.rolledBack)
            assertEquals(elf.size, uploaded.size)
            assertTrue(cam.daemonCaps.isV2)
        } finally {
            http.stop()
            sshd.stop(true)
        }
    }

    @Test
    fun upgradeAutoRollsBackWhenV2CapsNeverRespond() = runBlocking {
        val elf = fakeElf()
        var uploaded = ByteArray(0)
        var rollbackRan = false

        val sshd = startMockSsh { cmd, stdin ->
            when {
                cmd.contains("uname -m") ->
                    0 to "ARCH=armv7l\nDAEMON=/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon\nBAK=0\nLAUNCHER=1\n"
                cmd.contains("cat >") -> {
                    uploaded = stdin
                    0 to ""
                }
                cmd.contains("md5sum") ->
                    0 to "SIZE=${uploaded.size}\nMD5=${NxDaemonUpdater.md5Hex(uploaded)}\n"
                cmd.contains("cp -pf") -> {
                    rollbackRan = true
                    0 to ""
                }
                else -> 0 to ""
            }
        }
        val http = FakeHttpServer { FakeHttpServer.Response(code = 404) }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = http.port, cgiPort = http.port)
            val res = NxDaemonUpdater.upgradeToV2(
                camera = cam,
                binaryBytes = elf,
                sshPort = sshd.port,
                verifyPolls = 2,
                verifyDelayMs = 20L,
            )
            assertFalse(res.ok)
            assertTrue(res.rolledBack)
            assertTrue(rollbackRan)
        } finally {
            http.stop()
            sshd.stop(true)
        }
    }

    @Test
    fun restoreV1RestoresBackupAndVerifiesCameraInfo() = runBlocking {
        var restored = false
        val sshd = startMockSsh { cmd, _ ->
            when {
                cmd.contains("uname -m") ->
                    0 to "ARCH=armv7l\nDAEMON=/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon\nBAK=1\nLAUNCHER=1\n"
                cmd.contains("cp -pf") -> {
                    restored = true
                    0 to ""
                }
                else -> 0 to ""
            }
        }
        val http = FakeHttpServer { req ->
            when (req.path) {
                "/api/v1/camera/info" -> FakeHttpServer.Response(
                    code = 200,
                    contentType = "application/json",
                    body = """{"model":"NX500","fw_ver":"1.12"}""".toByteArray(),
                )
                else -> FakeHttpServer.Response(code = 404)
            }
        }.start()
        try {
            val cam = NxCamera("127.0.0.1", port = http.port, cgiPort = http.port)
            val res = NxDaemonUpdater.restoreV1(
                camera = cam,
                sshPort = sshd.port,
                verifyPolls = 3,
                verifyDelayMs = 20L,
            )
            assertTrue(res.message, res.ok)
            assertTrue(restored)
            assertFalse(cam.daemonCaps.isV2)
        } finally {
            http.stop()
            sshd.stop(true)
        }
    }
}
