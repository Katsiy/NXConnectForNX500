/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 <https://www.gnu.org/licenses/>。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.stack

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class BurstStackerTest {

    @Test
    fun linearColorLutRoundTripIsExact() {
        for (v in 0..255) {
            val lin = LinearColorLut.srgbToLinear(v)
            val back = LinearColorLut.linearToSrgb(lin)
            assertEquals("sRGB round-trip mismatch at $v", v, back)
        }
        val r = 0.37f
        val g = 0.61f
        val b = 0.19f
        val y = LinearColorLut.linearLuma(r, g, b)
        val gBack = LinearColorLut.linearGreenFromYCbCr(y, b - y, r - y)
        assertEquals(g, gBack, 1e-5f)
    }

    @Test
    fun immerkaerNoiseEstimatorTracksSyntheticSigma() {
        val w = 160
        val h = 120
        val clean = makeSyntheticScene(w, h)
        val lowNoise = addGaussianNoise(clean, w, h, sigma = 6f, seed = 1L)
        val highNoise = addGaussianNoise(clean, w, h, sigma = 24f, seed = 2L)

        val sLow = PyramidAligner.estimateNoiseSigma(
            InMemoryFrameSource(w, h, lowNoise).readDownsampledLuma(1),
        )
        val sHigh = PyramidAligner.estimateNoiseSigma(
            InMemoryFrameSource(w, h, highNoise).readDownsampledLuma(1),
        )
        assertTrue("Expected low sigma in [3, 12], got $sLow", sLow in 3f..12f)
        assertTrue("Expected high sigma in [16, 34], got $sHigh", sHigh in 16f..34f)
        assertTrue("High noise ($sHigh) should be much larger than low noise ($sLow)", sHigh > sLow * 2f)
    }

    @Test
    fun pyramidAlignerRecoversShiftUnderHeavyNoise() {
        val w = 192
        val h = 160
        val clean = makeSyntheticScene(w, h)
        val refPx = addGaussianNoise(clean, w, h, sigma = 22f, seed = 10L)
        // alt(x + 11, y - 7) == ref(x, y)  => 构造 alt(x, y) = clean(x - 11, y + 7)
        val shiftedClean = shiftImage(clean, w, h, dx = 11, dy = -7)
        val altPx = addGaussianNoise(shiftedClean, w, h, sigma = 22f, seed = 11L)

        val refGray = InMemoryFrameSource(w, h, refPx).readDownsampledLuma(1)
        val altGray = InMemoryFrameSource(w, h, altPx).readDownsampledLuma(1)
        val res = PyramidAligner.alignGlobal(refGray, altGray, maxShiftPx = 32)

        assertTrue("Expected dx ≈ 11, got ${res.dx}", abs(res.dx - 11f) < 0.8f)
        assertTrue("Expected dy ≈ -7, got ${res.dy}", abs(res.dy - (-7f)) < 0.8f)
    }

    @Test
    fun burstStackerImprovesPsnrAndRejectsMovingGhost() {
        val w = 192
        val h = 144
        val clean = makeSyntheticScene(w, h)

        val shifts = listOf(0 to 0, 5 to -4, -6 to 3, 4 to 5, -3 to -5, 7 to 2)
        val frames = ArrayList<FrameSource>()
        var refNoisy = IntArray(0)
        for ((idx, sh) in shifts.withIndex()) {
            val base = if (idx == 0) clean.copyOf() else shiftImage(clean, w, h, sh.first, sh.second)
            // 在第 2、4 帧的固定位置叠加一块亮色“移动行人”块，检验抗鬼影能力
            if (idx == 2 || idx == 4) {
                paintRect(base, w, h, x0 = 120 + sh.first, y0 = 80 + sh.second, rw = 24, rh = 24, argb = 0xFF_F03030.toInt())
            }
            val noisy = addGaussianNoise(base, w, h, sigma = 24f, seed = 100L + idx)
            if (idx == 0) refNoisy = noisy
            frames.add(InMemoryFrameSource(w, h, noisy))
        }

        val sink = InMemoryStripSink(w, h)
        val stats = BurstStacker.stack(
            frames = frames,
            sink = sink,
            config = StackConfig(
                preset = GhostRejectionPreset.BALANCED,
                referenceIndex = 0,
                tileSize = 32,
                stripHeight = 48,
                maxThreads = 2,
            ),
        )

        assertEquals(6, stats.usedFrames)
        // 在无边界裁切的安全内部区域评估 PSNR（避开最大 7px 平移边缘）
        val psnrSingle = computePsnr(clean, refNoisy, w, h, margin = 12)
        val psnrStacked = computePsnr(clean, sink.pixels, w, h, margin = 12)
        assertTrue(
            "Expected stacked PSNR ($psnrStacked dB) >= single ($psnrSingle dB) + 5.0 dB",
            psnrStacked >= psnrSingle + 5.0,
        )

        // 校验移动方块区域 (120..144, 80..104) 没有被红色鬼影明显污染
        var ghostErrorSum = 0.0
        var ghostCnt = 0
        for (y in 84 until 100) {
            for (x in 124 until 140) {
                val cPx = clean[y * w + x]
                val sPx = sink.pixels[y * w + x]
                val dr = abs(((sPx ushr 16) and 0xFF) - ((cPx ushr 16) and 0xFF))
                ghostErrorSum += dr
                ghostCnt++
            }
        }
        val meanRedErr = ghostErrorSum / ghostCnt
        assertTrue("Moving object left ghosting! meanRedErr=$meanRedErr", meanRedErr < 22.0)
    }

    @Test
    fun autoSelectsSharpestReferenceAndRejectsBlurryFrame() {
        val w = 128
        val h = 128
        val clean = makeSyntheticScene(w, h)
        val blurry = boxBlur(clean, w, h, radius = 4)

        val frames = listOf(
            InMemoryFrameSource(w, h, addGaussianNoise(blurry, w, h, sigma = 8f, seed = 1L)),
            InMemoryFrameSource(w, h, addGaussianNoise(clean, w, h, sigma = 8f, seed = 2L)),
            InMemoryFrameSource(w, h, addGaussianNoise(clean, w, h, sigma = 8f, seed = 3L)),
        )

        val sink = InMemoryStripSink(w, h)
        val stats = BurstStacker.stack(
            frames = frames,
            sink = sink,
            config = StackConfig(referenceIndex = -1, rejectBlurryFrames = true, tileSize = 32),
        )

        assertTrue("Blurry frame 0 must not be chosen as reference", stats.referenceIndex != 0)
        assertTrue("Blurry frame 0 should be rejected, got ${stats.rejectedFrames}", 0 in stats.rejectedFrames)
        assertEquals(2, stats.usedFrames)
    }

    @Test
    fun stripHeightDoesNotAffectOutputPixels() {
        val w = 128
        val h = 112
        val clean = makeSyntheticScene(w, h)
        val frames = listOf(
            InMemoryFrameSource(w, h, addGaussianNoise(clean, w, h, sigma = 18f, seed = 20L)),
            InMemoryFrameSource(w, h, addGaussianNoise(shiftImage(clean, w, h, 3, -2), w, h, sigma = 18f, seed = 21L)),
            InMemoryFrameSource(w, h, addGaussianNoise(shiftImage(clean, w, h, -2, 4), w, h, sigma = 18f, seed = 22L)),
        )

        val sinkSmall = InMemoryStripSink(w, h)
        val sinkLarge = InMemoryStripSink(w, h)
        BurstStacker.stack(
            frames,
            sinkSmall,
            StackConfig(referenceIndex = 0, tileSize = 32, stripHeight = 24, maxThreads = 1),
        )
        BurstStacker.stack(
            frames,
            sinkLarge,
            StackConfig(referenceIndex = 0, tileSize = 32, stripHeight = 112, maxThreads = 2),
        )

        assertArrayEquals(sinkLarge.pixels, sinkSmall.pixels)
    }

    // ---- 合成测试工具 ----

    private fun makeSyntheticScene(w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val baseR = 45 + (x * 90 / w) + (25 * sin(x * 0.14) * sin(y * 0.11)).toInt()
                val baseG = 55 + (y * 80 / h) + (20 * sin(x * 0.09 + y * 0.07)).toInt()
                val baseB = 70 + ((x + y) * 50 / (w + h))
                // 加入高对比建筑网格特征，便于对齐与锐度测量
                val grid = if (x % 24 < 3 || y % 24 < 3) 45 else 0
                val r = (baseR + grid).coerceIn(0, 255)
                val g = (baseG + grid).coerceIn(0, 255)
                val b = (baseB + grid).coerceIn(0, 255)
                out[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private fun shiftImage(src: IntArray, w: Int, h: Int, dx: Int, dy: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val sy = (y - dy).coerceIn(0, h - 1)
            for (x in 0 until w) {
                val sx = (x - dx).coerceIn(0, w - 1)
                out[y * w + x] = src[sy * w + sx]
            }
        }
        return out
    }

    private fun addGaussianNoise(src: IntArray, w: Int, h: Int, sigma: Float, seed: Long): IntArray {
        val rnd = Random(seed)
        val out = IntArray(w * h)
        for (i in src.indices) {
            val px = src[i]
            val r = (((px ushr 16) and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            val g = (((px ushr 8) and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            val b = ((px and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun paintRect(
        dst: IntArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        rw: Int,
        rh: Int,
        argb: Int,
    ) {
        for (y in y0.coerceAtLeast(0) until (y0 + rh).coerceAtMost(h)) {
            for (x in x0.coerceAtLeast(0) until (x0 + rw).coerceAtMost(w)) {
                dst[y * w + x] = argb
            }
        }
    }

    private fun boxBlur(src: IntArray, w: Int, h: Int, radius: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                var cnt = 0
                for (dy in -radius..radius) {
                    val yy = (y + dy).coerceIn(0, h - 1)
                    for (dx in -radius..radius) {
                        val xx = (x + dx).coerceIn(0, w - 1)
                        val px = src[yy * w + xx]
                        sr += (px ushr 16) and 0xFF
                        sg += (px ushr 8) and 0xFF
                        sb += px and 0xFF
                        cnt++
                    }
                }
                out[y * w + x] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
            }
        }
        return out
    }

    private fun computePsnr(ref: IntArray, test: IntArray, w: Int, h: Int, margin: Int): Double {
        var mse = 0.0
        var cnt = 0L
        for (y in margin until (h - margin)) {
            for (x in margin until (w - margin)) {
                val p1 = ref[y * w + x]
                val p2 = test[y * w + x]
                val dr = ((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF)
                val dg = ((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF)
                val db = (p1 and 0xFF) - (p2 and 0xFF)
                mse += (dr * dr + dg * dg + db * db).toDouble()
                cnt += 3
            }
        }
        mse /= cnt.toDouble()
        return if (mse <= 1e-9) 99.0 else 10.0 * log10(255.0 * 255.0 / mse)
    }
}
