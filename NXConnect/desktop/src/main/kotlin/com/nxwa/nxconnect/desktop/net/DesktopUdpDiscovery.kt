/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.net

import com.nxwa.nxconnect.net.NxBeaconParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Multi-NIC desktop UDP discovery for NX500 beacons on port 5681.
 *
 * Binds explicitly to each selected NIC's local IPv4 and sends directed broadcasts to
 * `ifAddr.broadcast` (so Windows does not route `255.255.255.255` out the Ethernet adapter).
 */
object DesktopUdpDiscovery {

    suspend fun discover(
        nics: List<NicInfo>,
        waitMs: Long = 1_800L,
    ): List<NxBeaconParser.Beacon> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, NxBeaconParser.Beacon>()
        if (nics.isEmpty()) return@withContext emptyList()

        for (nic in nics) {
            val perNic = listenOnNic(nic, waitMs)
            for (b in perNic) found.putIfAbsent(b.ip, b)
            if (found.isNotEmpty()) break
        }
        found.values.toList()
    }

    private fun listenOnNic(nic: NicInfo, waitMs: Long): List<NxBeaconParser.Beacon> {
        val found = LinkedHashMap<String, NxBeaconParser.Beacon>()
        var socket: DatagramSocket? = null
        try {
            socket = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 350
                    bind(InetSocketAddress(nic.ipv4, NxBeaconParser.BROADCAST_PORT))
                }
            } catch (_: Exception) {
                // Fallback to wildcard port 5681 when Windows rejects binding specific IP for broadcast rx
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 350
                    bind(InetSocketAddress(NxBeaconParser.BROADCAST_PORT))
                }
            }

            // Send active probe packet via directed subnet broadcast first
            val payload = "${NxBeaconParser.MAGIC}|0.9|||".toByteArray(Charsets.UTF_8)
            val targets = buildList {
                nic.broadcast?.let { add(it) }
                runCatching { InetAddress.getByName("${nic.subnetPrefix}255") }.getOrNull()?.let { add(it) }
            }.distinct()
            for (target in targets) {
                runCatching {
                    socket.send(
                        DatagramPacket(payload, payload.size, target, NxBeaconParser.BROADCAST_PORT),
                    )
                }
            }

            val buf = ByteArray(NxBeaconParser.PACKET_SIZE + 64)
            val deadline = System.currentTimeMillis() + waitMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val fromIp = packet.address?.hostAddress ?: continue
                val text = NxBeaconParser.cleanPacket(packet.data, packet.offset, packet.length)
                if (!NxBeaconParser.looksLikeBeacon(text)) continue
                val beacon = NxBeaconParser.parse(fromIp, text)
                found.putIfAbsent(beacon.ip, beacon)
            }
        } catch (_: Exception) {
            // Silently fall back to HTTP probing if port 5681 is blocked by firewall or another app
        } finally {
            runCatching { socket?.close() }
        }
        return found.values.toList()
    }
}
