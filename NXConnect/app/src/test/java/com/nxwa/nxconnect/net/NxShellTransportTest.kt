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
package com.nxwa.nxconnect.net

import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 相机 shell 传输层端到端测试：覆盖 SSH(22) 优先、Ed25519 + 空密码、以及 Telnet(23) 自动回退。
 *
 * 使用 Apache MINA SSHD 模拟 Metol 相机端（只提供 Ed25519 主机密钥 + `-B` 空密码），
 * 并用原生 ServerSocket 模拟老版 telnetd（IAC 协商 + 回显 + 无尾随空格提示符 + `\x00`）。
 */
class NxShellTransportTest {

    private var sshServer: FakeSshServer? = null
    private var telnetServer: FakeTelnetServer? = null

    @After
    fun tearDown() {
        sshServer?.stop()
        telnetServer?.stop()
        NxShell.logger = null
        NxShell.socketFactoryProvider = { null }
    }

    @Test
    fun `NxSsh 直连 Ed25519 服务器并支持空密码多命令执行与剔除 NUL`() {
        val ssh = FakeSshServer(allowBlankPassword = true).also { sshServer = it }.start()

        NxSsh("127.0.0.1", port = ssh.port).use { client ->
            client.connect()
            assertTrue(client.isConnected)
            assertEquals("ssh", client.transportName)

            val iso = client.run("st cap capdtm getusr ISO")
            assertEquals("UserData is ISO_100 (0x50001)", iso)

            val uptime = client.run("cat /proc/uptime")
            assertEquals("1234.56 789.01", uptime)

            val df = client.run("df -h /mnt/mmc 2>/dev/null | tail -n 1")
            assertTrue(df.contains("/dev/mmcblk1p1"))
            assertEquals(3, ssh.commandCount.get())
        }
    }

    @Test
    fun `NxSsh 单条命令超时后抛出 IOException 并可关闭`() {
        val ssh = FakeSshServer(allowBlankPassword = true).also { sshServer = it }.start()

        NxSsh("127.0.0.1", port = ssh.port).use { client ->
            client.connect()
            try {
                client.run("slow", timeoutMs = 250)
                fail("应当因命令超时抛出 IOException")
            } catch (e: IOException) {
                assertTrue("异常应提示超时：${e.message}", e.message?.contains("超时") == true)
            }
        }
    }

    @Test
    fun `SSH 22 与 Telnet 23 同开时优先走 SSH 且不触碰 Telnet`() = runBlocking {
        val ssh = FakeSshServer(allowBlankPassword = true).also { sshServer = it }.start()
        val telnet = FakeTelnetServer().also { telnetServer = it }.start()

        val res = NxShell.run(
            "127.0.0.1",
            listOf("date '+%Y-%m-%d %H:%M:%S %Z'", "cat /proc/uptime"),
            sshPort = ssh.port,
            telnetPort = telnet.port,
        )

        assertTrue("预期成功：${res.error}", res.ok)
        assertEquals("ssh", res.transport)
        assertTrue(res.output.contains("1234.56 789.01"))
        assertEquals(0, telnet.acceptCount.get())
        assertTrue(ssh.commandCount.get() >= 2)
    }

    @Test
    fun `SSH 22 关闭时自动回退 Telnet 23 并正常解析输出`() = runBlocking {
        val closedSshPort = reserveUnusedPort()
        val telnet = FakeTelnetServer().also { telnetServer = it }.start()

        val res = NxShell.run(
            "127.0.0.1",
            listOf("st cap capdtm getusr ISO", "cat /proc/uptime"),
            sshPort = closedSshPort,
            telnetPort = telnet.port,
        )

        assertTrue("应当回退 telnet 成功：${res.error}", res.ok)
        assertEquals("telnet", res.transport)
        assertTrue(res.output.contains("UserData is ISO_100 (0x50001)"))
        assertTrue(res.output.contains("1234.56 789.01"))
        assertEquals(1, telnet.acceptCount.get())
    }

    @Test
    fun `SSH 22 拒绝空密码时自动回退 Telnet 23`() = runBlocking {
        // 模拟用户自装了不带 -B 的 ssh-server，拒绝空密码，但同时保留了 telnet 23
        val ssh = FakeSshServer(allowBlankPassword = false).also { sshServer = it }.start()
        val telnet = FakeTelnetServer().also { telnetServer = it }.start()

        val res = NxShell.run(
            "127.0.0.1",
            listOf("cat /proc/uptime"),
            sshPort = ssh.port,
            telnetPort = telnet.port,
        )

        assertTrue("SSH 拒空密码应回退 telnet：${res.error}", res.ok)
        assertEquals("telnet", res.transport)
        assertTrue(res.output.contains("1234.56 789.01"))
        assertEquals(1, telnet.acceptCount.get())
    }

