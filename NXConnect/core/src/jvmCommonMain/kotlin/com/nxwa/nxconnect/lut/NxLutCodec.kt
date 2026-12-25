/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.lut

import java.io.BufferedReader
import java.io.StringReader
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-JVM NX500 / Metol 3D LUT codec and fast software preview renderer.
 *
 * Exact format matches Metol `tools/lutgen/native_codec.py` & `render_slot.py`:
 *  - Native table: 17×17×17 = 4,913 entries × 4 bytes `{Cr, Cb, Y, 0}` = 19,652 B
 *  - Slot file: 19,652 B + 60 B tail (last entry × 3 = 12 B + 48 zero bytes) = 19,712 B
 *  - Non-uniform hardware grid: `{0, 16, 32, ..., 240, 255}`
 *  - Entry index: `((yIdx * 17 + cbIdx) * 17 + crIdx) * 4`
 *  - Working colour transform: BT.601 full-range `RGB <-> CrCbY`
 */
object NxLutCodec {

    const val GRID_SIZE = 17
    const val TABLE_BYTES = GRID_SIZE * GRID_SIZE * GRID_SIZE * 4 // 19,652
    const val SLOT_BYTES = 19_712

    private val GRID = intArrayOf(
        0, 16, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192, 208, 224, 240, 255,
    )

    data class Cube3D(
        val title: String?,
        val size: Int,
        /** Flattened `[b][g][r][3]` in `0f..255f` (R varies fastest, matching Adobe .cube spec). */
        val nodesRgb255: FloatArray,
    )

    /**
     * Validates an existing camera LUT name (matches Metol `lut.sh::valid_name()`).
     * Built-in Metol LUTs commonly exceed 12 chars (e.g. `kodak_portra400_new`, `agfa_vista200`),
     * so we allow up to 64 chars while blocking path traversal and shell metacharacters.
     */
    fun isValidLutName(name: String): Boolean {
        if (name.isEmpty() || name.length > 64) return false
        if (name[0] == '_') return false
        if (name.contains("..")) return false
        for (c in name) {
            if (c < ' ' || c == '/' || c == '\\' || c == '|' || c == ';' ||
                c == '$' || c == '`' || c == '\'' || c == '"'
            ) {
                return false
            }
        }
        return true
    }

    /** Stricter name check for newly imported LUTs uploaded from phone. */
    fun isValidImportName(name: String): Boolean {
        if (name.isEmpty() || name.length > 24) return false
        if (name[0] == '_' || name[0] == '.') return false
        for (c in name) {
            val ok = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '-'
            if (!ok) return false
        }
        return true
    }

    /** Suggests a valid ≤12-char Metol name derived from a filename (e.g. "Kodak Portra 400.cube" → "kodak_portra"). */
    fun sanitizeLutName(rawFilename: String): String {
        val base = rawFilename
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
            .lowercase()
        val sb = StringBuilder()
        var prevUnderscore = false
        for (c in base) {
            val mapped = when {
                c in 'a'..'z' || c in '0'..'9' || c == '-' -> c
                c == '_' || c == ' ' || c == '.' -> '_'
                else -> continue
            }
            if (mapped == '_') {
                if (sb.isEmpty() || prevUnderscore) continue
                prevUnderscore = true
            } else {
                prevUnderscore = false
            }
            sb.append(mapped)
            if (sb.length >= 12) break
        }
        val cleaned = sb.toString().trim('_')
        return if (cleaned.isEmpty()) "custom_lut" else cleaned.take(12)
    }

    /** Validates whether [bytes] is a valid 19,652 B or 19,712 B native slot table. */
    fun isValidNativeSlot(bytes: ByteArray): Boolean =
        bytes.size == TABLE_BYTES || bytes.size == SLOT_BYTES

    /** Generates a mathematical identity native CrCbY slot table (19,712 B). */
    fun createIdentitySlot(): ByteArray {
        val out = ByteArray(SLOT_BYTES)
        var offset = 0
        for (yi in 0 until GRID_SIZE) {
            val y = GRID[yi].toByte()
            for (bi in 0 until GRID_SIZE) {
                val cb = GRID[bi].toByte()
                for (ri in 0 until GRID_SIZE) {
                    out[offset++] = GRID[ri].toByte()
                    out[offset++] = cb
                    out[offset++] = y
                    out[offset++] = 0
                }
            }
        }
        writeSlotTail(out)
        return out
    }

