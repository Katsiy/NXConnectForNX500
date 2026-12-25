/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.sound

import com.nxwa.nxconnect.data.MiniJson
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxShell
import com.nxwa.nxconnect.net.NxSsh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Pure-JVM repository for managing camera custom shutter sounds and audible electronic shutter
 * (`nx-eshutter-sound`) across both Metol and Reframe Companion Pack.
 *
 * Transport priority:
 *  1. v2 daemon HTTP endpoints (`/api/v1/sound/<op>`) when `daemonCaps.shutterSound` is true.
 *  2. SSH fallback (`NxShell` / `NxSsh`) targeting `/mnt/mmc/nx-ks/shutter.{ogg,wav}` and
 *     `/opt/usr/nx-ks/nx-eshutter-sound`.
 */
object NxSoundRepo {

    const val MAX_SOUND_BYTES = 512 * 1024
    const val SOUND_DIR = "/mnt/mmc/nx-ks"
    const val CUSTOM_OGG = "/mnt/mmc/nx-ks/shutter.ogg"
    const val CUSTOM_WAV = "/mnt/mmc/nx-ks/shutter.wav"
    const val ESHUTTER_BIN = "/opt/usr/nx-ks/nx-eshutter-sound"
    const val ESHUTTER_ON_SCRIPT = "/opt/usr/nx-ks/eshutter_sound.sh"
    const val ESHUTTER_OFF_SCRIPT = "/opt/usr/nx-ks/off_eshutter_sound.sh"
    const val ESHUTTER_PERSIST = "/mnt/mmc/nx-ks/eshutter_sound.on"
    const val DEFAULT_OGG = "/usr/share/feedback/sound/operation/shutter.ogg"

    enum class SoundFormat(val ext: String, val mime: String) {
        OGG("ogg", "audio/ogg"),
        WAV("wav", "audio/wav");

        companion object {
            fun fromString(s: String?): SoundFormat? = when (s?.lowercase()) {
                "ogg" -> OGG
                "wav" -> WAV
                else -> null
            }
        }
    }

    data class CameraSoundState(
        val supported: Boolean,
        val binaryInstalled: Boolean,
        val running: Boolean,
        val customFormat: SoundFormat?,
        val customBytes: Long,
        val maxBytes: Int = MAX_SOUND_BYTES,
        val paplayAvailable: Boolean = false,
        val error: String? = null,
    )

    data class OpResult(
        val ok: Boolean,
        val message: String,
    )

