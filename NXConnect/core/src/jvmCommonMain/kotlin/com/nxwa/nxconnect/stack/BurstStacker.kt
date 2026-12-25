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

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 离线多帧高 ISO 降噪合成主引擎（纯 JVM、流式分带低内存、多线程并行）。
 *
 * 工作流：
 *  1. 降采样灰度分析：自动挑选最锐参考帧，剔除严重机震糊片，用 Immerkaer MAD 估计参考帧噪点 σ；
 *  2. 金字塔全局对齐 + 局部 Tile 网格对齐（带正则化与 3×3 中值滤波）；
 *  3. 按横向条带流式读取全分辨率像素，在 **线性光域 YCbCr** 做亮度/色度分离的 4 阶 Wiener 抗鬼影累加，
 *     既充分压制高 ISO 噪点（尤其是红绿彩噪），又避免暗部发灰和运动物体拖影。
 */
object BurstStacker {

    fun stack(
        frames: List<FrameSource>,
        sink: StripSink,
        config: StackConfig = StackConfig(),
        onProgress: ((StackProgress) -> Unit)? = null,
    ): StackStats {
        require(frames.isNotEmpty()) { "At least 1 frame is required" }
        val width = frames[0].width
        val height = frames[0].height
        for (i in 1 until frames.size) {
            require(frames[i].width == width && frames[i].height == height) {
                "Frame $i dimension mismatch: ${frames[i].width}x${frames[i].height} != ${width}x$height"
            }
        }

        // 单帧直接透传
        if (frames.size == 1) {
            val bandH = min(height, config.stripHeight)
            val buf = IntArray(width * bandH)
            var y = 0
            while (y < height) {
                val h = min(bandH, height - y)
                frames[0].readStrip(y, h, buf)
                sink.writeStrip(y, h, buf)
                y += h
            }
            onProgress?.invoke(StackProgress(StackProgress.Stage.DONE, 1, 1, 1f))
            return StackStats(
                width = width,
                height = height,
                totalFrames = 1,
                referenceIndex = 0,
                usedFrames = 1,
                rejectedFrames = emptyList(),
                estimatedNoiseSigma = 0f,
                globalShifts = listOf(0f to 0f),
            )
        }

        // 1. 选择对齐用的降采样倍率（28MP 用 4× 即 1620×1080，小图用 1×）
        val alignFactor = when {
            max(width, height) >= 2400 -> 4
            max(width, height) >= 1200 -> 2
            else -> 1
        }

        val lumas = ArrayList<GrayImage>(frames.size)
        val sharpnesses = FloatArray(frames.size)
        for (i in frames.indices) {
            onProgress?.invoke(
                StackProgress(
                    stage = StackProgress.Stage.ANALYZING,
                    currentStep = i + 1,
                    totalSteps = frames.size,
                    fraction = (i + 1).toFloat() / frames.size * 0.15f,
                ),
            )
            val g = frames[i].readDownsampledLuma(alignFactor)
            lumas.add(g)
            sharpnesses[i] = PyramidAligner.estimateSharpness(g)
        }

        // 确定参考帧
        val refIndex = if (config.referenceIndex in frames.indices) {
            config.referenceIndex
        } else {
            var bestIdx = 0
            for (i in 1 until frames.size) {
                if (sharpnesses[i] > sharpnesses[bestIdx]) bestIdx = i
            }
            bestIdx
        }
        val refLuma = lumas[refIndex]
        val refSharp = sharpnesses[refIndex]
        val noiseSigma = PyramidAligner.estimateNoiseSigma(refLuma, config.isoHint)

        // 2. 对齐非参考帧 + 过滤糊片 / 对齐彻底失败帧
        val rejected = ArrayList<Int>()
        val acceptedIndices = ArrayList<Int>()
        val motionFields = HashMap<Int, PyramidAligner.TileMotionField>()
        val globalShifts = MutableList(frames.size) { 0f to 0f }

        val maxShiftScaled = max(2, config.maxGlobalShiftPx / alignFactor)
        val tileRadiusScaled = max(1, config.tileSearchRadiusPx / alignFactor)
        // 对齐残差上限：明显大于噪声水平且超过 40 灰度级则视为场景不匹配或严重拖糊
        val maxAcceptableSad = max(38f, noiseSigma * 3.5f)

        var alignDone = 0
        val alignTotal = frames.size - 1
        for (i in frames.indices) {
            if (i == refIndex) continue
            alignDone++
            onProgress?.invoke(
                StackProgress(
                    stage = StackProgress.Stage.ALIGNING,
                    currentStep = alignDone,
                    totalSteps = alignTotal,
                    fraction = 0.15f + (alignDone.toFloat() / alignTotal) * 0.25f,
                ),
            )

            // 糊片过滤（仅在总帧数 >= 3 且非最后可用帧时剔除）
            if (config.rejectBlurryFrames &&
                frames.size >= 3 &&
                refSharp > 0.05f &&
                sharpnesses[i] < refSharp * config.minSharpnessRatio
            ) {
                rejected.add(i)
                continue
            }

            val global = PyramidAligner.alignGlobal(refLuma, lumas[i], maxShiftScaled)
            globalShifts[i] = (global.dx * alignFactor) to (global.dy * alignFactor)

            if (global.meanSad > maxAcceptableSad) {
                rejected.add(i)
                continue
            }

            val field = PyramidAligner.alignTiles(
                ref = refLuma,
                alt = lumas[i],
                globalDx = global.dx,
                globalDy = global.dy,
                fullResWidth = width,
                fullResHeight = height,
                fullResTileSize = config.tileSize,
                searchRadiusScaled = tileRadiusScaled,
                scaleToFullRes = alignFactor,
            )
            motionFields[i] = field
            acceptedIndices.add(i)
        }

        // 释放降采样灰度图，降低融合阶段峰值内存
        lumas.clear()

        // 3. 流式分带线性光域融合
        val bandMaxH = config.stripHeight.coerceIn(16, height)
        val refStrip = IntArray(width * bandMaxH)
        val outStrip = IntArray(width * bandMaxH)
        val accY = FloatArray(width * bandMaxH)
        val accWY = FloatArray(width * bandMaxH)
        val accCb = FloatArray(width * bandMaxH)
        val accCr = FloatArray(width * bandMaxH)
        val accWC = FloatArray(width * bandMaxH)

        val lumaThreshold = max(2.5f, noiseSigma) * config.preset.lumaSigmaScale
        val chromaThreshold = max(2.5f, noiseSigma) * config.preset.chromaSigmaScale
        val invLumaThresh = 1f / lumaThreshold
        val invChromaThresh = 1f / chromaThreshold

        val numBands = (height + bandMaxH - 1) / bandMaxH
        val threads = min(config.maxThreads, max(1, bandMaxH / 16))
        val pool = if (threads > 1) Executors.newFixedThreadPool(threads) else null

        var altStripBuf = IntArray(0)
        try {
            var bandIdx = 0
            var y0 = 0
            while (y0 < height) {
                val h = min(bandMaxH, height - y0)
                val count = width * h

                // 读取参考帧当前条带，并初始化线性 YCbCr 累加器（权重 = 1.0）
                frames[refIndex].readStrip(y0, h, refStrip)
                for (p in 0 until count) {
                    val px = refStrip[p]
                    val lr = LinearColorLut.srgbToLinear((px ushr 16) and 0xFF)
                    val lg = LinearColorLut.srgbToLinear((px ushr 8) and 0xFF)
                    val lb = LinearColorLut.srgbToLinear(px and 0xFF)
                    val ly = LinearColorLut.linearLuma(lr, lg, lb)
                    accY[p] = ly
                    accWY[p] = 1f
                    accCb[p] = lb - ly
                    accCr[p] = lr - ly
                    accWC[p] = 1f
                }

                // 逐帧流式累加
                for (frameIdx in acceptedIndices) {
                    val field = motionFields[frameIdx] ?: continue
                    val (minDy, maxDy) = field.verticalShiftBounds(y0, y0 + h)
                    val srcY0 = floor(y0 + minDy).toInt().coerceIn(0, height - 1)
                    val srcY1 = (ceil(y0 + h - 1 + maxDy).toInt() + 2).coerceIn(srcY0 + 1, height)
                    val altH = srcY1 - srcY0
                    val needed = width * altH
                    if (altStripBuf.size < needed) {
                        altStripBuf = IntArray(needed)
                    }
                    frames[frameIdx].readStrip(srcY0, altH, altStripBuf)

                    val altPixels = altStripBuf
                    if (pool == null) {
                        mergeBandRows(
                            y0 = y0,
                            rowStart = 0,
                            rowEnd = h,
                            width = width,
                            refStrip = refStrip,
                            altStrip = altPixels,
                            altY0 = srcY0,
                            altH = altH,
                            field = field,
                            invLumaThresh = invLumaThresh,
                            invChromaThresh = invChromaThresh,
                            accY = accY,
                            accWY = accWY,
                            accCb = accCb,
                            accCr = accCr,
                            accWC = accWC,
                        )
                    } else {
                        val chunk = max(1, (h + threads - 1) / threads)
                        val tasks = ArrayList<Callable<Unit>>(threads)
                        var rStart = 0
                        while (rStart < h) {
                            val rs = rStart
                            val re = min(h, rs + chunk)
                            tasks.add(
                                Callable {
                                    mergeBandRows(
                                        y0 = y0,
                                        rowStart = rs,
                                        rowEnd = re,
                                        width = width,
                                        refStrip = refStrip,
                                        altStrip = altPixels,
                                        altY0 = srcY0,
                                        altH = altH,
                                        field = field,
                                        invLumaThresh = invLumaThresh,
                                        invChromaThresh = invChromaThresh,
                                        accY = accY,
                                        accWY = accWY,
                                        accCb = accCb,
                                        accCr = accCr,
                                        accWC = accWC,
                                    )
                                },
                            )
                            rStart = re
                        }
                        for (f in pool.invokeAll(tasks)) {
                            f.get()
                        }
                    }
                }

                // 归一化并转回 sRGB ARGB
                for (p in 0 until count) {
                    val ly = accY[p] / accWY[p]
                    val lcb = accCb[p] / accWC[p]
                    val lcr = accCr[p] / accWC[p]
                    val lr = ly + lcr
                    val lb = ly + lcb
                    val lg = LinearColorLut.linearGreenFromYCbCr(ly, lcb, lcr)
                    val r = LinearColorLut.linearToSrgb(lr)
                    val g = LinearColorLut.linearToSrgb(lg)
                    val b = LinearColorLut.linearToSrgb(lb)
                    outStrip[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }

                sink.writeStrip(y0, h, outStrip)
                bandIdx++
                onProgress?.invoke(
                    StackProgress(
                        stage = StackProgress.Stage.MERGING,
                        currentStep = bandIdx,
                        totalSteps = numBands,
                        fraction = 0.40f + (bandIdx.toFloat() / numBands) * 0.60f,
                    ),
                )
                y0 += h
            }
        } finally {
            pool?.shutdown()
        }

        onProgress?.invoke(StackProgress(StackProgress.Stage.DONE, numBands, numBands, 1f))
        return StackStats(
            width = width,
            height = height,
            totalFrames = frames.size,
            referenceIndex = refIndex,
            usedFrames = 1 + acceptedIndices.size,
            rejectedFrames = rejected.sorted(),
            estimatedNoiseSigma = noiseSigma,
            globalShifts = globalShifts,
        )
    }

    private fun mergeBandRows(
        y0: Int,
        rowStart: Int,
        rowEnd: Int,
        width: Int,
        refStrip: IntArray,
        altStrip: IntArray,
        altY0: Int,
        altH: Int,
        field: PyramidAligner.TileMotionField,
        invLumaThresh: Float,
        invChromaThresh: Float,
        accY: FloatArray,
        accWY: FloatArray,
        accCb: FloatArray,
        accCr: FloatArray,
        accWC: FloatArray,
    ) {
        val shift = FloatArray(2)
        val maxSx = (width - 1).toFloat()
        val maxSy = (altH - 1).toFloat()
        val srgbLut = LinearColorLut.SRGB_TO_LINEAR

        for (row in rowStart until rowEnd) {
            val fullY = y0 + row
            val rowOff = row * width
            for (x in 0 until width) {
                field.sample(x, fullY, shift)
                val sx = x + shift[0]
                val sy = (fullY + shift[1]) - altY0
                if (sx < 0f || sx >= maxSx || sy < 0f || sy >= maxSy) continue

                val ix = sx.toInt()
                val iy = sy.toInt()
                val fx = sx - ix
                val fy = sy - iy
                val w00 = (1f - fx) * (1f - fy)
                val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy
                val w11 = fx * fy

                val aRow0 = iy * width + ix
                val aRow1 = aRow0 + width
                val p00 = altStrip[aRow0]
                val p10 = altStrip[aRow0 + 1]
                val p01 = altStrip[aRow1]
                val p11 = altStrip[aRow1 + 1]

                // 1) sRGB 感知域双线性采样，用于抗鬼影残差判定（天然方差稳定）
                val r00 = (p00 ushr 16) and 0xFF
                val g00 = (p00 ushr 8) and 0xFF
                val b00 = p00 and 0xFF
                val r10 = (p10 ushr 16) and 0xFF
                val g10 = (p10 ushr 8) and 0xFF
                val b10 = p10 and 0xFF
                val r01 = (p01 ushr 16) and 0xFF
                val g01 = (p01 ushr 8) and 0xFF
                val b01 = p01 and 0xFF
                val r11 = (p11 ushr 16) and 0xFF
                val g11 = (p11 ushr 8) and 0xFF
                val b11 = p11 and 0xFF

                val altR = r00 * w00 + r10 * w10 + r01 * w01 + r11 * w11
                val altG = g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11
                val altB = b00 * w00 + b10 * w10 + b01 * w01 + b11 * w11

                val refPx = refStrip[rowOff + x]
                val refR = ((refPx ushr 16) and 0xFF).toFloat()
                val refG = ((refPx ushr 8) and 0xFF).toFloat()
                val refB = (refPx and 0xFF).toFloat()

                val refY = LinearColorLut.KR * refR + LinearColorLut.KG * refG + LinearColorLut.KB * refB
                val altY = LinearColorLut.KR * altR + LinearColorLut.KG * altG + LinearColorLut.KB * altB
                val dY = abs(altY - refY)

                val dCb = (altB - altY) - (refB - refY)
                val dCr = (altR - altY) - (refR - refY)
                val dC = sqrt(dCb * dCb + dCr * dCr)

                // 4 阶 Wiener / Butterworth 软拒绝权重：噪点区接近 1，运动区陡降至 0
                val tY = dY * invLumaThresh
                val tY2 = tY * tY
                val wY = 1f / (1f + tY2 * tY2)

                val tC = dC * invChromaThresh
                val tC2 = tC * tC
                val rawWC = 1f / (1f + tC2 * tC2)
                // 亮度强烈不一致（运动前景）时同步限制色度权重，防止运动边缘残留色块鬼影
                val wC = min(rawWC, min(1f, wY * 2.0f + 0.05f))

                if (wY < 0.005f && wC < 0.005f) continue

                // 2) 线性光域双线性采样并累加
                val linR = srgbLut[r00] * w00 + srgbLut[r10] * w10 + srgbLut[r01] * w01 + srgbLut[r11] * w11
                val linG = srgbLut[g00] * w00 + srgbLut[g10] * w10 + srgbLut[g01] * w01 + srgbLut[g11] * w11
                val linB = srgbLut[b00] * w00 + srgbLut[b10] * w10 + srgbLut[b01] * w01 + srgbLut[b11] * w11

                val linY = LinearColorLut.linearLuma(linR, linG, linB)
                val idx = rowOff + x
                accY[idx] += wY * linY
                accWY[idx] += wY
                accCb[idx] += wC * (linB - linY)
                accCr[idx] += wC * (linR - linY)
                accWC[idx] += wC
            }
        }
    }
}
