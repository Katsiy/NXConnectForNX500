/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.content.Context
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.data.CameraOverview
import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.net.CameraCapabilities
import com.nxwa.nxconnect.net.CameraMode
import com.nxwa.nxconnect.remote.KeyMap

/**
 * UI-layer localization bridge for pure-JVM protocol/data models.
 *
 * Keeping translation here lets `net/`, `data/`, and `remote/` remain pure JVM
 * (unit-testable without Robolectric/Android resources) while every user-visible
 * string in the app follows Android's locale configuration (`values/` EN default,
 * `values-zh/` Chinese).
 */
object UiLabels {

    fun keyLabel(ctx: Context, key: KeyMap.KeyDef): String = when (key.keysym) {
        KeyMap.ISO -> ctx.getString(R.string.key_iso)
        KeyMap.WB -> ctx.getString(R.string.key_wb)
        KeyMap.METER -> ctx.getString(R.string.key_metering)
        KeyMap.AF_MODE -> ctx.getString(R.string.key_af_mode)
        KeyMap.AF_ON -> ctx.getString(R.string.key_af_trigger)
        KeyMap.DEPTH -> ctx.getString(R.string.key_dof)
        KeyMap.EV_NX500, KeyMap.EV_NX1 -> ctx.getString(R.string.key_ev)
        KeyMap.AEL -> ctx.getString(R.string.key_ael)
        KeyMap.MODE_SMART -> ctx.getString(R.string.key_mode_smart)
        KeyMap.MODE_SCENE -> ctx.getString(R.string.key_mode_scene)
        KeyMap.MODE_CUSTOM1 -> ctx.getString(R.string.key_mode_c1)
        KeyMap.MODE_CUSTOM2 -> ctx.getString(R.string.key_mode_c2)
        KeyMap.DRIVE_SINGLE -> ctx.getString(R.string.key_drive_single)
        KeyMap.DRIVE_CONTI_N -> ctx.getString(R.string.key_drive_cont)
        KeyMap.DRIVE_CONTI_H -> ctx.getString(R.string.key_drive_cont_hi)
        KeyMap.DRIVE_TIMER -> ctx.getString(R.string.key_drive_timer)
        KeyMap.DRIVE_BRACKET -> ctx.getString(R.string.key_drive_bracket)
        KeyMap.PB -> ctx.getString(R.string.key_pb)
        KeyMap.DEL -> ctx.getString(R.string.key_delete)
        KeyMap.JOG_CCW -> ctx.getString(R.string.key_dial_prev)
        KeyMap.JOG_CW -> ctx.getString(R.string.key_dial_next)
        KeyMap.JOG1_CCW -> ctx.getString(R.string.key_subdial_prev)
        KeyMap.JOG1_CW -> ctx.getString(R.string.key_subdial_next)
        KeyMap.WHEEL_CCW -> ctx.getString(R.string.key_jog_left)
        KeyMap.WHEEL_CW -> ctx.getString(R.string.key_jog_right)
        KeyMap.REC -> ctx.getString(R.string.key_rec)
        "Escape" -> ctx.getString(R.string.back)
        else -> key.label
    }

    fun batteryText(ctx: Context, ov: CameraOverview): String {
        val pct = ov.batteryPercent
        val lvl = ov.batteryLevel
        return when {
            pct != null && pct >= 0 -> "$pct%"
            lvl != null -> ctx.getString(R.string.battery_bars_fmt, lvl)
            else -> ctx.getString(R.string.unknown)
        }
    }

    fun chargingText(ctx: Context, charging: Boolean?): String = when (charging) {
        true -> ctx.getString(R.string.charging_yes)
        false -> ctx.getString(R.string.charging_battery)
        null -> ""
    }

    fun timeDriftText(ctx: Context, driftSeconds: Long?): String? = driftSeconds?.let { d ->
        val abs = kotlin.math.abs(d)
        when {
            abs < 5 -> ctx.getString(R.string.drift_in_sync)
            abs < 60 -> ctx.getString(R.string.drift_diff_sec_fmt, abs)
            abs < 3600 -> ctx.getString(R.string.drift_diff_min_fmt, abs / 60)
            abs < 86400 -> ctx.getString(R.string.drift_diff_hr_fmt, abs / 3600)
            else -> ctx.getString(R.string.drift_diff_day_fmt, abs / 86400)
        }
    }

    fun modeDescription(ctx: Context, mode: CameraMode): String = when (mode) {
        CameraMode.FULL_MOD -> ctx.getString(R.string.mode_full_mod)
        CameraMode.STATIC_ONLY -> ctx.getString(R.string.mode_static_only)
        CameraMode.STOCK -> ctx.getString(R.string.mode_stock)
    }

    fun capabilitiesSummary(ctx: Context, caps: CameraCapabilities): String = buildString {
        append(modeDescription(ctx, caps.mode))
        val missing = buildList {
            if (!caps.daemonOk) add(ctx.getString(R.string.cap_missing_daemon))
            if (!caps.cgiDirlistOk) add(ctx.getString(R.string.cap_missing_dirlist))
            if (!caps.cgiThumbOk) add(ctx.getString(R.string.cap_missing_thumb))
        }
        if (missing.isNotEmpty()) {
            append(ctx.getString(R.string.cap_missing_prefix))
            append(missing.joinToString(", "))
        }
    }

