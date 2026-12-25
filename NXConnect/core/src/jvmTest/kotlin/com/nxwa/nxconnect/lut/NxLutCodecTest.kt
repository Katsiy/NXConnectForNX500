/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.lut

import com.nxwa.nxconnect.media.Nv12Decoder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NxLutCodecTest {

    private fun buildCube(size: Int, transform: (Double, Double, Double) -> Triple<Double, Double, Double>): String {
        val sb = StringBuilder()
        sb.append("TITLE \"Test\"\n")
        sb.append("LUT_3D_SIZE ").append(size).append('\n')
        val denom = (size - 1).toDouble()
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val (ro, go, bo) = transform(r / denom, g / denom, b / denom)
                    sb.append("%.6f %.6f %.6f\n".format(java.util.Locale.US, ro, go, bo))
                }
            }
        }
        return sb.toString()
    }

    @Test
    fun identitySlotPreservesRgbWithinRoundingTolerance() {
        val id = NxLutCodec.createIdentitySlot()
        assertEquals(NxLutCodec.SLOT_BYTES, id.size)
        assertTrue(NxLutCodec.isValidNativeSlot(id))

        val src = intArrayOf(
            0xFF000000.toInt(),
            0xFFFFFFFF.toInt(),
            0xFF808080.toInt(),
            0xFFDC6432.toInt(),
            0xFF28A0F0.toInt(),
            0xFF40C050.toInt(),
        )
        val dst = IntArray(src.size)
        NxLutCodec.applySlotToArgb(src, dst, id, strengthPercent = 100)

        for (i in src.indices) {
            val sr = (src[i] ushr 16) and 0xFF
            val sg = (src[i] ushr 8) and 0xFF
            val sb = src[i] and 0xFF
            val dr = (dst[i] ushr 16) and 0xFF
            val dg = (dst[i] ushr 8) and 0xFF
            val db = dst[i] and 0xFF
            assertTrue("R mismatch at $i: $sr vs $dr", abs(sr - dr) <= 2)
            assertTrue("G mismatch at $i: $sg vs $dg", abs(sg - dg) <= 2)
            assertTrue("B mismatch at $i: $sb vs $db", abs(sb - db) <= 2)
        }
    }

    @Test
    fun compileIdentityCube33MatchesIdentitySlotClosely() {
        val cubeText = buildCube(33) { r, g, b -> Triple(r, g, b) }
        val cube = NxLutCodec.parseCube(cubeText)
        assertEquals("Test", cube.title)
        assertEquals(33, cube.size)

        val compiled = NxLutCodec.compileCubeToNativeSlot(cube)
        val id = NxLutCodec.createIdentitySlot()
        assertEquals(NxLutCodec.SLOT_BYTES, compiled.size)

        var maxByteDiff = 0
        for (i in 0 until NxLutCodec.TABLE_BYTES) {
            val d = abs((compiled[i].toInt() and 0xFF) - (id[i].toInt() and 0xFF))
            if (d > maxByteDiff) maxByteDiff = d
        }
        assertTrue("Identity cube33 max byte diff should be <= 1, got $maxByteDiff", maxByteDiff <= 1)
    }

    @Test
    fun compileMonochromeCubeProducesNeutralGrayscale() {
        val cubeText = buildCube(17) { r, g, b ->
            val luma = 0.299 * r + 0.587 * g + 0.114 * b
            Triple(luma, luma, luma)
        }
        val slot = NxLutCodec.compileCubeToNativeSlot(NxLutCodec.parseCube(cubeText))

        val src = intArrayOf(
            0xFFE03020.toInt(),
            0xFF2050E0.toInt(),
            0xFF30C040.toInt(),
        )
        val dst = IntArray(src.size)
        NxLutCodec.applySlotToArgb(src, dst, slot, strengthPercent = 100)

        for (i in src.indices) {
            val r = (dst[i] ushr 16) and 0xFF
            val g = (dst[i] ushr 8) and 0xFF
            val b = dst[i] and 0xFF
            assertTrue("Expected neutral grayscale, got ($r,$g,$b)", abs(r - g) <= 2 && abs(g - b) <= 2)
        }
    }

    @Test
    fun blendSlotsInterpolatesLinearlyAtMidpoint() {
        val a = NxLutCodec.createIdentitySlot()
        val b = ByteArray(NxLutCodec.SLOT_BYTES) { i ->
            if (i < NxLutCodec.TABLE_BYTES && i % 4 != 3) 200.toByte() else 0
        }
        val mid = NxLutCodec.blendSlots(a, b, 50)
        assertEquals(NxLutCodec.SLOT_BYTES, mid.size)
        // Entry 0 in identity is (0, 0, 0), in b is (200, 200, 200) -> midpoint = 100
        assertEquals(100, mid[0].toInt() and 0xFF)
        assertEquals(100, mid[1].toInt() and 0xFF)
        assertEquals(100, mid[2].toInt() and 0xFF)
        assertEquals(0, mid[3].toInt() and 0xFF)
    }

    @Test
    fun parseCubeRejects1DAndTruncatedFiles() {
        val err1d = runCatching { NxLutCodec.parseCube("LUT_1D_SIZE 32\n0 0 0\n") }
        assertTrue(err1d.isFailure)

        val errShort = runCatching { NxLutCodec.parseCube("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n") }
        assertTrue(errShort.isFailure)
    }

    @Test
    fun lutNameValidationAndSanitizationFollowsMetolRules() {
        // Existing camera LUTs can exceed 12 chars (e.g. kodak_portra400_new, agfa_vista200)
        assertTrue(NxLutCodec.isValidLutName("portra400"))
        assertTrue(NxLutCodec.isValidLutName("vc_bw_hicon"))
        assertTrue(NxLutCodec.isValidLutName("kodak_portra400_new"))
        assertTrue(NxLutCodec.isValidLutName("brand_golden_film"))
        assertFalse(NxLutCodec.isValidLutName(""))
        assertFalse(NxLutCodec.isValidLutName("_stock_A17"))
        assertFalse(NxLutCodec.isValidLutName("../evil"))
        assertFalse(NxLutCodec.isValidLutName("a;rm -rf /"))
        assertFalse(NxLutCodec.isValidLutName("bad'quote"))

        // Import names stay clean ASCII
        assertTrue(NxLutCodec.isValidImportName("kodak_portra"))
        assertFalse(NxLutCodec.isValidImportName("bad name"))
        assertFalse(NxLutCodec.isValidImportName("_leading"))

        assertEquals("kodak_portra", NxLutCodec.sanitizeLutName("Kodak Portra 400.cube"))
        assertEquals("custom_lut", NxLutCodec.sanitizeLutName("___中文___.cube"))
        assertTrue(NxLutCodec.isValidImportName(NxLutCodec.sanitizeLutName("My Cool Film (v2).cube")))
    }

    @Test
    fun parseMetolStateOutputExtractsActiveFavoritesVlogAndTrash() {
        val sample = """
            __STATUS__
            ACTIVE strength:portra400@60%(stock)
            BACKUP present
            STOCK  present
            LIB    3 entries, 1 fav
            __ORDER__
            *portra400
            velvia50
            _internal_skip
            agfa200
            __VLOG__
            vl_bleach
            vl_bw_hi
            __TRASH__
            old_look.bin
            readme.txt
        """.trimIndent()

        val state = NxLutRepo.parseStateOutput(sample)
        assertTrue(state.supported)
        assertEquals("strength:portra400@60%(stock)", state.activeLabel)
        assertEquals("portra400", state.activeBaseName)
        assertTrue(state.stockPresent)
        assertEquals(3, state.standard.size)
        assertTrue(state.standard[0].favorite)
        assertTrue(state.standard[0].active)
        assertEquals("portra400", state.standard[0].name)
        assertFalse(state.standard[1].favorite)
        assertEquals(2, state.vlog.size)
        assertEquals(listOf("old_look.bin"), state.trashFiles)

        val unsupported = NxLutRepo.parseStateOutput("__NO_METOL__\n")
        assertFalse(unsupported.supported)
        assertNull(unsupported.activeLabel)
    }

    @Test
    fun nv12DecodeFastProducesNativeHalfResolutionForLowQuality() {
        val data = ByteArray(259_200) { ((it * 13) % 256).toByte() }
        val fast = Nv12Decoder.decodeFast(data)
        assertNotNull(fast)
        assertEquals(720, fast!!.displayWidth)
        assertEquals(480, fast.displayHeight)
        assertEquals(360, fast.bitmapWidth)
        assertEquals(240, fast.bitmapHeight)

        val full = Nv12Decoder.decode(data)!!
        // Pixel (x, y) in native 360x240 must match pixel (2*x, 2*y) in expanded 720x480
        for (by in listOf(0, 17, 120, 239)) {
            for (bx in listOf(0, 42, 180, 359)) {
                assertEquals(
                    full.pixels[(by * 2) * 720 + (bx * 2)],
                    fast.pixels[by * 360 + bx],
                )
            }
        }
    }
}