    @Test
    fun `SSH 与 Telnet 均不可用时返回可读双路错误且不抛异常`() = runBlocking {
        val closedSshPort = reserveUnusedPort()
        val closedTelnetPort = reserveUnusedPort()

        val res = NxShell.run(
            "127.0.0.1",
            listOf("true"),
            sshPort = closedSshPort,
            telnetPort = closedTelnetPort,
        )

        assertFalse(res.ok)
        assertNull(res.transport)
        val err = res.error ?: ""
        assertTrue("错误应包含 SSH 失败信息：$err", err.contains("SSH($closedSshPort)"))
        assertTrue("错误应包含 Telnet 失败信息：$err", err.contains("Telnet($closedTelnetPort)"))
    }

    @Test
    fun `NxShell setTime 与 wallClockDriftSeconds 经由 SSH 端到端正常`() = runBlocking {
        val ssh = FakeSshServer(allowBlankPassword = true).also { sshServer = it }.start()
        val logged = mutableListOf<String>()
        NxShell.logger = { logged += it }

        val targetEpoch = 1_791_927_968L
        val expectedWall = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date(targetEpoch * 1000))

        val (ok, msg) = NxShell.setTime(
            "127.0.0.1",
            epochSeconds = targetEpoch,
            sshPort = ssh.port,
            telnetPort = reserveUnusedPort(),
        )

        assertTrue("setTime 应成功：$msg", ok)
        assertEquals(expectedWall, msg)
        assertEquals(expectedWall, ssh.cameraWallTime.get())
        assertTrue(logged.any { it.contains("ssh") })

