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
package com.nxwa.nxconnect.media

/**
 * 相机实时取景的 NV12 → ARGB 解码（纯 JVM，不依赖 Android）。
 *
 * 依据相机端 `web_root/js/liveview.js` 的原始实现：
 *  - body 是裸 NV12：前 yW*yH 字节是 Y 平面，其后交错 UV（U,V,U,V…）
 *  - 高画质：Y 为 w×h，UV 为 (w/2)×(h/2)×2，每个 2×2 像素块共用一个 (u,v)
 *  - 低画质：Y 为 (w/2)×(h/2)，UV 为 (w/2)×(h/2)×2（半分辨率，每像素对应一个 (u,v)）
 *  - 分辨率由 body 长度反推（见 [FrameSpec.detect]）
 *
 * 转换公式（BT.601 full range）：
 *   r = y + 1.402*(v-128)
 *   g = y - 0.344*(u-128) - 0.714*(v-128)
 *   b = y + 1.772*(u-128)
 */
object Nv12Decoder {

    /** 由 body 长度反推分辨率与采样模式 */
    data class FrameSpec(val width: Int, val height: Int, val low: Boolean) {
        companion object {
            private val SPECS = listOf(
                Triple(720, 480, false), // 普通 liveview
                Triple(720, 480, true),  // 普通 liveview（低画质）
                Triple(720, 404, false), // UHD/FHD/HD 录像中
                Triple(720, 404, true),
                Triple(720, 380, false), // 4K 录像中
                Triple(720, 380, true),
                Triple(640, 480, false), // VGA 录像中
                Triple(640, 480, true),
                Triple(800, 480, false), // NX300
                Triple(800, 480, true),
            )

            fun expectedSize(width: Int, height: Int, low: Boolean): Int =
                if (low) width * height / 4 * 3 else width * height * 3 / 2

            fun detect(len: Int): FrameSpec? {
                for ((w, h, _) in SPECS) {
                    if (len == expectedSize(w, h, false)) return FrameSpec(w, h, false)
                    if (len == expectedSize(w, h, true)) return FrameSpec(w, h, true)
                }
                return null
            }
        }
    }

    /**
     * 解码一帧到满尺寸 `spec.width * spec.height` ARGB 像素数组。
     *
     * 对齐完整帧长时走无分支 2×2 块快路径（每块仅查表计算一次色度偏移）；
     * 数据偏短时退回逐像素越界兜底路径，保证绝不崩溃。
     */
    fun decodeToArgb(data: ByteArray, spec: FrameSpec, out: IntArray? = null): IntArray {
        val w = spec.width
        val h = spec.height
        val size = w * h
        val pixels = if (out != null && out.size >= size) out else IntArray(size)

        val expected = FrameSpec.expectedSize(w, h, spec.low)
        if (data.size >= expected && (w and 1) == 0 && (h and 1) == 0) {
            if (spec.low) {
                decodeLowExpandedFast(data, w, h, pixels)
            } else {
                decodeHighFast(data, w, h, pixels)
            }
            return pixels
        }
        return decodeSafeFallback(data, data.size, spec, pixels)
    }

    /**
     * 极速解码（供 LiveViewView 渲染管线使用）：
     * - 高画质：2×2 块展开输出 `w × h`
     * - 低画质：直接输出原生半分辨率 `(w/2) × (h/2)`（像素量减少 75%，由 GPU 双线性平滑放大）
     */
    fun decodeFast(data: ByteArray, length: Int = data.size, out: IntArray? = null): FastDecoded? {
        val spec = FrameSpec.detect(length) ?: return null
        val w = spec.width
        val h = spec.height
        return if (spec.low) {
            val bw = w ushr 1
            val bh = h ushr 1
            val count = bw * bh
            val pixels = if (out != null && out.size >= count) out else IntArray(count)
            decodeLowNativeFast(data, bw, bh, pixels)
            FastDecoded(spec, bw, bh, pixels)
        } else {
            val count = w * h
            val pixels = if (out != null && out.size >= count) out else IntArray(count)
            decodeHighFast(data, w, h, pixels)
            FastDecoded(spec, w, h, pixels)
        }
    }

    /** 高画质 2×2 无分支快路径：每 2×2 像素共用 1 组 (u, v) 色度增量 */
    private fun decodeHighFast(data: ByteArray, w: Int, h: Int, pixels: IntArray) {
        val uvOffset = w * h
        var yRow0 = 0
        var uvRow = uvOffset
        val halfW = w ushr 1
        var y = 0
        while (y < h) {
            val yRow1 = yRow0 + w
            var uvIdx = uvRow
            var x = 0
            while (x < w) {
                val u = (data[uvIdx].toInt() and 0xFF) - 128
                val v = (data[uvIdx + 1].toInt() and 0xFF) - 128
                uvIdx += 2

                val rv = (359 * v) shr 8
                val guv = (88 * u + 183 * v) shr 8
                val bu = (454 * u) shr 8

                val i00 = yRow0 + x
                val i01 = i00 + 1
                val i10 = yRow1 + x
                val i11 = i10 + 1

                pixels[i00] = yuvToArgb(data[i00].toInt() and 0xFF, rv, guv, bu)
                pixels[i01] = yuvToArgb(data[i01].toInt() and 0xFF, rv, guv, bu)
                pixels[i10] = yuvToArgb(data[i10].toInt() and 0xFF, rv, guv, bu)
                pixels[i11] = yuvToArgb(data[i11].toInt() and 0xFF, rv, guv, bu)
                x += 2
            }
            yRow0 += w shl 1
            uvRow += halfW shl 1
            y += 2
        }
    }