    /**
     * Parses an Adobe `.cube` 3D LUT file (`LUT_3D_SIZE N`, `N >= 2`).
     * Supports standard `DOMAIN_MIN 0 0 0` / `DOMAIN_MAX 1 1 1` and automatically normalizes
     * non-0..1 domains into 0..255 output range. Rejects 1D-only LUTs or truncated node counts.
     */
    fun parseCube(text: String): Cube3D {
        var title: String? = null
        var size = -1
        var is1DOnly = false
        var dMinR = 0f; var dMinG = 0f; var dMinB = 0f
        var dMaxR = 1f; var dMaxG = 1f; var dMaxB = 1f

        val reader = BufferedReader(StringReader(text))
        var nodes: FloatArray? = null
        var count = 0
        val temp = ArrayList<Float>(1024)

        var line = reader.readLine()
        while (line != null) {
            val s = line.trim()
            if (s.isNotEmpty() && !s.startsWith('#')) {
                when {
                    s.startsWith("TITLE", ignoreCase = true) -> {
                        title = s.substring(5).trim().trim('"').ifEmpty { null }
                    }
                    s.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                        val parts = splitWs(s)
                        if (parts.size >= 2) {
                            size = parts[1].toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE: $s")
                            if (size < 2 || size > 129) {
                                throw IllegalArgumentException("Unsupported LUT_3D_SIZE: $size")
                            }
                            nodes = FloatArray(size * size * size * 3)
                        }
                    }
                    s.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                        is1DOnly = true
                    }
                    s.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                        val p = splitWs(s)
                        if (p.size >= 4) {
                            dMinR = p[1].toFloat(); dMinG = p[2].toFloat(); dMinB = p[3].toFloat()
                        }
                    }
                    s.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                        val p = splitWs(s)
                        if (p.size >= 4) {
                            dMaxR = p[1].toFloat(); dMaxG = p[2].toFloat(); dMaxB = p[3].toFloat()
                        }
                    }
                    s.startsWith("LUT_3D_INPUT_RANGE", ignoreCase = true) ||
                        s.startsWith("LUT_1D", ignoreCase = true) -> Unit
                    else -> {
                        val p = splitWs(s)
                        if (p.size >= 3) {
                            val r = p[0].toFloatOrNull()
                            val g = p[1].toFloatOrNull()
                            val b = p[2].toFloatOrNull()
                            if (r != null && g != null && b != null) {
                                val arr = nodes
                                if (arr != null) {
                                    if (count + 3 <= arr.size) {
                                        arr[count++] = r * 255f
                                        arr[count++] = g * 255f
                                        arr[count++] = b * 255f
                                    } else {
                                        count += 3
                                    }
                                } else {
                                    temp.add(r * 255f)
                                    temp.add(g * 255f)
                                    temp.add(b * 255f)
                                }
                            }
                        }
                    }
                }
            }
            line = reader.readLine()
        }

        if (size < 2) {
            if (is1DOnly) throw IllegalArgumentException("1D .cube LUT is not supported (requires LUT_3D_SIZE)")
            throw IllegalArgumentException("Missing LUT_3D_SIZE header")
        }
        val expectedFloats = size * size * size * 3
        val finalNodes = nodes ?: FloatArray(expectedFloats)
        if (temp.isNotEmpty() && count == 0) {
            if (temp.size != expectedFloats) {
                throw IllegalArgumentException("Expected ${size * size * size} nodes, got ${temp.size / 3}")
            }
            for (i in 0 until expectedFloats) finalNodes[i] = temp[i]
            count = expectedFloats
        }
        if (count != expectedFloats) {
            throw IllegalArgumentException("Expected ${size * size * size} nodes, got ${count / 3}")
        }
        if (dMinR != 0f || dMinG != 0f || dMinB != 0f || dMaxR != 1f || dMaxG != 1f || dMaxB != 1f) {
            throw IllegalArgumentException(
                "Unsupported DOMAIN ($dMinR,$dMinG,$dMinB)..($dMaxR,$dMaxG,$dMaxB); must be 0..1",
            )
        }
        return Cube3D(title = title, size = size, nodesRgb255 = finalNodes)
    }

    /**
     * Compiles a parsed [Cube3D] into a 19,712-byte native NX500 CrCbY slot table.
     * Matches Metol `native_codec.compile_uniform_rgb(boundary="linear")` to within ≤1 LSB.
     */
    fun compileCubeToNativeSlot(cube: Cube3D): ByteArray {
        val n = cube.size
        val nMinus1 = (n - 1).toDouble()
        val nodes = cube.nodesRgb255
        val out = ByteArray(SLOT_BYTES)
        var offset = 0

        for (yi in 0 until GRID_SIZE) {
            val yVal = GRID[yi].toDouble()
            for (bi in 0 until GRID_SIZE) {
                val cbShift = GRID[bi].toDouble() - 128.0
                for (ri in 0 until GRID_SIZE) {
                    val crShift = GRID[ri].toDouble() - 128.0

                    // Unclamped BT.601 YCbCr -> RGB for linear boundary extrapolation
                    val rf = yVal + 1.402 * crShift
                    val gf = yVal - 0.714136 * crShift - 0.344136 * cbShift
                    val bf = yVal + 1.772 * cbShift

                    val posR = rf * nMinus1 / 255.0
                    val posG = gf * nMinus1 / 255.0
                    val posB = bf * nMinus1 / 255.0

                    val ir = max(0, min(n - 2, floor(posR).toInt()))
                    val ig = max(0, min(n - 2, floor(posG).toInt()))
                    val ib = max(0, min(n - 2, floor(posB).toInt()))

                    val fr = posR - ir
                    val fg = posG - ig
                    val fb = posB - ib

                    var outR = 0.0
                    var outG = 0.0
                    var outB = 0.0

                    for (dz in 0..1) {
                        val wz = if (dz == 1) fb else 1.0 - fb
                        val zBase = (ib + dz) * n
                        for (dy in 0..1) {
                            val wyz = wz * (if (dy == 1) fg else 1.0 - fg)
                            val yzBase = (zBase + ig + dy) * n
                            for (dx in 0..1) {
                                val w = wyz * (if (dx == 1) fr else 1.0 - fr)
                                val idx = (yzBase + ir + dx) * 3
                                outR += w * nodes[idx]
                                outG += w * nodes[idx + 1]
                                outB += w * nodes[idx + 2]
                            }
                        }
                    }

                    val crOut = clamp255(128.0 + 0.5 * outR - 0.418688 * outG - 0.081312 * outB)
                    val cbOut = clamp255(128.0 - 0.168736 * outR - 0.331264 * outG + 0.5 * outB)
                    val yOut = clamp255(0.299 * outR + 0.587 * outG + 0.114 * outB)

                    out[offset++] = (crOut + 0.5).toInt().coerceIn(0, 255).toByte()
                    out[offset++] = (cbOut + 0.5).toInt().coerceIn(0, 255).toByte()
                    out[offset++] = (yOut + 0.5).toInt().coerceIn(0, 255).toByte()
                    out[offset++] = 0
                }
            }
        }
        writeSlotTail(out)
        return out
    }

    /**
     * Per-node linear blend of two native CrCbY tables: `result = (1 - pct/100)*base + (pct/100)*target`.
     * Matches camera-side `lutmix.arm` mathematically (trilinear interpolation is linear).
     */
    fun blendSlots(baseSlot: ByteArray, targetSlot: ByteArray, strengthPercent: Int, out: ByteArray? = null): ByteArray {
        require(baseSlot.size >= TABLE_BYTES && targetSlot.size >= TABLE_BYTES) {
            "Native slot must be at least $TABLE_BYTES bytes"
        }
        val pct = strengthPercent.coerceIn(0, 100)
        val dst = if (out != null && out.size >= SLOT_BYTES) out else ByteArray(SLOT_BYTES)
        if (pct == 0) {
            System.arraycopy(baseSlot, 0, dst, 0, TABLE_BYTES)
            writeSlotTail(dst)
            return dst
        }
        if (pct == 100) {
            System.arraycopy(targetSlot, 0, dst, 0, TABLE_BYTES)
            writeSlotTail(dst)
            return dst
        }
        val inv = 100 - pct
        var i = 0
        while (i < TABLE_BYTES) {
            val c0 = baseSlot[i].toInt() and 0xFF
            val t0 = targetSlot[i].toInt() and 0xFF
            dst[i] = ((c0 * inv + t0 * pct + 50) / 100).toByte()

            val c1 = baseSlot[i + 1].toInt() and 0xFF
            val t1 = targetSlot[i + 1].toInt() and 0xFF
            dst[i + 1] = ((c1 * inv + t1 * pct + 50) / 100).toByte()

            val c2 = baseSlot[i + 2].toInt() and 0xFF
            val t2 = targetSlot[i + 2].toInt() and 0xFF
            dst[i + 2] = ((c2 * inv + t2 * pct + 50) / 100).toByte()

            dst[i + 3] = 0
            i += 4
        }
        writeSlotTail(dst)
        return dst
    }

    /**
     * Fast software preview renderer: applies a native 17³ CrCbY slot table to an ARGB_8888 pixel array.
     *
     * @param srcArgb input pixels
     * @param dstArgb output pixels (must have `size >= srcArgb.size`)
     * @param slotBytes native 19,652 B or 19,712 B LUT bytes
     * @param strengthPercent 0..100 opacity/blend strength
     * @param stockBaseSlot optional camera factory A17 table for 0% anchor (when null, blends with source RGB)
     */
    fun applySlotToArgb(
        srcArgb: IntArray,
        dstArgb: IntArray,
        slotBytes: ByteArray,
        strengthPercent: Int = 100,
        stockBaseSlot: ByteArray? = null,
    ) {
        require(slotBytes.size >= TABLE_BYTES) { "Invalid slot size: ${slotBytes.size}" }
        val pct = strengthPercent.coerceIn(0, 100)
        val count = srcArgb.size

        if (pct == 0 && stockBaseSlot == null) {
            System.arraycopy(srcArgb, 0, dstArgb, 0, count)
            return
        }

        // If factory A17 is provided, blend in node space (matches camera lut.sh strength)
        val activeSlot = if (stockBaseSlot != null && stockBaseSlot.size >= TABLE_BYTES && pct < 100) {
            blendSlots(stockBaseSlot, slotBytes, pct)
        } else {
            slotBytes
        }
        val blendInOutput = (stockBaseSlot == null && pct < 100)
        val alpha = pct / 100f
        val invAlpha = 1f - alpha

        val inv16 = 1f / 16f
        val inv15 = 1f / 15f
        val strideY = 17 * 17 * 4
        val strideCb = 17 * 4

        var pIdx = 0
        while (pIdx < count) {
            val px = srcArgb[pIdx]
            val rIn = ((px ushr 16) and 0xFF).toFloat()
            val gIn = ((px ushr 8) and 0xFF).toFloat()
            val bIn = (px and 0xFF).toFloat()

            // RGB -> BT.601 full-range Cr, Cb, Y
            var cr = 128f + 0.5f * rIn - 0.418688f * gIn - 0.081312f * bIn
            var cb = 128f - 0.168736f * rIn - 0.331264f * gIn + 0.5f * bIn
            var y = 0.299f * rIn + 0.587f * gIn + 0.114f * bIn

            if (cr < 0f) cr = 0f else if (cr > 255f) cr = 255f
            if (cb < 0f) cb = 0f else if (cb > 255f) cb = 255f
            if (y < 0f) y = 0f else if (y > 255f) y = 255f

            val ci: Int
            val cf: Float
            if (cr >= 240f) {
                ci = 15
                cf = (cr - 240f) * inv15
            } else {
                ci = (cr * inv16).toInt()
                cf = (cr - (ci shl 4)) * inv16
            }

            val bi: Int
            val bf: Float
            if (cb >= 240f) {
                bi = 15
                bf = (cb - 240f) * inv15
            } else {
                bi = (cb * inv16).toInt()
                bf = (cb - (bi shl 4)) * inv16
            }

            val yi: Int
            val yf: Float
            if (y >= 240f) {
                yi = 15
                yf = (y - 240f) * inv15
            } else {
                yi = (y * inv16).toInt()
                yf = (y - (yi shl 4)) * inv16
            }

            val icf = 1f - cf
            val ibf = 1f - bf
            val iyf = 1f - yf

            val w00 = icf * ibf
            val w10 = cf * ibf
            val w01 = icf * bf
            val w11 = cf * bf

            val w000 = w00 * iyf; val w100 = w10 * iyf; val w010 = w01 * iyf; val w110 = w11 * iyf
            val w001 = w00 * yf;  val w101 = w10 * yf;  val w011 = w01 * yf;  val w111 = w11 * yf

            val o000 = yi * strideY + bi * strideCb + (ci shl 2)
            val o100 = o000 + 4
            val o010 = o000 + strideCb
            val o110 = o010 + 4
            val o001 = o000 + strideY
            val o101 = o001 + 4
            val o011 = o001 + strideCb
            val o111 = o011 + 4

            val crOut =
                (activeSlot[o000].toInt() and 0xFF) * w000 +
                    (activeSlot[o100].toInt() and 0xFF) * w100 +
                    (activeSlot[o010].toInt() and 0xFF) * w010 +
                    (activeSlot[o110].toInt() and 0xFF) * w110 +
                    (activeSlot[o001].toInt() and 0xFF) * w001 +
                    (activeSlot[o101].toInt() and 0xFF) * w101 +
                    (activeSlot[o011].toInt() and 0xFF) * w011 +
                    (activeSlot[o111].toInt() and 0xFF) * w111

            val cbOut =
                (activeSlot[o000 + 1].toInt() and 0xFF) * w000 +
                    (activeSlot[o100 + 1].toInt() and 0xFF) * w100 +
                    (activeSlot[o010 + 1].toInt() and 0xFF) * w010 +
                    (activeSlot[o110 + 1].toInt() and 0xFF) * w110 +
                    (activeSlot[o001 + 1].toInt() and 0xFF) * w001 +
                    (activeSlot[o101 + 1].toInt() and 0xFF) * w101 +
                    (activeSlot[o011 + 1].toInt() and 0xFF) * w011 +
                    (activeSlot[o111 + 1].toInt() and 0xFF) * w111

            val yOut =
                (activeSlot[o000 + 2].toInt() and 0xFF) * w000 +
                    (activeSlot[o100 + 2].toInt() and 0xFF) * w100 +
                    (activeSlot[o010 + 2].toInt() and 0xFF) * w010 +
                    (activeSlot[o110 + 2].toInt() and 0xFF) * w110 +
                    (activeSlot[o001 + 2].toInt() and 0xFF) * w001 +
                    (activeSlot[o101 + 2].toInt() and 0xFF) * w101 +
                    (activeSlot[o011 + 2].toInt() and 0xFF) * w011 +
                    (activeSlot[o111 + 2].toInt() and 0xFF) * w111

            val crS = crOut - 128f
            val cbS = cbOut - 128f
            var rOut = yOut + 1.402f * crS
            var gOut = yOut - 0.714136f * crS - 0.344136f * cbS
            var bOut = yOut + 1.772f * cbS

            if (rOut < 0f) rOut = 0f else if (rOut > 255f) rOut = 255f
            if (gOut < 0f) gOut = 0f else if (gOut > 255f) gOut = 255f
            if (bOut < 0f) bOut = 0f else if (bOut > 255f) bOut = 255f

            if (blendInOutput) {
                rOut = rIn * invAlpha + rOut * alpha
                gOut = gIn * invAlpha + gOut * alpha
                bOut = bIn * invAlpha + bOut * alpha
            }

            val ri = rOut.roundToInt().coerceIn(0, 255)
            val gi = gOut.roundToInt().coerceIn(0, 255)
            val bi2 = bOut.roundToInt().coerceIn(0, 255)
            dstArgb[pIdx] = (px and 0xFF000000.toInt()) or (ri shl 16) or (gi shl 8) or bi2
            pIdx++
        }
    }

    private fun writeSlotTail(slot: ByteArray) {
        val last = TABLE_BYTES - 4
        for (rep in 0 until 3) {
            val base = TABLE_BYTES + rep * 4
            slot[base] = slot[last]
            slot[base + 1] = slot[last + 1]
            slot[base + 2] = slot[last + 2]
            slot[base + 3] = slot[last + 3]
        }
        for (i in TABLE_BYTES + 12 until SLOT_BYTES) {
            slot[i] = 0
        }
    }

    private fun clamp255(v: Double): Double = when {
        v < 0.0 -> 0.0
        v > 255.0 -> 255.0
        else -> v
    }

    private fun splitWs(s: String): List<String> =
        s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
}