        val drift = NxShell.wallClockDriftSeconds(
            "127.0.0.1",
            sshPort = ssh.port,
            telnetPort = reserveUnusedPort(),
        )
        assertNotNull(drift)
    }

    @Test
    fun `NxCapdtmReader 与 NxCapdtm 经由 SSH 完成探活 直读快照与断开`() = runBlocking {
        val ssh = FakeSshServer(allowBlankPassword = true).also { sshServer = it }.start()
        val reader = NxCapdtmReader("127.0.0.1") {
            NxShell.openSession("127.0.0.1", sshPort = ssh.port, telnetPort = reserveUnusedPort())
        }

        try {
            val snap1 = reader.read()
            assertNotNull(snap1)
            assertEquals("ssh", reader.transportName)
            assertTrue(reader.isConnected)
            assertEquals("ISO_100", snap1!!.iso)
            assertEquals("WB_AUTO", snap1.whiteBalance)
            assertEquals("METERING_SPOT", snap1.metering)
            assertEquals("DRIVE_SINGLE", snap1.driveMode)

            // 第二次读复用同一条连接（会跑一次 true 探活）
            val snap2 = reader.read()
            assertNotNull(snap2)
            assertEquals("ISO_100", snap2!!.iso)
        } finally {
            reader.disconnect()
            assertFalse(reader.isConnected)
            assertNull(reader.transportName)
        }
    }

    // ------------------------------------------------------------------ 测试桩

    private fun reserveUnusedPort(): Int =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    /**
     * 基于 Apache MINA SSHD 的轻量嵌入式 SSH 服务器：
     * 仅提供 Ed25519 主机密钥，模拟 Metol 的 `dropbear -B -r dropbear_ed25519_host_key`。
     */
    private class FakeSshServer(
        private val allowBlankPassword: Boolean,
    ) {
        private val server: SshServer = SshServer.setUpDefaultServer()
        val commandCount = AtomicInteger(0)
        val cameraWallTime = AtomicReference("2026-10-14 05:51:58")

        val port: Int
            get() = server.port

        fun start(): FakeSshServer {
            check(SecurityUtils.isEDDSACurveSupported()) { "Apache MINA SSHD EdDSA support not available" }
            val keyPair = SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA).generateKeyPair()
            server.host = "127.0.0.1"
            server.port = 0
            server.signatureFactories = listOf(BuiltinSignatures.ed25519)
            server.keyPairProvider = KeyPairProvider { _ -> listOf(keyPair) }
            server.passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                allowBlankPassword && username == "root" && password.isEmpty()
            }
            server.commandFactory = CommandFactory { _, command ->
                CannedCommand(command, commandCount, cameraWallTime)
            }
            server.start()
            return this
        }

        fun stop() {
            runCatching { server.stop() }
        }

        private class CannedCommand(
            private val command: String,
            private val counter: AtomicInteger,
            private val wallTime: AtomicReference<String>,
        ) : Command {
            private var out: OutputStream? = null
            private var callback: ExitCallback? = null
            private val stopLatch = CountDownLatch(1)

            override fun setInputStream(inStream: InputStream?) = Unit
            override fun setOutputStream(out: OutputStream?) {
                this.out = out
            }
            override fun setErrorStream(err: OutputStream?) = Unit
            override fun setExitCallback(callback: ExitCallback?) {
                this.callback = callback
            }

            override fun start(channel: ChannelSession?, env: Environment?) {
                counter.incrementAndGet()
                Thread {
                    try {
                        if (command.trim() == "slow") {
                            stopLatch.await(10, TimeUnit.SECONDS)
                            callback?.onExit(1)
                            return@Thread
                        }
                        val body = executeCanned(command, wallTime)
                        out?.write(body.toByteArray(Charsets.UTF_8))
                        out?.flush()
                        callback?.onExit(0)
                    } catch (_: Exception) {
                        callback?.onExit(1)
                    }
                }.apply { isDaemon = true }.start()
            }

            override fun destroy(channel: ChannelSession?) {
                stopLatch.countDown()
            }
        }
    }

    /**
     * 轻量模拟相机 telnetd（23 端口）：
     * 发送真实抓包同款 IAC 协商字节、回显命令、`st` 的前导 `\x00` 与无尾随空格的 `#` 提示符。
     */
    private class FakeTelnetServer {
        private var serverSocket: ServerSocket? = null
        @Volatile
        private var stopped = false
        val acceptCount = AtomicInteger(0)
        private val wallTime = AtomicReference("2026-10-14 05:51:58")

        val port: Int
            get() = serverSocket!!.localPort

        fun start(): FakeTelnetServer {
            val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            Thread {
                while (!stopped) {
                    val sock = try {
                        ss.accept()
                    } catch (_: IOException) {
                        break
                    }
                    acceptCount.incrementAndGet()
                    Thread { handleClient(sock) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
            return this
        }

        private fun handleClient(sock: Socket) {
            sock.use { s ->
                val out = s.getOutputStream()
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))

                // IAC DO ECHO, IAC WILL ECHO, 登录提示
                out.write(
                    byteArrayOf(
                        0xFF.toByte(), 0xFD.toByte(), 0x01,
                        0xFF.toByte(), 0xFB.toByte(), 0x01,
                    ),
                )
                out.write("drime5 login: ".toByteArray(Charsets.US_ASCII))
                out.flush()

                val user = reader.readLine() ?: return
                if (user.trim() != "root") return
                out.write("[root@drime5 ~]# ".toByteArray(Charsets.US_ASCII))
                out.flush()

                while (!stopped) {
                    val cmd = reader.readLine() ?: break
                    // 相机端开启回显
                    out.write("$cmd\r\n".toByteArray(Charsets.US_ASCII))
                    val body = executeCanned(cmd, wallTime)
                    if (body.isNotEmpty()) {
                        out.write(body.replace("\n", "\r\n").toByteArray(Charsets.UTF_8))
                    }
                    // 后续提示符不带尾随空格，复刻真实相机内核吞空格行为
                    out.write("[root@drime5 ~]#".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }
        }

        fun stop() {
            stopped = true
            runCatching { serverSocket?.close() }
        }
    }

    companion object {
        private fun executeCanned(command: String, wallTime: AtomicReference<String>): String {
            val c = command.trim()
            return when {
                c == "true" -> ""
                c == "which st" -> "/usr/bin/st\n"
                c.startsWith("date -s \"") -> {
                    val m = Regex("""date -s "([^"]+)"""").find(c)
                    val t = m?.groupValues?.get(1) ?: "2026-12-16 14:00:00"
                    wallTime.set(t)
                    "SET_RC=0\n"
                }
                c.startsWith("date '+%Y-%m-%d %H:%M:%S %Z'") -> "${wallTime.get()} KST\n"
                c.startsWith("date '+%Y-%m-%d %H:%M:%S'") -> "${wallTime.get()}\n"
                c.startsWith("df -h /mnt/mmc") ->
                    "/dev/mmcblk1p1  15G  3.1G  12G  21% /opt/storage/sdcard\n"
                c == "cat /proc/uptime" -> "1234.56 789.01\n"
                c == "st cap capdtm getusr ISO" -> "\u0000UserData is ISO_100 (0x50001)\n"
                c == "st cap capdtm getusr WB" -> "\u0000UserData is WB_AUTO (0x60000)\n"
                c == "st cap capdtm getusr METERING" -> "\u0000UserData is METERING_SPOT (0xd0002)\n"
                c == "st cap capdtm getusr DRIVE" -> "\u0000UserData is DRIVE_SINGLE (0x30000)\n"
                c == "st cap capdtm getusr IMAGEQUALITY" -> "\u0000UserData is IMAGEQUALITY_RAW_SUPERFINE (0x40004)\n"
                c == "st cap capdtm getusr IMAGESIZE" -> "\u0000UserData is IMAGESIZE_28M (0x20000)\n"
                c == "st cap capdtm getusr AFMODE" -> "\u0000UserData is AFMODE_SINGLE (0x10000)\n"
                c == "st cap capdtm getusr SHOOTINGMODE" -> "\u0000UserData is SHOOTINGMODE_MANUAL (0x10003)\n"
                c.startsWith("st cap capdtm getvar ") -> "\u0000Variable Data is 0x00000000_00000060\n"
                else -> ""
            }
        }
    }
}
