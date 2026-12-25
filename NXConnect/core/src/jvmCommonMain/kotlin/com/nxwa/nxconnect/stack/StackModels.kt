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

import kotlin.math.min

/**
 * 抗鬼影与降噪强度预设。
 *
 * 数值越大表示对帧间差异越宽容（降噪更强、但运动物体更易拖影）；
 * 数值越小表示对运动差异越敏感（更严格防鬼影、适合室内人像/走动主体）。
 */
enum class GhostRejectionPreset(
    val lumaSigmaScale: Float,
    val chromaSigmaScale: Float,
) {
    /** 静态夜景 / 建筑 / 静物：激进降噪 */
    STATIC(lumaSigmaScale = 4.0f, chromaSigmaScale = 5.5f),

    /** 标准均衡（默认）：兼顾高 ISO 降噪与室内微动主体 */
    BALANCED(lumaSigmaScale = 2.8f, chromaSigmaScale = 4.2f),

    /** 人像 / 运动优先：严格抑制运动鬼影与拖影 */
    MOVING(lumaSigmaScale = 1.9f, chromaSigmaScale = 2.8f),
}

/**
 * 多帧降噪合成配置。
 */
data class StackConfig(
    val preset: GhostRejectionPreset = GhostRejectionPreset.BALANCED,
    /** 参考帧下标；-1 表示按清晰度自动选择最锐一帧 */
    val referenceIndex: Int = -1,
    /** 可选 EXIF ISO 提示（>0 时用于校准噪声下界） */
    val isoHint: Int = 0,
    /** 全局粗对齐允许的最大单向平移像素（全分辨率坐标） */
    val maxGlobalShiftPx: Int = 128,
    /** 局部对齐分块尺寸（全分辨率像素，建议 32 或 64） */
    val tileSize: Int = 64,
    /** 局部对齐相对全局平移的微调搜索半径（全分辨率像素） */
    val tileSearchRadiusPx: Int = 12,
    /** 流式融合每次处理的横向条带高度（控制 28MP 峰值内存） */
    val stripHeight: Int = 256,
    /** 是否自动剔除严重机震糊片（锐度远低于参考帧） */
    val rejectBlurryFrames: Boolean = true,
    /** 糊片剔除锐度阈值（相对参考帧锐度的比值） */
    val minSharpnessRatio: Float = 0.55f,
    /** 并行工作线程数 */
    val maxThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
)

/**
 * 单通道浮点灰度图（0..255）。
 */
class GrayImage(
    val width: Int,
    val height: Int,
    val data: FloatArray,
) {
    init {
        require(width > 0 && height > 0) { "Invalid GrayImage size: ${width}x$height" }
        require(data.size >= width * height) { "GrayImage buffer too small: ${data.size} <${width * height}" }
    }

    fun at(x: Int, y: Int): Float = data[y * width + x]
}

/**
 * 流式帧输入源。
 *
 * 在 Android 端可用 `BitmapRegionDecoder` 实现，避免将多张 28MP ARGB 全图同时载入内存；
 * 在纯 JVM 单测中可用 [InMemoryFrameSource]。
 */
interface FrameSource {
    val width: Int
    val height: Int

    /**
     * 读取 `[yStart, yStart + stripHeight)` 范围内的 ARGB_8888 像素到 `dst`（从偏移 0 开始）。
     * 调用方保证 `yStart >= 0` 且 `yStart + stripHeight <= height`。
     */
    fun readStrip(yStart: Int, stripHeight: Int, dst: IntArray)

    /**
     * 读取按 `factor`（1, 2, 4, 8）降采样后的灰度图用于快速锐度评估与对齐。
     * 子类可重写此方法以利用 `BitmapFactory.Options.inSampleSize` 加速解码。
     */
    fun readDownsampledLuma(factor: Int): GrayImage {
        require(factor >= 1) { "factor must be >= 1" }
        val outW = (width + factor - 1) / factor
        val outH = (height + factor - 1) / factor
        val out = FloatArray(outW * outH)
        val bandRows = min(height, maxOf(factor * 16, 128))
        val stripBuf = IntArray(width * bandRows)

        var y = 0
        while (y < height) {
            val h = min(bandRows, height - y)
            readStrip(y, h, stripBuf)
            var oy = y / factor
            while (oy < outH) {
                val srcY0 = oy * factor
                if (srcY0 >= y + h) break
                val srcY1 = min(srcY0 + factor, y + h)
                val rowBaseOut = oy * outW
                for (ox in 0 until outW) {
                    val srcX0 = ox * factor
                    val srcX1 = min(srcX0 + factor, width)
                    var sum = 0f
                    var cnt = 0
                    for (sy in srcY0 until srcY1) {
                        val rowBase = (sy - y) * width
                        for (sx in srcX0 until srcX1) {
                            val px = stripBuf[rowBase + sx]
                            val r = (px ushr 16) and 0xFF
                            val g = (px ushr 8) and 0xFF
                            val b = px and 0xFF
                            sum += 0.2126f * r + 0.7152f * g + 0.0722f * b
                            cnt++
                        }
                    }
                    out[rowBaseOut + ox] = if (cnt > 0) sum / cnt else 0f
                }
                oy++
            }
            y += h
        }
        return GrayImage(outW, outH, out)
    }
}

/**
 * 内存中的 ARGB_8888 帧源（供单元测试或小图直接处理）。
 */
class InMemoryFrameSource(
    override val width: Int,
    override val height: Int,
    private val pixels: IntArray,
) : FrameSource {
    init {
        require(pixels.size >= width * height) {
            "Pixel array too small: ${pixels.size} <${width * height}"
        }
    }

    override fun readStrip(yStart: Int, stripHeight: Int, dst: IntArray) {
        System.arraycopy(pixels, yStart * width, dst, 0, width * stripHeight)
    }
}

/**
 * 流式输出接收器。
 */
interface StripSink {
    fun writeStrip(yStart: Int, stripHeight: Int, argb: IntArray)
}

/**
 * 内存中的输出接收器（将全部条带收集为完整 ARGB_8888 数组）。
 */
class InMemoryStripSink(
    val width: Int,
    val height: Int,
) : StripSink {
    val pixels: IntArray = IntArray(width * height)

    override fun writeStrip(yStart: Int, stripHeight: Int, argb: IntArray) {
        System.arraycopy(argb, 0, pixels, yStart * width, width * stripHeight)
    }
}

/**
 * 合成进度回调模型。
 */
data class StackProgress(
    val stage: Stage,
    val currentStep: Int,
    val totalSteps: Int,
    val fraction: Float,
) {
    enum class Stage {
        ANALYZING,
        ALIGNING,
        MERGING,
        DONE,
    }
}

/**
 * 合成结果统计信息（用于 UI 展示与测试断言）。
 */
data class StackStats(
    val width: Int,
    val height: Int,
    val totalFrames: Int,
    val referenceIndex: Int,
    val usedFrames: Int,
    val rejectedFrames: List<Int>,
    val estimatedNoiseSigma: Float,
    /** 每帧相对参考帧的全局平移 `(dx, dy)`（参考帧为 `(0f, 0f)`） */
    val globalShifts: List<Pair<Float, Float>>,
)
