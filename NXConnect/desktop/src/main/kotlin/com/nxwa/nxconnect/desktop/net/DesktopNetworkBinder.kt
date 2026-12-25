/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.net

import com.nxwa.nxconnect.net.NxShell
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import javax.net.SocketFactory

data class NicInfo(
    val id: String,
    val name: String,
    val displayName: String,
    val ipv4: Inet4Address,
    val broadcast: Inet4Address?,
    val prefixLength: Int,
    val isWirelessHint: Boolean,
) {
    val subnetPrefix: String
        get() = ipv4.hostAddress.substringBeforeLast('.') + "."

    val label: String
        get() = "${displayName} (${ipv4.hostAddress}/$prefixLength)"
}

/**
 * SocketFactory that pins outbound TCP sockets (SSH / Telnet) to a specific local NIC IPv4 address.
 * Essential on dual-NIC Windows PCs (Ethernet with internet + camera Wi-Fi hotspot).
 */
class BoundSocketFactory(private val localAddress: Inet4Address) : SocketFactory() {
    override fun createSocket(): Socket = Socket().apply {
        bind(InetSocketAddress(localAddress, 0))
    }

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        Socket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        Socket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

object DesktopNetworkBinder {

    @Volatile
    var pinnedNic: NicInfo? = null
        private set

    fun enumerateIpv4Nics(): List<NicInfo> = try {
        val result = mutableListOf<NicInfo>()
        for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
            val desc = ni.displayName ?: ni.name
            val low = (ni.name + " " + desc).lowercase()
            // Actually skip common virtual/container/VPN/hypervisor adapters that bloat /24 sweeps
            val isVirtualDesc = low.contains("vmware") ||
                low.contains("virtualbox") ||
                low.contains("vbox") ||
                low.contains("hyper-v") ||
                low.contains("vethernet") ||
                low.contains("wsl") ||
                low.contains("docker") ||
                low.contains("tailscale") ||
                low.contains("wireguard") ||
                low.contains("zerotier") ||
                low.contains("tun") ||
                low.contains("tap-") ||
                low.contains("mihomo") ||
                low.contains("clash") ||
                low.contains("meta ") ||
                low.contains("wintun") ||
                low.contains("loopback") ||
                low.contains("teredo") ||
                low.contains("bluetooth") ||
                low.contains("npcap") ||
                low.contains("radmin") ||
                low.contains("vpn")
            if (isVirtualDesc) continue
            val wireless = low.contains("wi-fi") || low.contains("wifi") || low.contains("wlan") || low.contains("wireless")
            for (ia in ni.interfaceAddresses) {
                val addr = ia.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val bcast = ia.broadcast as? Inet4Address
                    result += NicInfo(
                        id = "${ni.name}:${addr.hostAddress}",
                        name = ni.name,
                        displayName = desc,
                        ipv4 = addr,
                        broadcast = bcast,
                        prefixLength = ia.networkPrefixLength.toInt().coerceIn(0, 32),
                        isWirelessHint = wireless,
                    )
                }
            }
        }
        // Prefer wireless adapters first, then site-local 192.168.43.x (NX500 AP subnet)
        result.sortedWith(
            compareByDescending<NicInfo> { it.ipv4.hostAddress.startsWith("192.168.43.") }
                .thenByDescending { it.isWirelessHint }
                .thenBy { it.displayName },
        )
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Binds [NxShell.socketFactoryProvider] to the selected NIC (or clears pinning when null).
     */
    fun bindTo(nic: NicInfo?) {
        pinnedNic = nic
        NxShell.socketFactoryProvider = if (nic != null) {
            val sf = BoundSocketFactory(nic.ipv4)
            ({ sf })
        } else {
            ({ null })
        }
    }

    fun resolveSelection(nics: List<NicInfo>, preferredNicId: String?): NicInfo? {
        if (preferredNicId.isNullOrBlank()) return null
        return nics.firstOrNull { it.id == preferredNicId || it.ipv4.hostAddress == preferredNicId }
    }
}
