/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.net

import com.nxwa.nxconnect.data.CameraInfo
import com.nxwa.nxconnect.data.MiniJson
import com.nxwa.nxconnect.data.NxNetworkFacts
import com.nxwa.nxconnect.net.DaemonCaps
import com.nxwa.nxconnect.net.FirmwareProfile
import com.nxwa.nxconnect.net.HttpBinder
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Pure-JVM camera discovery for Windows desktop (supports dual-NIC UDP 5681,
 * port-80 daemon v1/v2, and pure Reframe 8181 gallery while rejecting `service:"rvf"`).
 */
object DesktopCameraDiscovery {

    const val REFRAME_PORT = 8181

    sealed class Result {
        data class Found(
            val ip: String,
            val port: Int,
            val cgiPort: Int,
            val info: CameraInfo,
            val caps: DaemonCaps,
            val isReframeOnly: Boolean,
        ) : Result() {
            val firmwareProfile: FirmwareProfile
                get() = if (isReframeOnly) FirmwareProfile.PURE_REFRAME else caps.firmwareProfile
        }

        data class NotFound(val tried: Int, val reason: String) : Result()
    }

    /** Computes prioritized IPv4 probe targets from active NICs and historical NX500 addresses. */
    fun candidateIps(nics: List<NicInfo>, lastIp: String? = null): List<String> {
        val out = LinkedHashSet<String>()
        lastIp?.trim()?.takeIf { it.isNotEmpty() }?.let { out += it }
        for (nic in nics) {
            val prefix = nic.subnetPrefix
            (NxNetworkFacts.AP_HOSTS + listOf(2, 20, 30, 39, 50, 100, 103, 104, 105))
                .forEach { out += "$prefix$it" }
        }
        NxNetworkFacts.KNOWN_IPS.forEach { out += it }
        return out.filter { it.count { c -> c == '.' } == 3 }
    }

    private fun isTcpOpen(ip: String, port: Int, timeoutMs: Int = 300): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Probes a single camera IP (checks daemon port first, then Reframe 8181 unless custom port given).
     * Uses a fast TCP connect pre-check so dead LAN addresses fail in <= 300 ms instead of hanging
     * on blocking HttpURLConnection timeouts.
     */
    suspend fun probe(
        ip: String,
        daemonPort: Int = NxCamera.PORT,
        cgiPort: Int = NxCamera.CGI_PORT,
        reframePort: Int = REFRAME_PORT,
        binder: HttpBinder = HttpBinder.None,
        tcpTimeoutMs: Int = 350,
    ): Result.Found? = withContext(Dispatchers.IO) {
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) return@withContext null

        // 1) Daemon API (port 80 or user-specified port)
        if (isTcpOpen(cleanIp, daemonPort, tcpTimeoutMs)) {
            val daemonBase = if (daemonPort == 80) "http://$cleanIp" else "http://$cleanIp:$daemonPort"
            val infoResp = runCatching {
                withTimeoutOrNull(2_000) { NxHttp.getBytes("$daemonBase/api/v1/camera/info", 1_500, binder) }
            }.getOrNull()
            if (infoResp != null && infoResp.code == 200 && infoResp.bytes.isNotEmpty()) {
                val text = infoResp.bytes.toString(Charsets.UTF_8)
                if (text.trimStart().startsWith("{")) {
                    val cam = NxCamera(cleanIp, daemonPort, cgiPort, binder, isReframeOnly = false)
                    val info = cam.parseInfo(text)
                    val caps = cam.probeDaemonCaps(force = true)
                    return@withContext Result.Found(
                        ip = cleanIp,
                        port = daemonPort,
                        cgiPort = cgiPort,
                        info = info,
                        caps = caps,
                        isReframeOnly = false,
                    )
                }
            }
        }