    /** 低画质原生半分辨率快路径：直接输出 bw × bh（如 360×240），不做 4× 软件冗余拷贝 */
    private fun decodeLowNativeFast(data: ByteArray, bw: Int, bh: Int, pixels: IntArray) {
        val count = bw * bh
        var uvIdx = count
        var i = 0
        while (i < count) {
            val yv = data[i].toInt() and 0xFF
            val u = (data[uvIdx].toInt() and 0xFF) - 128
            val v = (data[uvIdx + 1].toInt() and 0xFF) - 128
            uvIdx += 2

            val rv = (359 * v) shr 8
            val guv = (88 * u + 183 * v) shr 8
            val bu = (454 * u) shr 8

            pixels[i] = yuvToArgb(yv, rv, guv, bu)
            i++
        }
    }

    /** 低画质展开到 w × h（保留 decodeToArgb 兼容性），每 2×2 块只算 1 次而非 4 次 */
    private fun decodeLowExpandedFast(data: ByteArray, w: Int, h: Int, pixels: IntArray) {
        val bw = w ushr 1
        val bh = h ushr 1
        val uvOffset = bw * bh
        var yIdx = 0
        var uvIdx = uvOffset
        var outRow0 = 0
        var by = 0
        while (by < bh) {
            val outRow1 = outRow0 + w
            var x = 0
            while (x < w) {
                val yv = data[yIdx++].toInt() and 0xFF
                val u = (data[uvIdx].toInt() and 0xFF) - 128
                val v = (data[uvIdx + 1].toInt() and 0xFF) - 128
                uvIdx += 2

                val c = yuvToArgb(yv, (359 * v) shr 8, (88 * u + 183 * v) shr 8, (454 * u) shr 8)
                pixels[outRow0 + x] = c
                pixels[outRow0 + x + 1] = c
                pixels[outRow1 + x] = c
                pixels[outRow1 + x + 1] = c
                x += 2
            }
            outRow0 += w shl 1
            by++
        }
    }

    private fun decodeSafeFallback(data: ByteArray, dataLen: Int, spec: FrameSpec, pixels: IntArray): IntArray {
        val w = spec.width
        val h = spec.height
        val yW = if (spec.low) w / 2 else w
        val yH = if (spec.low) h / 2 else h
        val uvW = w / 2
        val uvOffset = yW * yH
        val uvRowStride = uvW * 2

        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val yIdx = if (spec.low) (y / 2) * yW + (x / 2) else y * yW + x
                val yv = if (yIdx < dataLen) data[yIdx].toInt() and 0xFF else 0

                val uvIndex = uvOffset + (y / 2) * uvRowStride + (x / 2) * 2
                if (uvIndex + 1 >= dataLen) {
                    pixels[i++] = 0xFF000000.toInt() or (yv shl 16) or (yv shl 8) or yv
                    continue
                }
                val u = (data[uvIndex].toInt() and 0xFF) - 128
                val v = (data[uvIndex + 1].toInt() and 0xFF) - 128
                pixels[i++] = yuvToArgb(yv, (359 * v) shr 8, (88 * u + 183 * v) shr 8, (454 * u) shr 8)
            }
        }
        return pixels
    }

    private fun yuvToArgb(yv: Int, rv: Int, guv: Int, bu: Int): Int {
        var r = yv + rv
        var g = yv - guv
        var b = yv + bu
        if (r < 0) r = 0 else if (r > 255) r = 255
        if (g < 0) g = 0 else if (g > 255) g = 255
        if (b < 0) b = 0 else if (b > 255) b = 255
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    /** 便捷入口：自动识别规格后解码（满尺寸）。 */
    fun decode(data: ByteArray, out: IntArray? = null): Decoded? {
        val spec = FrameSpec.detect(data.size) ?: return null
        return Decoded(spec, decodeToArgb(data, spec, out))
    }

    class Decoded(val spec: FrameSpec, val pixels: IntArray) {
        val width: Int get() = spec.width
        val height: Int get() = spec.height
    }

    class FastDecoded(
        val spec: FrameSpec,
        val bitmapWidth: Int,
        val bitmapHeight: Int,
        val pixels: IntArray,
    ) {
        val displayWidth: Int get() = spec.width
        val displayHeight: Int get() = spec.height
    }
}
