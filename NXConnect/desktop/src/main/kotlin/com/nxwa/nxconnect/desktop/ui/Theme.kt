/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.nxwa.nxconnect.desktop.prefs.ThemeMode
import java.io.BufferedReader
import java.io.InputStreamReader

/** Exact warm alabaster / matte obsidian palette matching Android v1.2.0 `colors.xml`. */
object NxColors {
    val OkLight = Color(0xFF177549)
    val OkDark = Color(0xFF4CD68A)
    val WarnLight = Color(0xFF925E12)
    val WarnDark = Color(0xFFEAB95A)
    val ShutterRedLight = Color(0xFFD93838)
    val ShutterRedDark = Color(0xFFFF5252)
}

private val LightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFFB34F22),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFBE8DF),
    onPrimaryContainer = Color(0xFF5C220A),
    secondary = Color(0xFF2B6E6B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCEFED),
    onSecondaryContainer = Color(0xFF0E3B39),
    tertiary = Color(0xFF9E6B15),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF7EBD3),
    onTertiaryContainer = Color(0xFF4A3004),
    error = Color(0xFFC93636),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDE4E4),
    onErrorContainer = Color(0xFF5C1010),
    background = Color(0xFFF6F6F4),
    onBackground = Color(0xFF18181A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF18181A),
    surfaceVariant = Color(0xFFEAEAE5),
    onSurfaceVariant = Color(0xFF5A5A60),
    surfaceContainerLow = Color(0xFFF2F2EF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEFEFEC),
    surfaceContainerHighest = Color(0xFFE5E5E0),
    outline = Color(0xFFC8C8C3),
    outlineVariant = Color(0xFFE3E3DE),
)

private val DarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFFE88D5A),
    onPrimary = Color(0xFF2B1205),
    primaryContainer = Color(0xFF472414),
    onPrimaryContainer = Color(0xFFFFDCC8),
    secondary = Color(0xFF6EC4BF),
    onSecondary = Color(0xFF082624),
    secondaryContainer = Color(0xFF183836),
    onSecondaryContainer = Color(0xFFC7F2EE),
    tertiary = Color(0xFFEAB95A),
    onTertiary = Color(0xFF2B1C00),
    tertiaryContainer = Color(0xFF42300E),
    onTertiaryContainer = Color(0xFFFFE6B5),
    error = Color(0xFFF27474),
    onError = Color(0xFF380A0A),
    errorContainer = Color(0xFF4F1C1C),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E0E10),
    onBackground = Color(0xFFF2F2F4),
    surface = Color(0xFF141416),
    onSurface = Color(0xFFF2F2F4),
    surfaceVariant = Color(0xFF27272B),
    onSurfaceVariant = Color(0xFFA1A1AA),
    surfaceContainerLow = Color(0xFF161618),
    surfaceContainer = Color(0xFF1A1A1D),
    surfaceContainerHigh = Color(0xFF232327),
    surfaceContainerHighest = Color(0xFF2D2D32),
    outline = Color(0xFF4A4A52),
    outlineVariant = Color(0xFF2C2C31),
)

fun isWindowsDarkMode(): Boolean = isSystemDarkMode()

fun isSystemDarkMode(): Boolean {
    val os = System.getProperty("os.name", "").lowercase()
    return runCatching {
        when {
            os.contains("win") -> {
                val proc = ProcessBuilder(
                    "reg", "query",
                    "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                    "/v", "AppsUseLightTheme",
                ).redirectErrorStream(true).start()
                val text = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
                proc.waitFor()
                // 0x0 = Dark mode, 0x1 = Light mode
                text.contains("0x0")
            }
            os.contains("mac") -> {
                val proc = ProcessBuilder("defaults", "read", "-g", "AppleInterfaceStyle")
                    .redirectErrorStream(true).start()
                val text = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
                proc.waitFor()
                text.contains("Dark", ignoreCase = true)
            }
            else -> {
                // Linux GNOME / Freedesktop portal fallback
                val proc = ProcessBuilder(
                    "gsettings", "get", "org.gnome.desktop.interface", "color-scheme",
                ).redirectErrorStream(true).start()
                val text = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
                proc.waitFor()
                text.contains("prefer-dark", ignoreCase = true)
            }
        }
    }.getOrDefault(false)
}

@Composable
fun NxConnectTheme(
    mode: ThemeMode,
    systemDark: Boolean,
    content: @Composable () -> Unit,
) {
    val useDark = when (mode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    MaterialTheme(
        colorScheme = if (useDark) DarkColors else LightColors,
        content = content,
    )
}
