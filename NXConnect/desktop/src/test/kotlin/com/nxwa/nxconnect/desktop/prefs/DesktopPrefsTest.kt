/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.prefs

import com.nxwa.nxconnect.net.AutoTransferMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class DesktopPrefsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTripPersistence() {
        val file = tmp.newFolder("cfg").toPath().resolve("config.properties")
        val prefs = DesktopPrefs(file)
        val initial = prefs.load()
        assertEquals("", initial.lastIp)
        assertEquals(80, initial.daemonPort)
        assertEquals(8080, initial.cgiPort)
        assertEquals(ThemeMode.SYSTEM, initial.themeMode)

        val saved = DesktopConfig(
            lastIp = "192.168.43.90",
            daemonPort = 8081,
            cgiPort = 8082,
            preferredNic = "wlan0:192.168.43.100",
            themeMode = ThemeMode.DARK,
            lang = AppLang.ZH,
            downloadDir = "D:\\Photos\\NX500",
            tetherMode = AutoTransferMode.JPG_AND_RAW,
            tetherAutoStart = true,
        )
        prefs.save(saved)
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(file.resolveSibling("config.properties.tmp")))

        val loaded = prefs.load()
        assertEquals(saved, loaded)
    }

    @Test
    fun invalidValuesFallBackSafely() {
        val file = tmp.newFile("bad.properties").toPath()
        Files.writeString(
            file,
            """
            daemon_port=not_a_number
            cgi_port=99999
            theme_mode=invalid
            lang=zh
            tether_mode=bogus
            """.trimIndent(),
        )
        val loaded = DesktopPrefs(file).load()
        assertEquals(80, loaded.daemonPort)
        assertEquals(8080, loaded.cgiPort)
        assertEquals(ThemeMode.SYSTEM, loaded.themeMode)
        assertEquals(AppLang.ZH, loaded.lang)
        assertEquals(AutoTransferMode.JPG_ONLY, loaded.tetherMode)
    }
}