    /** Detects OGG (`OggS`) or WAV (`RIFF....WAVE`) purely by file magic bytes. */
    fun detectFormat(bytes: ByteArray): SoundFormat? {
        if (bytes.size >= 4 &&
            bytes[0] == 'O'.code.toByte() &&
            bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() &&
            bytes[3] == 'S'.code.toByte()
        ) {
            return SoundFormat.OGG
        }
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
        ) {
            return SoundFormat.WAV
        }
        return null
    }

    suspend fun loadState(
        ip: String,
        camera: NxCamera? = null,
        sshPort: Int = NxShell.SSH_PORT,
    ): CameraSoundState = withContext(Dispatchers.IO) {
        if (camera != null && camera.daemonCaps.shutterSound) {
            val httpState = runCatching {
                val r = camera.httpGet("/api/v1/sound/state", 6_000)
                if (r.code == 200 && r.bytes.isNotEmpty()) {
                    parseStateJson(r.bytes.toString(Charsets.UTF_8))
                } else null
            }.getOrNull()
            if (httpState != null) return@withContext httpState
        }

        // SSH fallback for v1 daemon or older v2 builds
        val script = buildString {
            append("[ -x $ESHUTTER_BIN ] && echo BIN=1 || echo BIN=0; ")
            append("(which paplay >/dev/null 2>&1 || [ -x /usr/bin/paplay ]) && echo PA=1 || echo PA=0; ")
            append("(pidof nx-eshutter-sound >/dev/null 2>&1 || ps | grep -v grep | grep -q nx-eshutter-sound) && echo RUN=1 || echo RUN=0; ")
            append("if [ -s $CUSTOM_OGG ]; then echo FMT=ogg; wc -c < $CUSTOM_OGG | sed 's/^/BYTES=/'; ")
            append("elif [ -s $CUSTOM_WAV ]; then echo FMT=wav; wc -c < $CUSTOM_WAV | sed 's/^/BYTES=/'; ")
            append("else echo FMT=none; echo BYTES=0; fi")
        }
        val res = NxShell.run(ip, listOf(script), timeoutMs = 8_000L, sshPort = sshPort)
        if (!res.ok) {
            return@withContext CameraSoundState(
                supported = false,
                binaryInstalled = false,
                running = false,
                customFormat = null,
                customBytes = 0L,
                error = res.error ?: "SSH unavailable",
            )
        }
        val map = HashMap<String, String>()
        for (line in res.output.lines()) {
            val idx = line.indexOf('=')
            if (idx > 0) map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
        }
        val binOk = map["BIN"] == "1"
        val paOk = map["PA"] == "1"
        val running = map["RUN"] == "1"
        val fmt = SoundFormat.fromString(map["FMT"])
        val bytes = map["BYTES"]?.toLongOrNull() ?: 0L
        CameraSoundState(
            supported = binOk || paOk,
            binaryInstalled = binOk,
            running = running,
            customFormat = fmt,
            customBytes = bytes,
            paplayAvailable = paOk,
        )
    }

    suspend fun upload(
        ip: String,
        bytes: ByteArray,
        camera: NxCamera? = null,
        sshPort: Int = NxShell.SSH_PORT,
    ): OpResult = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) return@withContext OpResult(false, "Empty audio file")
        if (bytes.size > MAX_SOUND_BYTES) {
            return@withContext OpResult(false, "Audio exceeds 512 KB limit (${bytes.size / 1024} KB)")
        }
        val fmt = detectFormat(bytes)
            ?: return@withContext OpResult(false, "Unsupported format: must be valid .ogg or .wav")

        if (camera != null && camera.daemonCaps.shutterSound) {
            val httpRes = runCatching {
                val r = camera.httpPost(
                    "/api/v1/sound/upload?fmt=${fmt.ext}",
                    body = bytes,
                    contentType = fmt.mime,
                    timeoutMs = 15_000,
                )
                parseOpJson(r.bytes.toString(Charsets.UTF_8), r.code in 200..299)
            }.getOrNull()
            if (httpRes != null) return@withContext httpRes
        }

        // SSH fallback: atomic write + opposite format removal via single execBytes stdin stream
        val dst = if (fmt == SoundFormat.OGG) CUSTOM_OGG else CUSTOM_WAV
        val other = if (fmt == SoundFormat.OGG) CUSTOM_WAV else CUSTOM_OGG
        val tmp = "$SOUND_DIR/.tmp_shutter.${fmt.ext}"
        val cmd = "mkdir -p $SOUND_DIR && cat > $tmp && sync && mv -f $tmp $dst && rm -f $other && echo OK"
        val res = runCatching {
            NxSsh(
                ip = ip,
                port = sshPort,
                socketFactory = NxShell.socketFactoryProvider(),
            ).use { ssh ->
                ssh.connect()
                ssh.execBytes(cmd, stdin = bytes, timeoutMs = 15_000).toString(Charsets.UTF_8)
            }
        }
        val out = res.getOrElse { e ->
            return@withContext OpResult(false, e.message ?: "SSH upload failed")
        }
        if (out.contains("OK")) OpResult(true, "uploaded") else OpResult(false, out.take(120).ifBlank { "Upload failed" })
    }

    suspend fun resetToStock(
        ip: String,
        camera: NxCamera? = null,
        sshPort: Int = NxShell.SSH_PORT,
    ): OpResult = withContext(Dispatchers.IO) {
        if (camera != null && camera.daemonCaps.shutterSound) {
            val httpRes = runCatching {
                val r = camera.httpPost("/api/v1/sound/reset", timeoutMs = 6_000)
                parseOpJson(r.bytes.toString(Charsets.UTF_8), r.code in 200..299)
            }.getOrNull()
            if (httpRes != null) return@withContext httpRes
        }
        val res = NxShell.run(ip, listOf("rm -f $CUSTOM_OGG $CUSTOM_WAV"), timeoutMs = 6_000L, sshPort = sshPort)
        if (res.ok) OpResult(true, "reset") else OpResult(false, res.error ?: "Reset failed")
    }

    suspend fun testOnCamera(
        ip: String,
        camera: NxCamera? = null,
        sshPort: Int = NxShell.SSH_PORT,
    ): OpResult = withContext(Dispatchers.IO) {
        if (camera != null && camera.daemonCaps.shutterSound) {
            val httpRes = runCatching {
                val r = camera.httpPost("/api/v1/sound/test", timeoutMs = 6_000)
                parseOpJson(r.bytes.toString(Charsets.UTF_8), r.code in 200..299)
            }.getOrNull()
            if (httpRes != null) return@withContext httpRes
        }
        val cmd = "S=$DEFAULT_OGG; [ -s $CUSTOM_WAV ] && S=$CUSTOM_WAV; [ -s $CUSTOM_OGG ] && S=$CUSTOM_OGG; " +
            "PA=$(command -v paplay 2>/dev/null || ([ -x /usr/bin/paplay ] && echo /usr/bin/paplay)); " +
            "[ -n \"\$PA\" ] || { echo ERR_NO_PAPLAY; exit 1; }; " +
            "[ -r \"\$S\" ] || { echo ERR_NO_SOUND; exit 1; }; " +
            "\"\$PA\" \"\$S\" >/dev/null 2>&1 & echo OK"
        val res = NxShell.run(ip, listOf(cmd), timeoutMs = 6_000L, sshPort = sshPort)
        if (!res.ok) return@withContext OpResult(false, res.error ?: "paplay failed")
        when {
            res.output.contains("ERR_NO_PAPLAY") -> OpResult(false, "paplay not found on camera")
            res.output.contains("ERR_NO_SOUND") -> OpResult(false, "sound file unreadable")
            else -> OpResult(true, "playing")
        }
    }

    suspend fun setEshutterEnabled(
        ip: String,
        enabled: Boolean,
        camera: NxCamera? = null,
        sshPort: Int = NxShell.SSH_PORT,
    ): OpResult = withContext(Dispatchers.IO) {
        if (camera != null && camera.daemonCaps.shutterSound) {
            val path = if (enabled) "/api/v1/sound/enable" else "/api/v1/sound/disable"
            val httpRes = runCatching {
                val r = camera.httpPost(path, timeoutMs = 8_000)
                parseOpJson(r.bytes.toString(Charsets.UTF_8), r.code in 200..299)
            }.getOrNull()
            if (httpRes != null) return@withContext httpRes
        }
        val cmd = if (enabled) {
            "if [ -f $ESHUTTER_ON_SCRIPT ]; then sh $ESHUTTER_ON_SCRIPT; " +
                "else /usr/bin/st cap capdtm setusr ADJUSTSHUTTERTYPE 0x750001 >/dev/null 2>&1; " +
                "killall nx-eshutter-sound >/dev/null 2>&1; $ESHUTTER_BIN >/dev/null 2>&1 & fi; " +
                "mkdir -p $SOUND_DIR && echo 1 > $ESHUTTER_PERSIST"
        } else {
            "if [ -f $ESHUTTER_OFF_SCRIPT ]; then sh $ESHUTTER_OFF_SCRIPT; " +
                "else killall nx-eshutter-sound >/dev/null 2>&1; " +
                "/usr/bin/st cap capdtm setusr ADJUSTSHUTTERTYPE 0x750000 >/dev/null 2>&1; fi; " +
                "rm -f $ESHUTTER_PERSIST"
        }
        val res = NxShell.run(ip, listOf(cmd), timeoutMs = 8_000L, sshPort = sshPort)
        if (res.ok) OpResult(true, if (enabled) "enabled" else "disabled")
        else OpResult(false, res.error ?: "Command failed")
    }

    internal fun parseStateJson(text: String): CameraSoundState {
        val o = MiniJson.parseObject(text)
        return CameraSoundState(
            supported = MiniJson.bool(o, "supported") == true,
            binaryInstalled = MiniJson.bool(o, "binary_installed") == true,
            running = MiniJson.bool(o, "running") == true,
            customFormat = SoundFormat.fromString(MiniJson.str(o, "custom")),
            customBytes = MiniJson.long(o, "custom_bytes") ?: 0L,
            maxBytes = MiniJson.intAny(o, "max_bytes") ?: MAX_SOUND_BYTES,
            paplayAvailable = MiniJson.bool(o, "paplay") == true,
        )
    }

    private fun parseOpJson(text: String, defaultOk: Boolean): OpResult = try {
        val o = MiniJson.parseObject(text)
        val ok = MiniJson.bool(o, "ok") ?: defaultOk
        val msg = MiniJson.str(o, "msg") ?: if (ok) "ok" else "failed"
        OpResult(ok, msg)
    } catch (_: Exception) {
        OpResult(defaultOk, text.take(120))
    }
}
