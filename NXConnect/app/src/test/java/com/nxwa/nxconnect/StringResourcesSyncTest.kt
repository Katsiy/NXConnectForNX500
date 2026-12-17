/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Ensures the default English string table (`values/strings.xml`) and Chinese
 * string table (`values-zh/strings.xml`) stay in strict 1-to-1 key parity,
 * and that no Chinese text leaks into the default English resource file.
 */
class StringResourcesSyncTest {

    private fun parseStrings(file: File): Map<String, String> {
        assertTrue("Missing resource file: ${file.absolutePath}", file.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val out = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            out[el.getAttribute("name")] = el.textContent
        }
        return out
    }

    private fun resDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.first { it.isDirectory }
    }

    @Test
    fun englishAndChineseKeysMatchExactly() {
        val res = resDir()
        val en = parseStrings(File(res, "values/strings.xml"))
        val zh = parseStrings(File(res, "values-zh/strings.xml"))

        val missingInZh = en.keys - zh.keys
        val extraInZh = zh.keys - en.keys
        assertEquals("Keys missing in values-zh/strings.xml", emptySet<String>(), missingInZh)
        assertEquals("Extra keys in values-zh/strings.xml", emptySet<String>(), extraInZh)
        assertTrue("Expected at least 100 localized strings", en.size >= 100)
    }

    @Test
    fun defaultEnglishStringsContainNoCjkCharacters() {
        val en = parseStrings(File(resDir(), "values/strings.xml"))
        val cjk = Regex("[\\u4E00-\\u9FFF]")
        val offenders = en.filterValues { cjk.containsMatchIn(it) }.keys
        assertEquals("Default values/strings.xml must be English-only", emptySet<String>(), offenders)
    }
}
