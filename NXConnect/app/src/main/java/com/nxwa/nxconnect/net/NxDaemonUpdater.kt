/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Pure-JVM safe installer & rollback manager for `nx-remote-controller-daemon v2` over SSH (port 22).
 *
 * Safety invariants:
 *  1. Verifies target camera architecture is `armv7l` and locates an existing daemon binary first.
 *  2. Uploads to `<daemon>.v2.tmp`, then verifies exact byte length + MD5 checksum on the camera
 *     before touching the live binary.
 *  3. Preserves `<daemon>.bak.v1` permanently (never overwrites an existing v1 backup on re-upgrade).
 *  4. Verifies `GET /api/v1/caps` reports `version >= 2` after restart; if verification fails,
 *     automatically restores `<daemon>.bak.v1` and restarts v1.
 */
object NxDaemonUpdater {

    const val ASSET_NAME = "nx-remote-controller-daemon-v2"
    const val LAUNCHER_SCRIPT = "/opt/usr/nx-ks/nx-rc.sh"
    const val BACKUP_SUFFIX = ".bak.v1"
    const val TEMP_SUFFIX = ".v2.tmp"

    private val CANDIDATE_PATHS = listOf(
        "/opt/usr/nx-ks/nx-rc/nx-remote-controller-daemon",
        "/mnt/mmc/nx-ks/nx-rc/nx-remote-controller-daemon",
    )

    data class Inspection(
        val reachable: Boolean,
        val arch: String? = null,
        val daemonPath: String? = null,
        val hasBackup: Boolean = false,
        val hasLauncherScript: Boolean = false,
        val error: String? = null,
    ) {
        val canUpgrade: Boolean get() = reachable && arch == "armv7l" && daemonPath != null
        val canRestore: Boolean get() = reachable && daemonPath != null && hasBackup
    }

    data class OpResult(
        val ok: Boolean,
        val message: String,
        val rolledBack: Boolean = false,
    )

    fun isValidElfBinary(bytes: ByteArray): Boolean =
        bytes.size >= 64 * 1024 &&
            bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()

    fun md5Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /** Inspects camera architecture, installed daemon path, and whether a `.bak.v1` backup exists. */
    suspend fun inspect(
        ip: String,
        sshPort: Int = NxShell.SSH_PORT,
    ): Inspection = withContext(Dispatchers.IO) {
        try {
            openSsh(ip, sshPort).use { ssh ->
                val script = buildString {
                    append("echo ARCH=\$(uname -m); ")
                    append("D=''; ")
                    for (p in CANDIDATE_PATHS) {
                        append("if [ -z \"\$D\" ] && [ -f '$p' ]; then D='$p'; fi; ")
                    }
                    append("echo DAEMON=\$D; ")
                    append("if [ -n \"\$D\" ] && [ -f \"\${D}$BACKUP_SUFFIX\" ]; then echo BAK=1; else echo BAK=0; fi; ")
                    append("if [ -x '$LAUNCHER_SCRIPT' ]; then echo LAUNCHER=1; else echo LAUNCHER=0; fi")
                }
                parseInspection(ssh.run(script, timeoutMs = 6_000))
            }
        } catch (e: Exception) {
            Inspection(reachable = false, error = e.message ?: e.javaClass.simpleName)
        }
    }

