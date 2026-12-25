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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.net.SocketFactory

/**
 * 相机 shell 通道入口：**SSH 22 优先，自动回退 Telnet 23**。
 *
 * 为什么需要它：daemon 是个用户态程序，很多信息它给不了 ——
 *  - `/api/v1/camera/status` 的 `battery_percent` 恒为 -1（硬件不暴露百分比）
 *  - 无法设置相机时间、读取 SD 卡余量或运行 `st` 调试命令
 *
 * 相机端组件提供两种远程 shell：
 *  - 新版 Metol（2026-11 起退役 telnet/FTP）：Dropbear SSH（22 端口，root 空密码 `-B` / 公钥）；
 *  - 经典 NX-KS / nx-remote-controller-mod：telnetd（23 端口，root 免密）。
 *
 * 本类保持纯 JVM（不直接依赖 Android 类），网络绑定与日志钩子分别通过
 * [socketFactoryProvider] 与 [logger] 在应用启动时注入。
 */
object NxShell {

    const val SSH_PORT = 22
    const val TELNET_PORT = 23
    const val PORT = TELNET_PORT

    /** 一次查询的超时基线 */
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val TOTAL_TIMEOUT_MS = 12_000

    /** Android 侧注入绑定到相机热点网络的 SocketFactory；测试环境留 null */
    @Volatile
    var socketFactoryProvider: () -> SocketFactory? = { null }

    /** 轻量日志钩子（由 NxApp.onCreate 注入） */
    @Volatile
    var logger: ((String) -> Unit)? = null

    class ShellResult(
        val ok: Boolean,
        val output: String,
        val error: String? = null,
        val transport: String? = null,
    ) {
        /** 从输出里取某个标记后的第一行 */
        fun after(marker: String): String? = output
            .substringAfter(marker, "")
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()

        /** 取形如 NAME=value 的结果 */
        fun value(name: String): String? = Regex("""(?m)^\s*${Regex.escape(name)}=?(.*)$""")
            .find(output)
            ?.groupValues?.get(1)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * 打开一条已认证的相机 shell 会话：**SSH 优先，失败自动回退 Telnet**。
     *
     * @throws IOException 双通道均连接或登录失败，消息中包含两路原因
     */
    @Throws(IOException::class)
    fun openSession(
        ip: String,
        sshPort: Int = SSH_PORT,
        telnetPort: Int = TELNET_PORT,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        socketFactory: SocketFactory? = socketFactoryProvider(),
    ): NxShellSession {
        val ssh = NxSsh(
            ip = ip,
            port = sshPort,
            connectTimeoutMs = connectTimeoutMs,
            socketFactory = socketFactory,
        )
        val sshErr = try {
            ssh.connect()
            return ssh
        } catch (e: Exception) {
            runCatching { ssh.close() }
            e.message ?: e.javaClass.simpleName
        }

        val telnet = NxTelnet(
            ip = ip,
            port = telnetPort,
            connectTimeoutMs = connectTimeoutMs,
            socketFactory = socketFactory,
        )
        val telnetErr = try {
            telnet.connect()
            return telnet
        } catch (e: Exception) {
            runCatching { telnet.close() }
            e.message ?: e.javaClass.simpleName
        }

        throw IOException("SSH($sshPort) 失败：$sshErr；Telnet($telnetPort) 失败：$telnetErr")
    }

    /**
     * 连上相机跑一批 shell 命令。
     * 失败时返回 ok=false 且带上可读原因，绝不抛异常给调用方。
     */
    suspend fun run(
        ip: String,
        commands: List<String>,
        timeoutMs: Long = TOTAL_TIMEOUT_MS.toLong(),
        sshPort: Int = SSH_PORT,
        telnetPort: Int = TELNET_PORT,
    ): ShellResult = withContext(Dispatchers.IO) {
        try {
            openSession(ip, sshPort = sshPort, telnetPort = telnetPort).use { session ->
                val deadline = System.currentTimeMillis() + timeoutMs
                val sb = StringBuilder()
                for (cmd in commands) {
                    val remaining = (deadline - System.currentTimeMillis())
                        .coerceIn(1_000L, NxShellSession.DEFAULT_COMMAND_TIMEOUT_MS.toLong())
                        .toInt()
                    val clean = session.run(cmd, remaining)
                    sb.append(clean).append('\n')
                }
                ShellResult(
                    ok = true,
                    output = sb.toString(),
                    transport = session.transportName,
                )
            }
        } catch (e: Exception) {
            ShellResult(false, "", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 设置相机时间。
     *
     * ★ 用**墙上时间字符串**，不用 `@epoch`（真机踩过的坑，用户实测报过）：
     * `date -s @<epoch>` 设的是绝对时间（UTC），显示时要经相机时区换算。
     * 而相机时区实测是 **KST(UTC+9)**，用户实际在 UTC+8 —— 结果相机比手机**快 1 小时**。
     * 改成 `date -s "YYYY-MM-DD HH:MM:SS"` 后，相机按自己时区解释该字符串，
     * **显示时间就等于传入的字符串**，与手机一致（真机验证：设置后读回完全一致）。
     *
     * 传 null 表示用手机当前本地时间。
     *
     * @return (是否成功, 说明)
     */
    suspend fun setTime(
        ip: String,
        epochSeconds: Long? = null,
        sshPort: Int = SSH_PORT,
        telnetPort: Int = TELNET_PORT,
    ): Pair<Boolean, String> {
        // 手机本地墙上时间（用户看到的那个时间）
        val wall = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(epochSeconds?.times(1000) ?: System.currentTimeMillis()))

        val res = run(
            ip,
            listOf(
                // 双引号包住，避免空格被当成多个参数
                "date -s \"$wall\"; echo SET_RC=\$?",
                "date '+%Y-%m-%d %H:%M:%S'",
            ),
            sshPort = sshPort,
            telnetPort = telnetPort,
        )
        if (!res.ok) return false to (res.error ?: "shell 不可用")
        val rc = res.output.lines()
            .firstOrNull { it.trim().startsWith("SET_RC=") }
            ?.substringAfter('=')
            ?.trim()
        if (rc != "0") {
            return false to "date -s 失败（rc=${rc ?: "无输出"}）"
        }
        val readBack = res.output.lines()
            .firstOrNull { it.matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")) }
            ?.trim()
        logger?.invoke("相机时间已同步（${res.transport ?: "shell"}）：目标 $wall，读回 $readBack")
        return true to (readBack ?: wall)
    }

    /**
     * 读相机当前时间与**手机本地时间**的偏差（秒）。
     *
     * 注意比较的是"墙上时间"而不是 UTC 绝对时间 —— 用户关心的是相机显示的时间
     * 是否与手机一致，而不是底层 epoch 是否相同（相机时区可能设错）。
     */
    suspend fun wallClockDriftSeconds(
        ip: String,
        sshPort: Int = SSH_PORT,
        telnetPort: Int = TELNET_PORT,
    ): Long? {
        val res = run(
            ip,
            listOf("date '+%Y-%m-%d %H:%M:%S'"),
            sshPort = sshPort,
            telnetPort = telnetPort,
        )
        if (!res.ok) return null
        val line = res.output.lines()
            .firstOrNull { it.matches(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")) }
            ?.trim()
            ?: return null
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            val cam = fmt.parse(line) ?: return null
            // 手机本地"墙上时间"对应的 epoch
            val phoneWall = fmt.parse(fmt.format(java.util.Date()))!!
            (cam.time - phoneWall.time) / 1000
        } catch (e: Exception) {
            null
        }
    }
}
