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

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 多帧图像锐度评估、噪点估计、金字塔全局对齐与局部 Tile 运动场估计（纯 JVM）。
 */
object PyramidAligner {

    data class GlobalAlignment(
        val dx: Float,
        val dy: Float,
        val meanSad: Float,
    )

    /**
     * 局部 Tile 运动场（以全分辨率像素为单位），支持双线性插值消除块边界接缝。
     */
    class TileMotionField(
        val cols: Int,
        val rows: Int,
        val tileSize: Int,
        val globalDx: Float,
        val globalDy: Float,
        val dx: FloatArray,
        val dy: FloatArray,
    ) {
        /** 在全分辨率坐标 `(x, y)` 处双线性插值采样 `(dx, dy)`，写入 `out[0], out[1]` */
        fun sample(x: Int, y: Int, out: FloatArray) {
            val half = tileSize * 0.5f
            val gx = (x - half) / tileSize
            val gy = (y - half) / tileSize

            val x0 = floor(gx).toInt().coerceIn(0, cols - 1)
            val y0 = floor(gy).toInt().coerceIn(0, rows - 1)
            val x1 = (x0 + 1).coerceAtMost(cols - 1)
            val y1 = (y0 + 1).coerceAtMost(rows - 1)

            val fx = (gx - x0).coerceIn(0f, 1f)
            val fy = (gy - y0).coerceIn(0f, 1f)

            val i00 = y0 * cols + x0
            val i10 = y0 * cols + x1
            val i01 = y1 * cols + x0
            val i11 = y1 * cols + x1

            val w00 = (1f - fx) * (1f - fy)
            val w10 = fx * (1f - fy)
            val w01 = (1f - fx) * fy
            val w11 = fx * fy

            out[0] = dx[i00] * w00 + dx[i10] * w10 + dx[i01] * w01 + dx[i11] * w11
            out[1] = dy[i00] * w00 + dy[i10] * w10 + dy[i01] * w01 + dy[i11] * w11
        }

        /** 计算 `[yStart, yEnd)` 条带内所有相关 tile 的垂直位移上下界 `[minDy, maxDy]` */
        fun verticalShiftBounds(yStart: Int, yEnd: Int): Pair<Float, Float> {
            val r0 = ((yStart / tileSize) - 1).coerceIn(0, rows - 1)
            val r1 = ((yEnd / tileSize) + 1).coerceIn(0, rows - 1)
            var minV = Float.POSITIVE_INFINITY
            var maxV = Float.NEGATIVE_INFINITY
            for (r in r0..r1) {
                val base = r * cols
                for (c in 0 until cols) {
                    val v = dy[base + c]
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                }
            }
            if (!minV.isFinite()) return 0f to 0f
            return minV to maxV
        }
    }

    /** 2× 盒式降采样 */
    fun downsample2x(src: GrayImage): GrayImage {
        val nw = max(1, src.width / 2)
        val nh = max(1, src.height / 2)
        val out = FloatArray(nw * nh)
        val sw = src.width
        val sData = src.data
        for (y in 0 until nh) {
            val sy = y * 2
            val sy1 = min(sy + 1, src.height - 1)
            val r0 = sy * sw
            val r1 = sy1 * sw
            val dstRow = y * nw
            for (x in 0 until nw) {
                val sx = x * 2
                val sx1 = min(sx + 1, sw - 1)
                out[dstRow + x] = 0.25f * (
                    sData[r0 + sx] + sData[r0 + sx1] +
                        sData[r1 + sx] + sData[r1 + sx1]
                    )
            }
        }
        return GrayImage(nw, nh, out)
    }

