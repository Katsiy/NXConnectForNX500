/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.lut

import com.nxwa.nxconnect.data.MiniJson
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxShell
import com.nxwa.nxconnect.net.NxSsh
import java.io.IOException
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Pure-JVM repository for managing Metol 3D LUTs on the camera over SSH (port 22).
 *
 * Wraps `/opt/usr/nx-ks/lut.sh` and follows every Metol on-device safety rule:
 *  - Deletions move to `/mnt/mmc/looks/_trash/` (never `rm` directly on exFAT)
 *  - Uploads write to `.tmp`, `sync`, then `mv -f` and clear `/tmp/nxui-look*.rec`
 *  - LUT names are strictly validated (`^[A-Za-z0-9_-]{1,12}$`, no leading `_`)
 */
object NxLutRepo {

    const val LUT_SCRIPT = "/opt/usr/nx-ks/lut.sh"
    const val LOOKS_DIR = "/mnt/mmc/looks"
    const val VLOG_DIR = "/mnt/mmc/looks/_vlog"
    const val TRASH_DIR = "/mnt/mmc/looks/_trash"
    const val ORDER_FILE = "/mnt/mmc/lut/state/order"
    const val STOCK_A17_FILE = "/mnt/mmc/looks/_stock_A17.bin"

    enum class Domain { STANDARD, VLOG }

    data class LutItem(
        val name: String,
        val domain: Domain,
        val favorite: Boolean = false,
        val active: Boolean = false,
    )

    data class CameraLutState(
        val supported: Boolean,
        val activeLabel: String?,
        val stockPresent: Boolean,
        val standard: List<LutItem>,
        val vlog: List<LutItem>,
        val trashFiles: List<String>,
        val error: String? = null,
    ) {
        /** Extracts the base look name from `ACTIVE foo`, `strength:foo@50%(stock)`, etc. */
        val activeBaseName: String?
            get() {
                val raw = activeLabel?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                return when {
                    raw.startsWith("strength:") -> raw.removePrefix("strength:").substringBefore('@')
                    raw.startsWith("mix:") || raw.startsWith("blend:") -> null
                    else -> raw
                }
            }
    }

    data class OpResult(
        val ok: Boolean,
        val message: String,
    )

    /** Quick capability check: does the camera have Metol's `lut.sh` installed? */
    suspend fun isSupported(ip: String, sshPort: Int = NxShell.SSH_PORT): Boolean =
        withContext(Dispatchers.IO) {
            val res = NxShell.run(
                ip = ip,
                commands = listOf("[ -x $LUT_SCRIPT ] && echo METOL_LUT_OK || echo METOL_LUT_NO"),
                timeoutMs = 5_000L,
                sshPort = sshPort,
            )
            res.ok && res.output.contains("METOL_LUT_OK")
        }

    /** Loads status, standard list (with favorites & order), V-Log list, and trash (v2 HTTP fast path -> SSH fallback). */
    suspend fun loadState(
        ip: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): CameraLutState =
        withContext(Dispatchers.IO) {
            if (camera != null && camera.daemonCaps.lut) {
                val httpState = runCatching {
                    val r = camera.httpGet("/api/v1/lut/state", 8_000)
                    if (r.code == 200 && r.bytes.isNotEmpty()) {
                        parseStateJson(r.bytes.toString(Charsets.UTF_8))
                    } else null
                }.getOrNull()
                if (httpState != null) return@withContext httpState
            }
            val script = buildString {
                append("if [ ! -x $LUT_SCRIPT ]; then echo __NO_METOL__; exit 0; fi; ")
                append("echo __STATUS__; sh $LUT_SCRIPT status 2>&1; ")
                append("sh $LUT_SCRIPT list >/dev/null 2>&1; ")
                append("echo __ORDER__; [ -f $ORDER_FILE ] && cat $ORDER_FILE 2>/dev/null; ")
                append("echo __VLOG__; sh $LUT_SCRIPT list --vlog 2>/dev/null; ")
                append("echo __TRASH__; [ -d $TRASH_DIR ] && ls -1 $TRASH_DIR 2>/dev/null")
            }
            val res = NxShell.run(
                ip = ip,
                commands = listOf(script),
                timeoutMs = 15_000L,
                sshPort = sshPort,
            )
            if (!res.ok) {
                return@withContext CameraLutState(
                    supported = false,
                    activeLabel = null,
                    stockPresent = false,
                    standard = emptyList(),
                    vlog = emptyList(),
                    trashFiles = emptyList(),
                    error = res.error ?: "SSH unavailable",
                )
            }
            parseStateOutput(res.output)
        }

