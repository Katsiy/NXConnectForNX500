/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.prefs

import com.nxwa.nxconnect.net.AutoTransferMode
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.Properties

enum class ThemeMode(val prefValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromPref(raw: String?): ThemeMode =
            entries.firstOrNull { it.prefValue.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}

enum class AppLang(val prefValue: String) {
    EN("en"),
    ZH("zh");

    companion object {
        fun fromPref(raw: String?): AppLang = when {
            raw.equals("zh", ignoreCase = true) -> ZH
            raw.equals("en", ignoreCase = true) -> EN
            java.util.Locale.getDefault().language.startsWith("zh", ignoreCase = true) -> ZH
            else -> EN
        }
    }
}

data class DesktopConfig(
    val lastIp: String = "",
    val daemonPort: Int = 80,
    val cgiPort: Int = 8080,
    val preferredNic: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val lang: AppLang = AppLang.fromPref(null),
    val downloadDir: String = DesktopPrefs.defaultDownloadDir().toString(),
    val tetherMode: AutoTransferMode = AutoTransferMode.JPG_ONLY,
    val tetherAutoStart: Boolean = false,
)

/**
 * Atomic `%APPDATA%\NXConnect\config.properties` persistence store.
 * Falls back to `~/.nxconnect/config.properties` when `APPDATA` is unset.
 */
class DesktopPrefs(
    private val configFile: Path = defaultConfigFile(),
) {
    @Synchronized
    fun load(): DesktopConfig {
        if (!Files.exists(configFile)) return DesktopConfig()
        val p = Properties()
        runCatching {
            Files.newBufferedReader(configFile, Charsets.UTF_8).use { p.load(it) }
        }
        val dPort = p.getProperty(KEY_DAEMON_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 80
        val cPort = p.getProperty(KEY_CGI_PORT)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
        val dir = p.getProperty(KEY_DOWNLOAD_DIR)?.takeIf { it.isNotBlank() }
            ?: defaultDownloadDir().toString()
        return DesktopConfig(
            lastIp = p.getProperty(KEY_LAST_IP)?.trim().orEmpty(),
            daemonPort = dPort,
            cgiPort = cPort,
            preferredNic = p.getProperty(KEY_PREFERRED_NIC)?.trim().orEmpty(),
            themeMode = ThemeMode.fromPref(p.getProperty(KEY_THEME_MODE)),
            lang = AppLang.fromPref(p.getProperty(KEY_LANG)),
            downloadDir = dir,
            tetherMode = AutoTransferMode.fromPref(p.getProperty(KEY_TETHER_MODE)),
            tetherAutoStart = p.getProperty(KEY_TETHER_AUTO_START).equals("true", ignoreCase = true),
        )
    }

    @Synchronized
    fun save(config: DesktopConfig) {
        val parent = configFile.parent
        if (parent != null) Files.createDirectories(parent)
        val p = Properties().apply {
            setProperty(KEY_LAST_IP, config.lastIp.trim())
            setProperty(KEY_DAEMON_PORT, config.daemonPort.toString())
            setProperty(KEY_CGI_PORT, config.cgiPort.toString())
            setProperty(KEY_PREFERRED_NIC, config.preferredNic.trim())
            setProperty(KEY_THEME_MODE, config.themeMode.prefValue)
            setProperty(KEY_LANG, config.lang.prefValue)
            setProperty(KEY_DOWNLOAD_DIR, config.downloadDir.trim())
            setProperty(KEY_TETHER_MODE, config.tetherMode.prefValue)
            setProperty(KEY_TETHER_AUTO_START, config.tetherAutoStart.toString())
        }
        val tmp = configFile.resolveSibling("${configFile.fileName}.tmp")
        Files.newBufferedWriter(tmp, Charsets.UTF_8).use {
            p.store(it, "NXConnect Desktop configuration")
        }
        try {
            Files.move(tmp, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val KEY_LAST_IP = "last_ip"
        const val KEY_DAEMON_PORT = "daemon_port"
        const val KEY_CGI_PORT = "cgi_port"
        const val KEY_PREFERRED_NIC = "preferred_nic"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_LANG = "lang"
        const val KEY_DOWNLOAD_DIR = "download_dir"
        const val KEY_TETHER_MODE = "tether_mode"
        const val KEY_TETHER_AUTO_START = "tether_auto_start"

        fun defaultConfigDir(): Path {
            val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
            return if (appData != null) {
                Paths.get(appData, "NXConnect")
            } else {
                Paths.get(System.getProperty("user.home", "."), ".nxconnect")
            }
        }

        fun defaultConfigFile(): Path = defaultConfigDir().resolve("config.properties")

        fun defaultDownloadDir(): Path =
            Paths.get(System.getProperty("user.home", "."), "Pictures", "NXConnect")
    }
}
