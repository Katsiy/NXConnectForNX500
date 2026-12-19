/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.net

import com.nxwa.nxconnect.data.MiniJson

/**
 * Capability flags negotiated with the camera daemon via `GET /api/v1/caps`.
 *
 * Legacy v1 daemons (original `nx-remote-controller-daemon`) return 404 for `/api/v1/caps`,
 * which maps cleanly to [LEGACY_V1] so every feature falls back automatically.
 */
data class DaemonCaps(
    val version: Int = 1,
    val daemon: String = "nx-rc-v1",
    val mjpeg: Boolean = false,
    val osdZ: Boolean = false,
    val fsApi: Boolean = false,
    val fsEvents: Boolean = false,
    val rawThumb: Boolean = false,
    val lut: Boolean = false,
    val timeSync: Boolean = false,
) {
    val isV2: Boolean get() = version >= 2

    fun shortFeatureList(): List<String> = buildList {
        if (mjpeg) add("MJPEG")
        if (osdZ) add("OSD-Z")
        if (rawThumb) add("RAW")
        if (lut) add("LUT")
        if (fsEvents) add("SSE")
    }

    companion object {
        val LEGACY_V1 = DaemonCaps()

        fun parse(json: String): DaemonCaps {
            val o = MiniJson.parseObject(json)
            val version = MiniJson.intAny(o, "version") ?: 1
            return DaemonCaps(
                version = version,
                daemon = MiniJson.str(o, "daemon") ?: if (version >= 2) "nx-rc-v2" else "nx-rc-v1",
                mjpeg = MiniJson.bool(o, "mjpeg") == true,
                osdZ = MiniJson.bool(o, "osd_z") == true,
                fsApi = MiniJson.bool(o, "fs_api") == true,
                fsEvents = MiniJson.bool(o, "fs_events") == true,
                rawThumb = MiniJson.bool(o, "raw_thumb") == true,
                lut = MiniJson.bool(o, "lut") == true,
                timeSync = MiniJson.bool(o, "time_sync") == true,
            )
        }
    }
}