    /** Parses v2 daemon `GET /api/v1/lut/state` JSON response. */
    internal fun parseStateJson(json: String): CameraLutState {
        val o = MiniJson.parseObject(json)
        if (MiniJson.bool(o, "supported") != true) {
            return CameraLutState(
                supported = false,
                activeLabel = null,
                stockPresent = false,
                standard = emptyList(),
                vlog = emptyList(),
                trashFiles = emptyList(),
            )
        }
        val activeLabel = MiniJson.str(o, "active")?.takeIf { it.isNotBlank() }
        val stockPresent = MiniJson.bool(o, "stock") == true
        val activeBase = when {
            activeLabel == null -> null
            activeLabel.startsWith("strength:") -> activeLabel.removePrefix("strength:").substringBefore('@')
            activeLabel.startsWith("mix:") || activeLabel.startsWith("blend:") -> null
            else -> activeLabel
        }
        val stdItems = mutableListOf<LutItem>()
        val seenStd = linkedSetOf<String>()
        for (raw in MiniJson.arr(o["standard"]).orEmpty()) {
            val m = MiniJson.obj(raw) ?: continue
            val name = MiniJson.str(m, "name")?.trim().orEmpty()
            if (name.isEmpty() || name.startsWith('_') || !seenStd.add(name)) continue
            stdItems += LutItem(
                name = name,
                domain = Domain.STANDARD,
                favorite = MiniJson.bool(m, "fav") == true,
                active = (name == activeBase),
            )
        }
        val vlogItems = MiniJson.stringList(o["vlog"])
            .distinct()
            .filter { it.isNotBlank() && !it.startsWith('_') }
            .map { name ->
                LutItem(
                    name = name,
                    domain = Domain.VLOG,
                    favorite = false,
                    active = (name == activeBase),
                )
            }
        val trashFiles = MiniJson.stringList(o["trash"])
            .filter { it.endsWith(".bin") || it.endsWith(".cube") }
            .sorted()

        return CameraLutState(
            supported = true,
            activeLabel = activeLabel,
            stockPresent = stockPresent,
            standard = stdItems,
            vlog = vlogItems,
            trashFiles = trashFiles,
        )
    }