    fun mediaKindLabel(ctx: Context, item: MediaEntry): String = when {
        item.isRaw -> "RAW"
        item.isVideo -> ctx.getString(R.string.media_kind_video)
        else -> item.ext.uppercase()
    }

    fun iso(ctx: Context, raw: String): String = when (raw) {
        "ISO_AUTO" -> ctx.getString(R.string.cap_auto)
        else -> raw.removePrefix("ISO_").replace('_', '.').ifBlank { raw }
    }

    fun whiteBalance(ctx: Context, raw: String): String = when (raw) {
        "WB_AUTO" -> ctx.getString(R.string.cap_auto)
        "WB_DAYLIGHT" -> ctx.getString(R.string.cap_wb_daylight)
        "WB_CLOUDY" -> ctx.getString(R.string.cap_wb_cloudy)
        "WB_FLUORESCENT" -> ctx.getString(R.string.cap_wb_fluorescent)
        "WB_TUNGSTEN" -> ctx.getString(R.string.cap_wb_tungsten)
        "WB_FLASH" -> ctx.getString(R.string.cap_wb_flash)
        "WB_CUSTOM" -> ctx.getString(R.string.cap_wb_custom)
        else -> fallback(raw, "WB_")
    }

    fun metering(ctx: Context, raw: String): String = when (raw) {
        "METERING_MULTI" -> ctx.getString(R.string.cap_meter_multi)
        "METERING_CENTERWEIGHTED" -> ctx.getString(R.string.cap_meter_center)
        "METERING_SPOT" -> ctx.getString(R.string.cap_meter_spot)
        else -> fallback(raw, "METERING_")
    }

    fun drive(ctx: Context, raw: String): String = when (raw) {
        "DRIVE_SINGLE" -> ctx.getString(R.string.cap_drive_single)
        "DRIVE_CONTI_N" -> ctx.getString(R.string.cap_drive_cont_lo)
        "DRIVE_CONTI_H" -> ctx.getString(R.string.cap_drive_cont_hi)
        "DRIVE_TIMER" -> ctx.getString(R.string.cap_drive_timer)
        "DRIVE_BRACKET" -> ctx.getString(R.string.cap_drive_bracket)
        else -> fallback(raw, "DRIVE_")
    }

    fun imageQuality(ctx: Context, raw: String): String = when (raw) {
        "IMAGEQUALITY_RAW_SUPERFINE" -> ctx.getString(R.string.cap_qual_raw_sf)
        "IMAGEQUALITY_RAW_FINE" -> ctx.getString(R.string.cap_qual_raw_f)
        "IMAGEQUALITY_RAW_NORMAL" -> ctx.getString(R.string.cap_qual_raw_n)
        "IMAGEQUALITY_RAW" -> ctx.getString(R.string.cap_qual_raw)
        "IMAGEQUALITY_SUPERFINE" -> ctx.getString(R.string.cap_qual_sf)
        "IMAGEQUALITY_FINE" -> ctx.getString(R.string.cap_qual_f)
        "IMAGEQUALITY_NORMAL" -> ctx.getString(R.string.cap_qual_n)
        else -> fallback(raw, "IMAGEQUALITY_")
    }

    fun afMode(ctx: Context, raw: String): String = when (raw) {
        "AFMODE_SINGLE" -> ctx.getString(R.string.cap_af_single)
        "AFMODE_CONTINUOUS" -> ctx.getString(R.string.cap_af_continuous)
        "AFMODE_MF" -> ctx.getString(R.string.cap_af_manual)
        else -> fallback(raw, "AFMODE_")
    }

    fun shootingMode(ctx: Context, raw: String): String = when (raw) {
        "SHOOTINGMODE_SHUTTERSPEED" -> ctx.getString(R.string.cap_exp_s)
        "SHOOTINGMODE_APERTURE" -> ctx.getString(R.string.cap_exp_a)
        "SHOOTINGMODE_MANUAL" -> ctx.getString(R.string.cap_exp_m)
        "SHOOTINGMODE_PROGRAM" -> ctx.getString(R.string.cap_exp_p)
        "SHOOTINGMODE_AUTO" -> ctx.getString(R.string.cap_auto)
        "SHOOTINGMODE_SMART" -> ctx.getString(R.string.cap_exp_smart)
        "SHOOTINGMODE_SCENE" -> ctx.getString(R.string.cap_exp_scene)
        "SHOOTINGMODE_MOVIE" -> ctx.getString(R.string.cap_exp_movie)
        else -> fallback(raw, "SHOOTINGMODE_")
    }

    private fun fallback(raw: String, prefix: String): String {
        val stripped = raw.removePrefix(prefix).replace('_', ' ').trim()
        return stripped.ifBlank { raw }
    }
}