        // 2) Reframe wireless gallery (port 8181)
        if ((daemonPort == NxCamera.PORT || daemonPort == reframePort) && isTcpOpen(cleanIp, reframePort, tcpTimeoutMs)) {
            probeReframe(cleanIp, reframePort, binder)?.let { return@withContext it }
        }
        null
    }

    internal suspend fun probeReframe(
        ip: String,
        reframePort: Int = REFRAME_PORT,
        binder: HttpBinder = HttpBinder.None,
    ): Result.Found? {
        val base = "http://$ip:$reframePort"
        val helloResp = runCatching {
            withTimeoutOrNull(1_600) { NxHttp.getBytes("$base/api/v1/camera/hello", 1_400, binder) }
        }.getOrNull() ?: return null
        if (helloResp.code != 200 || helloResp.bytes.isEmpty()) return null
        val helloText = helloResp.bytes.toString(Charsets.UTF_8)
        if (!helloText.trimStart().startsWith("{")) return null
        val obj = runCatching { MiniJson.parseObject(helloText) }.getOrNull() ?: return null
        val model = MiniJson.strAny(obj, "model") ?: return null
        // Reject RVF-only mode (gallery/thumb/file return 404 RVF_ONLY)
        val service = MiniJson.strAny(obj, "service")
        if (service != null && service.equals("rvf", ignoreCase = true)) return null
        // Prefer fw_ver over version (matches Android CameraDiscovery)
        val fw = MiniJson.strAny(obj, "fw_ver", "version")

        val infoResp = runCatching {
            withTimeoutOrNull(1_400) { NxHttp.getBytes("$base/api/v1/camera/info", 1_200, binder) }
        }.getOrNull()
        val info = if (infoResp != null && infoResp.code == 200 && infoResp.bytes.isNotEmpty()) {
            val infoText = infoResp.bytes.toString(Charsets.UTF_8)
            if (infoText.trimStart().startsWith("{")) {
                NxCamera(ip, reframePort, reframePort, binder, isReframeOnly = true).parseInfo(infoText)
            } else {
                CameraInfo(model = model, firmware = fw, raw = helloText)
            }
        } else {
            CameraInfo(model = model, firmware = fw, raw = helloText)
        }
        return Result.Found(
            ip = ip,
            port = reframePort,
            cgiPort = reframePort,
            info = info,
            caps = DaemonCaps.LEGACY_V1,
            isReframeOnly = true,
        )
    }

    /**
     * Full desktop discovery: UDP 5681 directed broadcast -> prioritized subnet candidates -> bounded /24 sweep.
     */
    suspend fun discover(
        nics: List<NicInfo>,
        lastIp: String? = null,
        daemonPort: Int = NxCamera.PORT,
        cgiPort: Int = NxCamera.CGI_PORT,
        onProgress: (String) -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        val seen = LinkedHashSet<String>()
        var tried = 0

        // 1) UDP 5681 directed broadcast
        if (nics.isNotEmpty()) {
            onProgress("Listening UDP 5681 on ${nics.size} adapter(s)…")
            val beacons = DesktopUdpDiscovery.discover(nics, waitMs = 1_600L)
            for (b in beacons) {
                if (!seen.add(b.ip)) continue
                tried++
                onProgress("Verifying broadcast ${b.ip}…")
                probe(b.ip, daemonPort, cgiPort)?.let { found ->
                    return@withContext if (found.info.model == null && b.model != null) {
                        found.copy(info = b.toCameraInfo())
                    } else found
                }
            }
        }

        // 2) Prioritized host candidates + last IP
        val cands = candidateIps(nics, lastIp).filter { seen.add(it) }
        if (cands.isNotEmpty()) {
            onProgress("Probing ${cands.size} candidate address(es)…")
            tried += cands.size
            probeBatch(cands, daemonPort, cgiPort)?.let { return@withContext it }
        }

        // 3) Bounded /24 sweep — cap to top 2 unique subnets so VPN/VM adapters never freeze UI
        val sweepPrefixes = nics.map { it.subnetPrefix }.distinct().take(2)
        val sweep = sweepPrefixes.flatMap { prefix -> (1..254).map { "$prefix$it" } }
            .distinct()
            .filter { seen.add(it) }
        if (sweep.isNotEmpty()) {
            val total = sweep.size
            var done = 0
            for (chunk in sweep.chunked(64)) {
                coroutineContext.ensureActive()
                done += chunk.size
                onProgress("Scanning $done / $total subnet address(es)…")
                tried += chunk.size
                probeBatch(chunk, daemonPort, cgiPort, tcpTimeoutMs = 280)?.let { return@withContext it }
            }
        }

        Result.NotFound(tried, "No NX500 daemon or Reframe 8181 gallery responded ($tried tried).")
    }

    private suspend fun probeBatch(
        ips: List<String>,
        daemonPort: Int,
        cgiPort: Int,
        tcpTimeoutMs: Int = 350,
    ): Result.Found? = coroutineScope {
        val jobs = ips.map { ip -> async { probe(ip, daemonPort, cgiPort, tcpTimeoutMs = tcpTimeoutMs) } }
        val results = jobs.awaitAll()
        results.firstOrNull { it != null }
    }
}