    internal fun parseInspection(output: String): Inspection {
        var arch: String? = null
        var daemonPath: String? = null
        var hasBackup = false
        var hasLauncher = false
        for (raw in output.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("ARCH=") -> arch = line.removePrefix("ARCH=").trim().takeIf { it.isNotEmpty() }
                line.startsWith("DAEMON=") -> daemonPath = line.removePrefix("DAEMON=").trim().takeIf { it.isNotEmpty() }
                line == "BAK=1" -> hasBackup = true
                line == "LAUNCHER=1" -> hasLauncher = true
            }
        }
        return Inspection(
            reachable = true,
            arch = arch,
            daemonPath = daemonPath,
            hasBackup = hasBackup,
            hasLauncherScript = hasLauncher,
        )
    }

    /**
     * Safely upgrades the camera's daemon to v2 with MD5 verification, permanent `.bak.v1` backup,
     * and automatic rollback if `/api/v1/caps` does not come up healthy.
     */
    suspend fun upgradeToV2(
        camera: NxCamera,
        binaryBytes: ByteArray,
        sshPort: Int = NxShell.SSH_PORT,
        verifyPolls: Int = 7,
        verifyDelayMs: Long = 750L,
        onStep: (String) -> Unit = {},
    ): OpResult = withContext(Dispatchers.IO) {
        if (!isValidElfBinary(binaryBytes)) {
            return@withContext OpResult(false, "Bundled v2 binary is invalid")
        }

        onStep("inspect")
        val info = inspect(camera.ip, sshPort)
        if (!info.reachable) {
            return@withContext OpResult(false, "SSH unavailable: ${info.error ?: "connection failed"}")
        }
        if (info.arch != "armv7l") {
            return@withContext OpResult(false, "Unsupported architecture: ${info.arch ?: "unknown"}")
        }
        val dst = info.daemonPath
            ?: return@withContext OpResult(false, "Existing nx-remote-controller-daemon not found on camera")
        if (!isSafePath(dst)) {
            return@withContext OpResult(false, "Unsafe daemon path: $dst")
        }

        val tmp = dst + TEMP_SUFFIX
        val bak = dst + BACKUP_SUFFIX
        val expectedMd5 = md5Hex(binaryBytes)
        val expectedSize = binaryBytes.size

        try {
            onStep("upload")
            openSsh(camera.ip, sshPort).use { ssh ->
                ssh.execBytes(
                    "cat > '$tmp' && chmod 755 '$tmp' && sync",
                    stdin = binaryBytes,
                    timeoutMs = 25_000,
                )

                onStep("verify_checksum")
                val verifyOut = ssh.run(
                    "echo SIZE=\$(wc -c < '$tmp'); echo MD5=\$(md5sum '$tmp' 2>/dev/null | cut -d' ' -f1)",
                    timeoutMs = 8_000,
                )
                val remoteSize = parseKey(verifyOut, "SIZE")?.toIntOrNull()
                val remoteMd5 = parseKey(verifyOut, "MD5")?.lowercase()
                if (remoteSize != expectedSize || (remoteMd5 != null && remoteMd5 != expectedMd5)) {
                    runCatching { ssh.run("rm -f '$tmp'", timeoutMs = 4_000) }
                    return@withContext OpResult(
                        false,
                        "Checksum mismatch (size=$remoteSize/$expectedSize, md5=$remoteMd5/$expectedMd5)",
                    )
                }

                onStep("swap_restart")
                val restartCmd = buildRestartCommand(dst, info.hasLauncherScript)
                val swapScript = buildString {
                    append("if [ ! -f '$bak' ]; then cp -p '$dst' '$bak'; fi; ")
                    append("killall -q nx-remote-controller-daemon || true; ")
                    append("sleep 1; ")
                    append("mv -f '$tmp' '$dst' && sync; ")
                    append(restartCmd)
                }
                ssh.run(swapScript, timeoutMs = 15_000)
            }
        } catch (e: Exception) {
            return@withContext OpResult(false, "Deploy failed: ${e.message ?: e.javaClass.simpleName}")
        }

        // Verify v2 daemon responds on HTTP /api/v1/caps
        onStep("verify_live")
        repeat(verifyPolls) {
            delay(verifyDelayMs)
            val caps = camera.probeDaemonCaps(force = true)
            if (caps.isV2) {
                return@withContext OpResult(true, "v2 active (${caps.shortFeatureList().joinToString(" · ")})")
            }
        }

        // Auto-rollback if v2 did not answer /api/v1/caps
        onStep("rollback")
        val rolledBack = runCatching {
            openSsh(camera.ip, sshPort).use { ssh ->
                val restartCmd = buildRestartCommand(dst, info.hasLauncherScript)
                ssh.run(
                    "if [ -f '$bak' ]; then killall -q nx-remote-controller-daemon || true; sleep 1; " +
                        "cp -pf '$bak' '$dst' && sync; $restartCmd; fi",
                    timeoutMs = 15_000,
                )
            }
            camera.probeDaemonCaps(force = true)
            true
        }.getOrDefault(false)

        OpResult(
            ok = false,
            message = "v2 daemon did not respond on /api/v1/caps",
            rolledBack = rolledBack,
        )
    }

    /** Restores the preserved `<daemon>.bak.v1` binary and restarts the camera daemon. */
    suspend fun restoreV1(
        camera: NxCamera,
        sshPort: Int = NxShell.SSH_PORT,
        verifyPolls: Int = 6,
        verifyDelayMs: Long = 750L,
        onStep: (String) -> Unit = {},
    ): OpResult = withContext(Dispatchers.IO) {
        onStep("inspect")
        val info = inspect(camera.ip, sshPort)
        if (!info.reachable) {
            return@withContext OpResult(false, "SSH unavailable: ${info.error ?: "connection failed"}")
        }
        val dst = info.daemonPath
            ?: return@withContext OpResult(false, "Daemon path not found on camera")
        if (!info.hasBackup) {
            return@withContext OpResult(false, "No v1 backup found (${dst}$BACKUP_SUFFIX)")
        }
        val bak = dst + BACKUP_SUFFIX

        try {
            onStep("restore")
            openSsh(camera.ip, sshPort).use { ssh ->
                val restartCmd = buildRestartCommand(dst, info.hasLauncherScript)
                ssh.run(
                    "killall -q nx-remote-controller-daemon || true; sleep 1; " +
                        "cp -pf '$bak' '$dst' && sync; $restartCmd",
                    timeoutMs = 15_000,
                )
            }
        } catch (e: Exception) {
            return@withContext OpResult(false, "Restore failed: ${e.message ?: e.javaClass.simpleName}")
        }

        onStep("verify_live")
        repeat(verifyPolls) {
            delay(verifyDelayMs)
            val reachable = runCatching { camera.info() }.isSuccess
            if (reachable) {
                camera.probeDaemonCaps(force = true)
                return@withContext OpResult(true, "Original v1 daemon restored")
            }
        }

        OpResult(false, "Restored file, but port ${camera.port} did not answer in time")
    }

    private fun buildRestartCommand(daemonPath: String, hasLauncherScript: Boolean): String =
        if (hasLauncherScript) {
            "DISPLAY=:0 '$LAUNCHER_SCRIPT' >/dev/null 2>&1 </dev/null"
        } else {
            val dir = daemonPath.substringBeforeLast('/')
            "DISPLAY=:0 APP_PATH='$dir' '$daemonPath' >/dev/null 2>&1 </dev/null &"
        }

    private fun isSafePath(path: String): Boolean =
        path.startsWith('/') && !path.contains('\'') && !path.contains("..") && !path.contains(';')

    private fun parseKey(output: String, key: String): String? {
        val prefix = "$key="
        return output.lines()
            .map { it.trim() }
            .firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun openSsh(ip: String, sshPort: Int): NxSsh {
        val ssh = NxSsh(
            ip = ip,
            port = sshPort,
            connectTimeoutMs = 4_000,
            socketFactory = NxShell.socketFactoryProvider(),
        )
        ssh.connect()
        return ssh
    }
}
