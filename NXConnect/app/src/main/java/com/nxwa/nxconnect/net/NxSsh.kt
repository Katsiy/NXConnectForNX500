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

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 相机端 Dropbear SSH（22 端口）客户端。
 *
 * ## 与相机端的协议契合点
 *
 * Metol（2026-11 起退役 telnet/FTP 后）默认以如下参数拉起 Dropbear 2024.86：
 * `dropbear -F -B -p 22 -r /opt/usr/nx-ks/dropbear/dropbear_ed25519_host_key`
 *
 * - **主机密钥仅生成 `ed25519`**：由 `com.github.mwiede:jsch` + `bcprov-jdk18on` 支撑，
 *   兼容 Android 7.0（API 24）起的全版本系统。
 * - **`-B` 允许空密码登录**：必须显式调用 `setPassword("")`（不能传 null）并把
 *   `PreferredAuthentications` 设为 `password,keyboard-interactive`，确保发出空密码认证包。
 * - **走 SSH `exec` 通道**：每条命令独立执行并拿完整 stdout，彻底避开 telnet 的
 *   IAC 协商、回显与行尾提示符正则问题；仍保留 `\x00` 剔除（`st` 命令输出自带 NUL）。
 */
class NxSsh(
    private val ip: String,
    private val port: Int = DEFAULT_PORT,
    private val user: String = DEFAULT_USER,
    private val password: String = "",
    private val connectTimeoutMs: Int = 3_000,
    private val socketFactory: SocketFactory? = null,
    private val privateKeyPem: ByteArray? = null,
) : NxShellSession {

    private var session: Session? = null
    private val lock = Any()

    @Volatile
    private var closed = false

    override val transportName: String = "ssh"

    override val isConnected: Boolean
        get() = !closed && session?.isConnected == true

    @Throws(IOException::class)
    override fun connect() {
        close()
        closed = false
        try {
            val jsch = JSch()
            if (privateKeyPem != null) {
                jsch.addIdentity("nx-camera", privateKeyPem, null, null)
            }
            val s = jsch.getSession(user, ip, port)
            // 显式传空串而非 null，促使 JSch 对 dropbear -B 发送空密码认证
            s.setPassword(password.toByteArray(Charsets.UTF_8))
            s.userInfo = NonInteractiveUserInfo(password)
            s.setConfig("StrictHostKeyChecking", "no")
            s.setConfig("UseDNS", "no")
            s.setConfig(
                "PreferredAuthentications",
                if (privateKeyPem != null) {
                    "publickey,password,keyboard-interactive"
                } else {
                    "password,keyboard-interactive"
                },
            )
            socketFactory?.let { sf ->
                s.setSocketFactory(JschSocketFactoryAdapter(sf, connectTimeoutMs))
            }
            s.connect(connectTimeoutMs)
            session = s
        } catch (e: JSchException) {
            close()
            throw IOException("SSH 连接失败：${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: Exception) {
            close()
            throw IOException("SSH 连接失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    @Throws(IOException::class)
    override fun run(command: String, timeoutMs: Int): String = synchronized(lock) {
        require(!command.contains('\n')) { "命令不能含换行" }
        val s = session
        if (!isConnected || s == null) throw IOException("SSH 未连接")

        var channel: ChannelExec? = null
        try {
            channel = s.openChannel("exec") as ChannelExec
            channel.setCommand(command)
            channel.inputStream = null
            val errBuf = ByteArrayOutputStream()
            channel.setErrStream(errBuf)
            val stdout = channel.inputStream
            channel.connect(timeoutMs.coerceAtMost(connectTimeoutMs))

            val outBuf = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                while (stdout.available() > 0) {
                    val toRead = minOf(chunk.size, stdout.available())
                    val n = stdout.read(chunk, 0, toRead)
                    if (n <= 0) break
                    outBuf.write(chunk, 0, n)
                }
                if (channel.isClosed) {
                    if (stdout.available() > 0) continue
                    break
                }
                if (System.currentTimeMillis() >= deadline) {
                    runCatching { channel.disconnect() }
                    throw IOException("命令超时：$command")
                }
                try {
                    Thread.sleep(15L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("命令被中断：$command")
                }
            }

            val rawOut = outBuf.toString(Charsets.UTF_8.name())
            val raw = if (rawOut.isEmpty() && errBuf.size() > 0) {
                errBuf.toString(Charsets.UTF_8.name())
            } else {
                rawOut
            }
            return raw.replace("\u0000", "").replace("\r", "").trim()
        } catch (e: IOException) {
            throw e
        } catch (e: JSchException) {
            throw IOException("SSH 执行失败（$command）：${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: Exception) {
            throw IOException("SSH 执行异常（$command）：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            runCatching { channel?.disconnect() }
        }
    }

    /**
     * 执行命令并读取原始二进制 stdout（不做 UTF-8 解码与 NUL 剔除），可选通过 stdin 发送二进制数据。
     * 用于向相机读写 19,712 B LUT 槽表等二进制文件（Dropbear 不一定启用 SFTP 子系统，exec 管道通用可靠）。
     */
    @Throws(IOException::class)
    fun execBytes(
        command: String,
        stdin: ByteArray? = null,
        timeoutMs: Int = 15_000,
    ): ByteArray = synchronized(lock) {
        require(!command.contains('\n')) { "命令不能含换行" }
        val s = session
        if (!isConnected || s == null) throw IOException("SSH 未连接")

        var channel: ChannelExec? = null
        try {
            channel = s.openChannel("exec") as ChannelExec
            channel.setCommand(command)
            val errBuf = ByteArrayOutputStream()
            channel.setErrStream(errBuf)
            val stdout = channel.inputStream
            val outPipe = if (stdin != null) channel.outputStream else null
            if (stdin == null) channel.inputStream = null

            channel.connect(timeoutMs.coerceAtMost(connectTimeoutMs))

            if (stdin != null && outPipe != null) {
                outPipe.write(stdin)
                outPipe.flush()
                outPipe.close()
            }

            val outBuf = ByteArrayOutputStream(maxOf(4096, stdin?.size ?: 4096))
            val chunk = ByteArray(16 * 1024)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                while (stdout.available() > 0) {
                    val toRead = minOf(chunk.size, stdout.available())
                    val n = stdout.read(chunk, 0, toRead)
                    if (n <= 0) break
                    outBuf.write(chunk, 0, n)
                }
                if (channel.isClosed) {
                    if (stdout.available() > 0) continue
                    break
                }
                if (System.currentTimeMillis() >= deadline) {
                    runCatching { channel.disconnect() }
                    throw IOException("SSH 二进制传输超时：$command")
                }
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("SSH 二进制传输被中断：$command")
                }
            }

            val exit = channel.exitStatus
            if (exit != 0 && exit != -1) {
                val err = errBuf.toString(Charsets.UTF_8.name()).trim()
                throw IOException("SSH 命令失败 (rc=$exit)：${err.ifEmpty { command }}")
            }
            return outBuf.toByteArray()
        } catch (e: IOException) {
            throw e
        } catch (e: JSchException) {
            throw IOException("SSH 二进制执行失败：${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: Exception) {
            throw IOException("SSH 二进制执行异常：${e.message ?: e.javaClass.simpleName}", e)
        } finally {
            runCatching { channel?.disconnect() }
        }
    }

    override fun close() {
        closed = true
        val s = session
        session = null
        runCatching { s?.disconnect() }
    }

    private class NonInteractiveUserInfo(
        private val pw: String,
    ) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = pw
        override fun promptPassword(message: String?): Boolean = true
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = true
        override fun showMessage(message: String?) = Unit
        override fun promptKeyboardInteractive(
            destination: String?,
            name: String?,
            instruction: String?,
            prompt: Array<out String>?,
            echo: BooleanArray?,
        ): Array<String> = Array(prompt?.size ?: 0) { pw }
    }

    private class JschSocketFactoryAdapter(
        private val delegate: SocketFactory,
        private val timeoutMs: Int,
    ) : com.jcraft.jsch.SocketFactory {
        override fun createSocket(host: String, port: Int): Socket {
            val sock = delegate.createSocket()
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            return sock
        }

        override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
        override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
    }

    companion object {
        const val DEFAULT_PORT = 22
        const val DEFAULT_USER = "root"
    }
}