    internal fun parseStateOutput(output: String): CameraLutState {
        if (output.contains("__NO_METOL__")) {
            return CameraLutState(
                supported = false,
                activeLabel = null,
                stockPresent = false,
                standard = emptyList(),
                vlog = emptyList(),
                trashFiles = emptyList(),
            )
        }

        val sections = mutableMapOf<String, MutableList<String>>()
        var cur: MutableList<String>? = null
        for (rawLine in output.lines()) {
            val line = rawLine.trim()
            if (line.startsWith("__") && line.endsWith("__")) {
                cur = sections.getOrPut(line) { mutableListOf() }
            } else if (line.isNotEmpty()) {
                cur?.add(line)
            }
        }

        var activeLabel: String? = null
        var stockPresent = false
        for (line in sections["__STATUS__"].orEmpty()) {
            when {
                line.startsWith("ACTIVE ") -> activeLabel = line.removePrefix("ACTIVE ").trim()
                line == "IDLE" -> activeLabel = null
                line.startsWith("STOCK") -> stockPresent = line.contains("present")
            }
        }

        val activeBase = when {
            activeLabel == null -> null
            activeLabel.startsWith("strength:") -> activeLabel.removePrefix("strength:").substringBefore('@')
            activeLabel.startsWith("mix:") || activeLabel.startsWith("blend:") -> null
            else -> activeLabel
        }

        val seenStd = linkedSetOf<String>()
        val stdItems = mutableListOf<LutItem>()
        for (line in sections["__ORDER__"].orEmpty()) {
            val fav = line.startsWith('*')
            val name = line.removePrefix("*").trim()
            if (name.isEmpty() || name.startsWith('_') || !seenStd.add(name)) continue
            stdItems += LutItem(
                name = name,
                domain = Domain.STANDARD,
                favorite = fav,
                active = (name == activeBase),
            )
        }

        val seenVlog = linkedSetOf<String>()
        val vlogItems = mutableListOf<LutItem>()
        for (line in sections["__VLOG__"].orEmpty()) {
            val name = line.trim()
            if (name.isEmpty() || name.startsWith('_') || !seenVlog.add(name)) continue
            vlogItems += LutItem(
                name = name,
                domain = Domain.VLOG,
                favorite = false,
                active = (name == activeBase),
            )
        }

        val trashFiles = sections["__TRASH__"].orEmpty()
            .filter { it.endsWith(".bin") || it.endsWith(".cube") }
            .sorted()

        return CameraLutState(
            supported = true,
            activeLabel = activeLabel,
            stockPresent = stockPresent,
            standard = stdItems,
            vlog = vlogItems,
            trashFiles = trashFiles,
        )
    }

    /** Downloads a native 19,712 B `.bin` table for phone preview (v2 HTTP fast path -> SSH fallback). */
    suspend fun downloadLutSlot(
        ip: String,
        name: String,
        domain: Domain,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        require(NxLutCodec.isValidLutName(name)) { "Invalid LUT name: $name" }
        if (camera != null && camera.daemonCaps.lut) {
            val dom = if (domain == Domain.VLOG) "vlog" else "std"
            val r = runCatching {
                camera.httpGet("/api/v1/lut/file?name=${enc(name)}&domain=$dom", 12_000)
            }.getOrNull()
            if (r != null && r.code == 200 && r.bytes.isNotEmpty()) {
                return@withContext if (r.header("X-LUT-Format").equals("cube", ignoreCase = true)) {
                    NxLutCodec.compileCubeToNativeSlot(NxLutCodec.parseCube(r.bytes.toString(Charsets.UTF_8)))
                } else {
                    if (!NxLutCodec.isValidNativeSlot(r.bytes)) {
                        throw IOException("Unexpected LUT size: ${r.bytes.size} bytes")
                    }
                    r.bytes
                }
            }
        }
        val ssh = openSsh(ip, sshPort)
        ssh.use { s ->
            val binPath = if (domain == Domain.VLOG) "$VLOG_DIR/$name.bin" else "$LOOKS_DIR/$name.bin"
            val cubePath = "$LOOKS_DIR/$name.cube"
            // Prefer native .bin; if only .cube exists in standard dir, download .cube and compile locally in Kotlin
            val probe = s.run("[ -f '$binPath' ] && echo BIN || ([ -f '$cubePath' ] && echo CUBE || echo NONE)")
            when (probe.trim()) {
                "BIN" -> {
                    val bytes = s.execBytes("cat '$binPath'", timeoutMs = 10_000)
                    if (!NxLutCodec.isValidNativeSlot(bytes)) {
                        throw IOException("Unexpected LUT size: ${bytes.size} bytes")
                    }
                    bytes
                }
                "CUBE" -> {
                    val cubeBytes = s.execBytes("cat '$cubePath'", timeoutMs = 15_000)
                    val cube = NxLutCodec.parseCube(cubeBytes.toString(Charsets.UTF_8))
                    NxLutCodec.compileCubeToNativeSlot(cube)
                }
                else -> throw IOException("LUT file not found on camera: $name")
            }
        }
    }

