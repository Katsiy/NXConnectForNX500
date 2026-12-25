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

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * sRGB ↔ 线性光域查表 LUT 与 BT.709 亮度/色度分离工具。
 *
 * 在线性光域做多帧累加可避免 sRGB 伽马空间直接平均造成的暗部偏亮与发灰；
 * 同时在感知域（sRGB）估计噪点与计算帧间差异权重，可利用伽马曲线天然的方差稳定效果。
 */
object LinearColorLut {

    private const val INV_LUT_SIZE = 4096
    private const val INV_LUT_MAX = INV_LUT_SIZE - 1

    /** 0..255 sRGB → [0f, 1f] 线性光强 */
    val SRGB_TO_LINEAR: FloatArray = FloatArray(256) { i ->
        val c = i / 255.0
        val lin = if (c <= 0.04045) {
            c / 12.92
        } else {
            ((c + 0.055) / 1.055).pow(2.4)
        }
        lin.toFloat()
    }

    /** [0f, 1f] 线性光强 → 0..255 sRGB（4096 项高精度查表） */
    private val LINEAR_TO_SRGB: IntArray = IntArray(INV_LUT_SIZE) { i ->
        val l = i.toDouble() / INV_LUT_MAX
        val s = if (l <= 0.0031308) {
            l * 12.92
        } else {
            1.055 * l.pow(1.0 / 2.4) - 0.055
        }
        (s * 255.0).roundToInt().coerceIn(0, 255)
    }

    fun srgbToLinear(v: Int): Float = SRGB_TO_LINEAR[v and 0xFF]

    fun linearToSrgb(linear: Float): Int {
        if (linear <= 0f) return 0
        if (linear >= 1f) return 255
        val idx = (linear * INV_LUT_MAX + 0.5f).toInt().coerceIn(0, INV_LUT_MAX)
        return LINEAR_TO_SRGB[idx]
    }

    // BT.709 亮度系数
    const val KR = 0.2126f
    const val KG = 0.7152f
    const val KB = 0.0722f
    const val INV_KG = 1f / KG

    /** 由线性 RGB 计算线性亮度 Y */
    fun linearLuma(r: Float, g: Float, b: Float): Float = KR * r + KG * g + KB * b

    /** 由线性 (Y, Cb=B-Y, Cr=R-Y) 无损还原线性 G */
    fun linearGreenFromYCbCr(y: Float, cb: Float, cr: Float): Float {
        val r = y + cr
        val b = y + cb
        return (y - KR * r - KB * b) * INV_KG
    }
}