    /**
     * 计算中心 60% 区域的抗噪 Tenengrad（2× 降采样 + Sobel 梯度）锐度评分。
     *
     * 先做 2× 盒式降采样并用带平滑的 Sobel 核计算梯度，可避免高 ISO 单像素白噪声
     * 被原始拉普拉斯算子放大而将机震糊片误判为清晰帧。
     */
    fun estimateSharpness(gray: GrayImage): Float {
        val src = if (gray.width >= 64 && gray.height >= 64) downsample2x(gray) else gray
        val w = src.width
        val h = src.height
        if (w < 4 || h < 4) return 0f
        val x0 = max(1, (w * 0.2f).toInt())
        val x1 = min(w - 2, (w * 0.8f).toInt())
        val y0 = max(1, (h * 0.2f).toInt())
        val y1 = min(h - 2, (h * 0.8f).toInt())
        val d = src.data

        var sumSq = 0.0
        var sumMean = 0.0
        var cnt = 0L
        for (y in y0..y1) {
            val rUp = (y - 1) * w
            val rMid = y * w
            val rDn = (y + 1) * w
            for (x in x0..x1) {
                val tl = d[rUp + x - 1]
                val tc = d[rUp + x]
                val tr = d[rUp + x + 1]
                val ml = d[rMid + x - 1]
                val mc = d[rMid + x]
                val mr = d[rMid + x + 1]
                val bl = d[rDn + x - 1]
                val bc = d[rDn + x]
                val br = d[rDn + x + 1]

                val gx = (tr + 2f * mr + br) - (tl + 2f * ml + bl)
                val gy = (bl + 2f * bc + br) - (tl + 2f * tc + tr)
                sumSq += (gx * gx + gy * gy).toDouble()
                sumMean += mc.toDouble()
                cnt++
            }
        }
        if (cnt == 0L) return 0f
        val meanLuma = max(12.0, sumMean / cnt)
        // 用平均亮度轻微归一化，避免极亮过曝帧天然压倒正常曝光帧
        return (sqrt(sumSq / cnt) / sqrt(meanLuma)).toFloat()
    }

    /**
     * Immerkaer (1996) 3×3 高通核 + MAD 鲁棒噪声标准差估计（0..255 sRGB 亮度域）。
     *
     * 对纹理和边缘天然不敏感，能较准确地区分随机高 ISO 噪点与真实结构。
     */
    fun estimateNoiseSigma(gray: GrayImage, isoHint: Int = 0): Float {
        val w = gray.width
        val h = gray.height
        if (w < 6 || h < 6) return 4f
        val d = gray.data

        // 采样至多 ~16000 个点做中位数，兼顾速度与精度
        val step = max(1, sqrt(((w - 2).toDouble() * (h - 2).toDouble()) / 16000.0).toInt())
        val samples = FloatArray(((w - 2) / step + 1) * ((h - 2) / step + 1))
        var n = 0
        var y = 1
        while (y < h - 1) {
            val row = y * w
            var x = 1
            while (x < w - 1) {
                val resp =
                    d[row - w + x - 1] - 2f * d[row - w + x] + d[row - w + x + 1] -
                        2f * d[row + x - 1] + 4f * d[row + x] - 2f * d[row + x + 1] +
                        d[row + w + x - 1] - 2f * d[row + w + x] + d[row + w + x + 1]
                samples[n++] = abs(resp)
                x += step
            }
            y += step
        }
        if (n == 0) return 4f

        samples.sort(0, n)
        val median = samples[n / 2]
        // Immerkaer 核范数 sqrt(1+4+1+4+16+4+1+4+1) = 6；高斯分布 MAD/0.6745 = sigma
        val madSigma = median / (6f * 0.67448975f)

        val isoFloor = when {
            isoHint >= 6400 -> 6.0f
            isoHint >= 3200 -> 4.0f
            isoHint >= 1600 -> 2.5f
            else -> 1.5f
        }
        return max(madSigma, isoFloor).coerceAtMost(45f)
    }

    /**
     * 多尺度金字塔全局平移对齐（寻找使 `alt(x + dx, y + dy) ≈ ref(x, y)` 的 `(dx, dy)`）。
     */
    fun alignGlobal(
        ref: GrayImage,
        alt: GrayImage,
        maxShiftPx: Int,
    ): GlobalAlignment {
        require(ref.width == alt.width && ref.height == alt.height)
        val effectiveMax = min(maxShiftPx, min(ref.width, ref.height) / 4).coerceAtLeast(1)

        // 构建金字塔直到顶层搜索半径 <= 8
        val refPyr = ArrayList<GrayImage>()
        val altPyr = ArrayList<GrayImage>()
        refPyr.add(ref)
        altPyr.add(alt)
        var curMax = effectiveMax
        while (curMax > 8 && refPyr.last().width >= 48 && refPyr.last().height >= 48) {
            refPyr.add(downsample2x(refPyr.last()))
            altPyr.add(downsample2x(altPyr.last()))
            curMax = (curMax + 1) / 2
        }

        var dx = 0
        var dy = 0
        var bestSad = Float.MAX_VALUE

        for (level in refPyr.lastIndex downTo 0) {
            val rImg = refPyr[level]
            val aImg = altPyr[level]
            val radius = if (level == refPyr.lastIndex) curMax else 2
            if (level < refPyr.lastIndex) {
                dx *= 2
                dy *= 2
            }

            var bestDx = dx
            var bestDy = dy
            bestSad = Float.MAX_VALUE
            val stride = if (rImg.width > 320) 2 else 1

            for (oy in (dy - radius)..(dy + radius)) {
                for (ox in (dx - radius)..(dx + radius)) {
                    val sad = computeGlobalSad(rImg, aImg, ox, oy, stride)
                    if (sad < bestSad) {
                        bestSad = sad
                        bestDx = ox
                        bestDy = oy
                    }
                }
            }
            dx = bestDx
            dy = bestDy
        }

        // 在最底层做 1D 抛物线亚像素细化
        val sadC = computeGlobalSad(ref, alt, dx, dy, 1)
        val sadL = computeGlobalSad(ref, alt, dx - 1, dy, 1)
        val sadR = computeGlobalSad(ref, alt, dx + 1, dy, 1)
        val sadU = computeGlobalSad(ref, alt, dx, dy - 1, 1)
        val sadD = computeGlobalSad(ref, alt, dx, dy + 1, 1)

        val subDx = parabolicOffset(sadL, sadC, sadR)
        val subDy = parabolicOffset(sadU, sadC, sadD)

        return GlobalAlignment(
            dx = dx + subDx,
            dy = dy + subDy,
            meanSad = sadC,
        )
    }