    /** Downloads camera factory A17 table (`_stock_A17.bin`) if present, or returns null. */
    suspend fun downloadStockA17(
        ip: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            if (camera != null && camera.daemonCaps.lut) {
                val r = runCatching {
                    camera.httpGet("/api/v1/lut/file?domain=stock", 8_000)
                }.getOrNull()
                if (r != null) {
                    return@withContext if (r.code == 200 && NxLutCodec.isValidNativeSlot(r.bytes)) r.bytes else null
                }
            }
            try {
                val ssh = openSsh(ip, sshPort)
                ssh.use { s ->
                    val exists = s.run("[ -s '$STOCK_A17_FILE' ] && echo YES || echo NO").trim()
                    if (exists != "YES") return@withContext null
                    val bytes = s.execBytes("cat '$STOCK_A17_FILE'", timeoutMs = 10_000)
                    bytes.takeIf { NxLutCodec.isValidNativeSlot(it) }
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun apply(
        ip: String,
        name: String,
        strengthPct: Int = 100,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult =
        withContext(Dispatchers.IO) {
            if (!NxLutCodec.isValidLutName(name)) return@withContext OpResult(false, "Invalid LUT name")
            val pct = strengthPct.coerceIn(0, 100)
            if (pct == 0) return@withContext off(ip, sshPort, camera)
            if (camera != null && camera.daemonCaps.lut) {
                httpOp(camera, "/api/v1/lut/apply?name=${enc(name)}&strength=$pct")?.let { return@withContext it }
            }
            val cmd = if (pct >= 100) {
                "sh $LUT_SCRIPT apply '$name' 2>&1"
            } else {
                // Auto-dump factory A17 once if missing so 0% strength matches factory output
                "([ -s '$STOCK_A17_FILE' ] || sh $LUT_SCRIPT stock >/dev/null 2>&1); sh $LUT_SCRIPT strength '$name' $pct 2>&1"
            }
            runLutCmd(ip, cmd, sshPort)
        }

    suspend fun off(
        ip: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult {
        if (camera != null && camera.daemonCaps.lut) {
            httpOp(camera, "/api/v1/lut/off")?.let { return it }
        }
        return runLutCmd(ip, "sh $LUT_SCRIPT off 2>&1", sshPort)
    }

    suspend fun toggleFav(
        ip: String,
        name: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult {
        if (!NxLutCodec.isValidLutName(name)) return OpResult(false, "Invalid LUT name")
        if (camera != null && camera.daemonCaps.lut) {
            httpOp(camera, "/api/v1/lut/fav?name=${enc(name)}")?.let { return it }
        }
        return runLutCmd(ip, "sh $LUT_SCRIPT fav '$name' 2>&1", sshPort)
    }

    suspend fun move(
        ip: String,
        name: String,
        direction: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult {
        if (!NxLutCodec.isValidLutName(name)) return OpResult(false, "Invalid LUT name")
        require(direction in setOf("up", "down", "top")) { "Invalid move direction: $direction" }
        if (camera != null && camera.daemonCaps.lut) {
            httpOp(camera, "/api/v1/lut/move?name=${enc(name)}&dir=$direction")?.let { return it }
        }
        return runLutCmd(ip, "sh $LUT_SCRIPT move '$name' $direction 2>&1", sshPort)
    }

    suspend fun trash(
        ip: String,
        name: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult {
        if (!NxLutCodec.isValidLutName(name)) return OpResult(false, "Invalid LUT name")
        if (camera != null && camera.daemonCaps.lut) {
            httpOp(camera, "/api/v1/lut/del?name=${enc(name)}")?.let { return it }
        }
        return runLutCmd(ip, "sh $LUT_SCRIPT del '$name' 2>&1; rm -f /tmp/nxui-look.rec", sshPort)
    }

    suspend fun restoreFromTrash(
        ip: String,
        fileName: String,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult {
        if (fileName.contains('/') || fileName.contains("..") || fileName.contains('\'')) {
            return OpResult(false, "Invalid filename")
        }
        if (camera != null && camera.daemonCaps.lut) {
            httpOp(camera, "/api/v1/lut/restore?file=${enc(fileName)}")?.let { return it }
        }
        val cmd = "mv -f '$TRASH_DIR/$fileName' '$LOOKS_DIR/$fileName' && sync && " +
            "rm -f /tmp/nxui-look.rec && sh $LUT_SCRIPT index 2>&1"
        return runLutCmd(ip, cmd, sshPort)
    }

    /**
     * Uploads a 19,712-byte native `.bin` slot to the camera SD card safely (`.tmp` -> `sync` -> `mv -f`),
     * invalidates Metol's on-camera NXUI cache, and updates library order.
     */
    suspend fun uploadLutSlot(
        ip: String,
        name: String,
        slotBytes: ByteArray,
        domain: Domain = Domain.STANDARD,
        sshPort: Int = NxShell.SSH_PORT,
        camera: NxCamera? = null,
    ): OpResult = withContext(Dispatchers.IO) {
        if (!NxLutCodec.isValidImportName(name)) {
            return@withContext OpResult(false, "Name must be 1–24 chars (A-Z, 0-9, _, -)")
        }
        if (!NxLutCodec.isValidNativeSlot(slotBytes)) {
            return@withContext OpResult(false, "Invalid slot size: ${slotBytes.size}")
        }
        if (camera != null && camera.daemonCaps.lut) {
            val dom = if (domain == Domain.VLOG) "vlog" else "std"
            httpOp(camera, "/api/v1/lut/upload?name=${enc(name)}&domain=$dom", slotBytes)
                ?.let { return@withContext it }
        }
        val targetDir = if (domain == Domain.VLOG) VLOG_DIR else LOOKS_DIR
        val dst = "$targetDir/$name.bin"
        val tmp = "$targetDir/.tmp_$name.bin"
        try {
            openSsh(ip, sshPort).use { ssh ->
                val writeCmd = "mkdir -p '$targetDir' && cat > '$tmp' && sync && mv -f '$tmp' '$dst' && sync"
                ssh.execBytes(writeCmd, stdin = slotBytes, timeoutMs = 20_000)
                ssh.run("rm -f /tmp/nxui-look.rec /tmp/nxui-look-vlog.rec; sh $LUT_SCRIPT index 2>&1")
            }
            OpResult(true, "OK uploaded $name")
        } catch (e: Exception) {
            OpResult(false, e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun httpOp(
        camera: NxCamera,
        pathAndQuery: String,
        body: ByteArray = ByteArray(0),
    ): OpResult? = try {
        val r = camera.httpPost(pathAndQuery, body = body, timeoutMs = 15_000)
        if (r.code == 404) {
            null // allow SSH fallback if daemon endpoint is absent
        } else {
            val text = r.bytes.toString(Charsets.UTF_8)
            val o = runCatching { MiniJson.parseObject(text) }.getOrNull()
            if (o != null) {
                OpResult(
                    ok = MiniJson.bool(o, "ok") == true,
                    message = MiniJson.str(o, "msg") ?: if (r.code in 200..299) "OK" else "HTTP ${r.code}",
                )
            } else {
                OpResult(r.code in 200..299, text.take(120).ifBlank { "HTTP ${r.code}" })
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private suspend fun runLutCmd(ip: String, cmd: String, sshPort: Int): OpResult =
        withContext(Dispatchers.IO) {
            val res = NxShell.run(ip = ip, commands = listOf(cmd), timeoutMs = 20_000L, sshPort = sshPort)
            if (!res.ok) return@withContext OpResult(false, res.error ?: "SSH error")
            val out = res.output.trim()
            val failed = out.lines().any { it.trimStart().startsWith("ERR ") }
            OpResult(!failed, out.lines().lastOrNull { it.isNotBlank() } ?: "OK")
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
