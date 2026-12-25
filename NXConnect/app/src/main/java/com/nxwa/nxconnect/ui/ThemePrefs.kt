/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.ui

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/**
 * Persisted Day / Night / Follow System theme preference.
 */
object ThemePrefs {
    private const val PREFS_NAME = "nx"
    private const val KEY_MODE = "theme_mode"

    enum class Mode(val prefValue: String, val delegateMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES);

        companion object {
            fun fromPref(value: String?): Mode =
                entries.firstOrNull { it.prefValue == value } ?: SYSTEM
        }
    }

    fun get(ctx: Context): Mode {
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODE, null)
        return Mode.fromPref(raw)
    }

    fun set(ctx: Context, mode: Mode) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.prefValue)
            .apply()
        AppCompatDelegate.setDefaultNightMode(mode.delegateMode)
    }

    fun applySaved(ctx: Context) {
        AppCompatDelegate.setDefaultNightMode(get(ctx).delegateMode)
    }
}
