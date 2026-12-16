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

import java.io.Closeable
import java.io.IOException

/**
 * 相机端调试 shell 会话抽象（纯 JVM，不依赖 Android 类）。
 *
 * 相机端第三方的远程命令行通路因 mod 版本不同而异：
 *  - 新版 Metol（2026-11 起）只提供 Dropbear SSH（22 端口，root 空密码 / 公钥）；
 *  - 经典 NX-KS / nx-remote-controller-mod 提供 telnetd（23 端口，root 免密）。
 *
 * 上层（[NxShell]、[NxCapdtm]、[NxCapdtmReader]）统一面向本接口编程，
 * 由 [NxShell.openSession] 自动执行「SSH 22 优先 → Telnet 23 回退」。
 */
interface NxShellSession : Closeable {

    /** 传输通道名称，用于日志与测试断言（例如 `"ssh"` / `"telnet"`） */
    val transportName: String

    /** 当前会话是否处于已连接状态 */
    val isConnected: Boolean

    /** 建立连接并完成认证 */
    @Throws(IOException::class)
    fun connect()

    /** 执行单行命令并返回去除噪声后的标准输出 */
    @Throws(IOException::class)
    fun run(command: String, timeoutMs: Int = DEFAULT_COMMAND_TIMEOUT_MS): String

    /** 探测用：失败返回 null 而不抛出异常 */
    fun tryRun(command: String, timeoutMs: Int = DEFAULT_COMMAND_TIMEOUT_MS): String? =
        try {
            run(command, timeoutMs)
        } catch (_: IOException) {
            null
        }

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS = 12_000
    }
}