    /**
     * 在全局对齐基础上计算局部 Tile 运动场（带全局正则化与 3×3 空间中值滤波）。
     *
     * @param scaleToFullRes 若传入的 `ref/alt` 是按 `factor` 降采样的图，则此处传 `factor`，
     *                       返回的 `TileMotionField` 自动换算回全分辨率坐标。
     */
    fun alignTiles(
        ref: GrayImage,
        alt: GrayImage,
        globalDx: Float,
        globalDy: Float,
        fullResWidth: Int,
        fullResHeight: Int,
        fullResTileSize: Int,
        searchRadiusScaled: Int,
        scaleToFullRes: Int,
    ): TileMotionField {
        val cols = max(1, (fullResWidth + fullResTileSize - 1) / fullResTileSize)
        val rows = max(1, (fullResHeight + fullResTileSize - 1) / fullResTileSize)
        val tileScaled = max(8, fullResTileSize / scaleToFullRes)
        val baseDx = Math.round(globalDx)
        val baseDy = Math.round(globalDy)
        val radius = searchRadiusScaled.coerceIn(0, max(2, tileScaled / 2))

        val rawDx = FloatArray(cols * rows) { globalDx * scaleToFullRes }
        val rawDy = FloatArray(cols * rows) { globalDy * scaleToFullRes }

        if (radius == 0 || ref.width < tileScaled * 2 || ref.height < tileScaled * 2) {
            return TileMotionField(
                cols = cols,
                rows = rows,
                tileSize = fullResTileSize,
                globalDx = globalDx * scaleToFullRes,
                globalDy = globalDy * scaleToFullRes,
                dx = rawDx,
                dy = rawDy,
            )
        }

        // 正则化权重：平坦低对比度区域轻微拉向全局平移，避免噪声误匹配
        val regWeight = 0.25f

        for (ty in 0 until rows) {
            val y0 = (ty * tileScaled).coerceAtMost(max(0, ref.height - tileScaled))
            val y1 = min(ref.height, y0 + tileScaled)
            for (tx in 0 until cols) {
                val x0 = (tx * tileScaled).coerceAtMost(max(0, ref.width - tileScaled))
                val x1 = min(ref.width, x0 + tileScaled)

                // 两步搜索：先步长 2 粗搜，再步长 1 精搜
                var bestX = baseDx
                var bestY = baseDy
                var bestCost = Float.MAX_VALUE

                val coarseStep = if (radius >= 4) 2 else 1
                var oy = baseDy - radius
                while (oy <= baseDy + radius) {
                    var ox = baseDx - radius
                    while (ox <= baseDx + radius) {
                        val sad = computeTileSad(ref, alt, x0, y0, x1, y1, ox, oy)
                        val reg = regWeight * (abs(ox - baseDx) + abs(oy - baseDy))
                        val cost = sad + reg
                        if (cost < bestCost) {
                            bestCost = cost
                            bestX = ox
                            bestY = oy
                        }
                        ox += coarseStep
                    }
                    oy += coarseStep
                }

                if (coarseStep > 1) {
                    val cx = bestX
                    val cy = bestY
                    for (ny in (cy - 1)..(cy + 1)) {
                        for (nx in (cx - 1)..(cx + 1)) {
                            val sad = computeTileSad(ref, alt, x0, y0, x1, y1, nx, ny)
                            val reg = regWeight * (abs(nx - baseDx) + abs(ny - baseDy))
                            val cost = sad + reg
                            if (cost < bestCost) {
                                bestCost = cost
                                bestX = nx
                                bestY = ny
                            }
                        }
                    }
                }

                // 亚像素抛物线微调
                val c0 = computeTileSad(ref, alt, x0, y0, x1, y1, bestX, bestY)
                val cL = computeTileSad(ref, alt, x0, y0, x1, y1, bestX - 1, bestY)
                val cR = computeTileSad(ref, alt, x0, y0, x1, y1, bestX + 1, bestY)
                val cU = computeTileSad(ref, alt, x0, y0, x1, y1, bestX, bestY - 1)
                val cD = computeTileSad(ref, alt, x0, y0, x1, y1, bestX, bestY + 1)

                val idx = ty * cols + tx
                rawDx[idx] = (bestX + parabolicOffset(cL, c0, cR)) * scaleToFullRes
                rawDy[idx] = (bestY + parabolicOffset(cU, c0, cD)) * scaleToFullRes
            }
        }

        // 3×3 空间中值滤波，抹平孤立的运动物体异常矢量
        val medDx = medianFilter3x3(rawDx, cols, rows)
        val medDy = medianFilter3x3(rawDy, cols, rows)

        return TileMotionField(
            cols = cols,
            rows = rows,
            tileSize = fullResTileSize,
            globalDx = globalDx * scaleToFullRes,
            globalDy = globalDy * scaleToFullRes,
            dx = medDx,
            dy = medDy,
        )
    }

