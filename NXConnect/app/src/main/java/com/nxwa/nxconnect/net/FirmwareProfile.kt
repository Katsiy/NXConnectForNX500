/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.net

/**
 * 4-state camera firmware ecosystem profile automatically detected on connection.
 *
 * - [PURE_REFRAME]: Only Reframe wireless gallery (port 8181) is present; no port-80 daemon.
 *   Enables lightweight mode (gallery browse/download + offline denoise) and recommends
 *   installing the Minimal Reframe Companion Pack.
 * - [REFRAME_COMPANION]: Reframe + Minimal Companion Pack (v2 daemon + nx-hist + nx-eshutter-sound).
 *   Unlocks 20fps MJPEG live view, remote shutter, SSE auto-transfer, RAW preview, and custom
 *   shutter sound; hides Metol LUT tab.
 * - [PURE_METOL]: Metol / NX-KS environment without Reframe. Full feature set enabled.
 * - [REFRAME_METOL]: Both Reframe and Metol detected. Full feature set enabled with a LUT
 *   conflict warning so users do not stack Reframe Picture Wizard LUT and Metol LUT.
 * - [UNKNOWN]: Legacy v1 daemon or unrecognized environment; falls back to capability probing.
 */
enum class FirmwareProfile {
    PURE_REFRAME,
    REFRAME_COMPANION,
    PURE_METOL,
    REFRAME_METOL,
    UNKNOWN;

    val isReframeOnly: Boolean get() = this == PURE_REFRAME

    val supportsRemote: Boolean get() = this != PURE_REFRAME

    val supportsLut: Boolean get() = this == PURE_METOL || this == REFRAME_METOL || this == UNKNOWN

    val hasLutConflictWarning: Boolean get() = this == REFRAME_METOL
}
