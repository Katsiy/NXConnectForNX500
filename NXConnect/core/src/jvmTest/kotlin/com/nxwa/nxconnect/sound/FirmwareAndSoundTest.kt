/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.sound

import com.nxwa.nxconnect.net.DaemonCaps
import com.nxwa.nxconnect.net.FirmwareProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareAndSoundTest {

    @Test
    fun daemonCapsParsesFourStateFirmwareProfiles() {
        val companion = DaemonCaps.parse(
            """{"version":2,"daemon":"nx-rc-v2","mjpeg":true,"env":"reframe_companion","reframe":true,"metol":false,"companion":true,"shutter_sound":true,"hist":true}""",
        )
        assertEquals(FirmwareProfile.REFRAME_COMPANION, companion.firmwareProfile)
        assertTrue(companion.shutterSound)
        assertTrue(companion.hist)
        assertTrue(companion.shortFeatureList().contains("Sound"))

        val pureMetol = DaemonCaps.parse(
            """{"version":2,"env":"pure_metol","reframe":false,"metol":true,"companion":false,"lut":true}""",
        )
        assertEquals(FirmwareProfile.PURE_METOL, pureMetol.firmwareProfile)

        val metolAlias = DaemonCaps.parse(
            """{"version":2,"env":"metol","reframe":false,"metol":false,"companion":false,"lut":true}""",
        )
        assertEquals(FirmwareProfile.PURE_METOL, metolAlias.firmwareProfile)

        val standalone = DaemonCaps.parse(
            """{"version":2,"env":"standalone","reframe":false,"metol":false,"companion":false}""",
        )
        assertEquals(FirmwareProfile.UNKNOWN, standalone.firmwareProfile)

        val both = DaemonCaps.parse(
            """{"version":2,"env":"reframe_metol","reframe":true,"metol":true,"companion":false,"lut":true}""",
        )
        assertEquals(FirmwareProfile.REFRAME_METOL, both.firmwareProfile)
        assertTrue(both.firmwareProfile.hasLutConflictWarning)
    }

    @Test
    fun builtInPresetsProduceValidSmallWavHeaders() {
        val ids = listOf("slr_classic", "rangefinder", "mirrorless_crisp", "street_soft", "film_retro")
        for (id in ids) {
            val wav = ShutterSoundPresets.wavBytes(id)
            assertTrue("Preset $id should be non-empty", wav.size > 1000)
            assertTrue("Preset $id must be <= 512 KB", wav.size <= NxSoundRepo.MAX_SOUND_BYTES)
            assertEquals(NxSoundRepo.SoundFormat.WAV, NxSoundRepo.detectFormat(wav))
        }
    }

    @Test
    fun detectFormatValidatesMagicBytes() {
        val ogg = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 0, 2)
        assertEquals(NxSoundRepo.SoundFormat.OGG, NxSoundRepo.detectFormat(ogg))
        assertNull(NxSoundRepo.detectFormat("ID3fakeMp3".toByteArray()))
        assertNull(NxSoundRepo.detectFormat(ByteArray(3)))
    }

    @Test
    fun parseSoundStateJsonReadsAllFields() {
        val st = NxSoundRepo.parseStateJson(
            """{"supported":true,"binary_installed":true,"running":true,"eshutter_enabled":true,"custom":"wav","custom_bytes":18432,"max_bytes":524288,"paplay":true}""",
        )
        assertTrue(st.supported)
        assertTrue(st.binaryInstalled)
        assertTrue(st.running)
        assertEquals(NxSoundRepo.SoundFormat.WAV, st.customFormat)
        assertEquals(18432L, st.customBytes)
        assertTrue(st.paplayAvailable)
        assertNotNull(st.customFormat)
    }
}