    private fun computeGlobalSad(
        ref: GrayImage,
        alt: GrayImage,
        dx: Int,
        dy: Int,
        stride: Int,
    ): Float {
        val w = ref.width
        val h = ref.height
        val xStart = max(0, -dx)
        val xEnd = min(w, w - dx)
        val yStart = max(0, -dy)
        val yEnd = min(h, h - dy)
        if (xEnd - xStart < 8 || yEnd - yStart < 8) return Float.MAX_VALUE

        val rData = ref.data
        val aData = alt.data
        var sum = 0.0
        var cnt = 0L
        var y = yStart
        while (y < yEnd) {
            val rRow = y * w
            val aRow = (y + dy) * w + dx
            var x = xStart
            while (x < xEnd) {
                sum += abs(rData[rRow + x] - aData[aRow + x]).toDouble()
                cnt++
                x += stride
            }
            y += stride
        }
        return if (cnt > 0) (sum / cnt).toFloat() else Float.MAX_VALUE
    }

    private fun computeTileSad(
        ref: GrayImage,
        alt: GrayImage,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        dx: Int,
        dy: Int,
    ): Float {
        val w = ref.width
        val h = ref.height
        val xs = max(x0, -dx)
        val xe = min(x1, w - dx)
        val ys = max(y0, -dy)
        val ye = min(y1, h - dy)
        if (xe - xs < 4 || ye - ys < 4) return 255f

        val rData = ref.data
        val aData = alt.data
        var sum = 0f
        var cnt = 0
        for (y in ys until ye) {
            val rRow = y * w
            val aRow = (y + dy) * w + dx
            for (x in xs until xe) {
                sum += abs(rData[rRow + x] - aData[aRow + x])
                cnt++
            }
        }
        return if (cnt > 0) sum / cnt else 255f
    }

    private fun parabolicOffset(left: Float, center: Float, right: Float): Float {
        if (!left.isFinite() || !center.isFinite() || !right.isFinite()) return 0f
        val denom = 2f * (left - 2f * center + right)
        if (denom <= 1e-4f) return 0f
        return ((left - right) / denom).coerceIn(-0.5f, 0.5f)
    }

    private fun medianFilter3x3(src: FloatArray, cols: Int, rows: Int): FloatArray {
        if (cols < 3 || rows < 3) return src.copyOf()
        val dst = FloatArray(src.size)
        val win = FloatArray(9)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                var n = 0
                for (dr in -1..1) {
                    val rr = (r + dr).coerceIn(0, rows - 1)
                    val base = rr * cols
                    for (dc in -1..1) {
                        val cc = (c + dc).coerceIn(0, cols - 1)
                        win[n++] = src[base + cc]
                    }
                }
                win.sort(0, n)
                dst[r * cols + c] = win[n / 2]
            }
        }
        return dst
    }
}
