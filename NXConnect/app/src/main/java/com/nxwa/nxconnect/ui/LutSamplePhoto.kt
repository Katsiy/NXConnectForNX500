/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.net.Uri
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Provides preview bitmaps for the LUT studio:
 *  - A rich procedural golden-hour landscape + skin-tone + colour-swatch test chart (zero asset bloat)
 *  - Clean downscaled decoding from any user-chosen gallery photo URI (max 640px wide for ~15ms rendering)
 */
object LutSamplePhoto {

    const val MAX_PREVIEW_DIM = 640

    fun createBuiltInSample(width: Int = 600, height: Int = 375): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = width.toFloat()
        val h = height.toFloat()

        // 1) Golden-hour sky gradient (blue zenith -> warm peach horizon)
        p.shader = LinearGradient(
            0f, 0f, 0f, h * 0.62f,
            intArrayOf(
                Color.rgb(34, 78, 138),
                Color.rgb(92, 146, 198),
                Color.rgb(225, 178, 140),
                Color.rgb(246, 204, 152),
            ),
            floatArrayOf(0f, 0.42f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w, h * 0.65f, p)

        // 2) Warm sun glow (tests highlight roll-off & warm colour cast)
        p.shader = RadialGradient(
            w * 0.72f, h * 0.36f, w * 0.32f,
            intArrayOf(
                Color.argb(245, 255, 245, 214),
                Color.argb(140, 252, 195, 128),
                Color.argb(0, 240, 160, 100),
            ),
            floatArrayOf(0f, 0.35f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawCircle(w * 0.72f, h * 0.36f, w * 0.32f, p)

        // 3) Distant blue-green mountain ridge
        p.shader = LinearGradient(
            0f, h * 0.44f, 0f, h * 0.72f,
            Color.rgb(66, 94, 118), Color.rgb(42, 64, 82), Shader.TileMode.CLAMP,
        )
        val ridge1 = Path().apply {
            moveTo(0f, h * 0.58f)
            quadTo(w * 0.22f, h * 0.41f, w * 0.48f, h * 0.54f)
            quadTo(w * 0.76f, h * 0.44f, w, h * 0.56f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        c.drawPath(ridge1, p)

        // 4) Midground lush foliage hill (tests greens & shadow depth)
        p.shader = LinearGradient(
            0f, h * 0.55f, 0f, h * 0.88f,
            Color.rgb(68, 116, 72), Color.rgb(30, 56, 38), Shader.TileMode.CLAMP,
        )
        val ridge2 = Path().apply {
            moveTo(0f, h * 0.64f)
            quadTo(w * 0.30f, h * 0.56f, w * 0.58f, h * 0.67f)
            quadTo(w * 0.82f, h * 0.74f, w, h * 0.63f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        c.drawPath(ridge2, p)

        // 5) Foreground warm terracotta / skin-tone lighting sphere (tests skin tones & midtone contrast)
        p.shader = RadialGradient(
            w * 0.24f, h * 0.52f, w * 0.14f,
            intArrayOf(
                Color.rgb(245, 212, 188),
                Color.rgb(212, 160, 128),
                Color.rgb(138, 88, 66),
                Color.rgb(58, 36, 30),
            ),
            floatArrayOf(0f, 0.42f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        c.drawCircle(w * 0.27f, h * 0.58f, w * 0.11f, p)

        // 6) Compact ColorChecker + Grayscale ramp strip along bottom edge
        p.shader = null
        val stripTop = h * 0.855f
        val stripH = h - stripTop
        val swatches = intArrayOf(
            Color.rgb(24, 24, 24),
            Color.rgb(92, 92, 92),
            Color.rgb(164, 164, 164),
            Color.rgb(236, 236, 236),
            Color.rgb(198, 148, 124), // light skin
            Color.rgb(138, 92, 72),   // dark skin
            Color.rgb(196, 62, 66),   // red
            Color.rgb(228, 168, 52),  // amber
            Color.rgb(74, 148, 82),   // foliage green
            Color.rgb(46, 142, 164),  // cyan/teal
            Color.rgb(58, 94, 168),   // sky blue
            Color.rgb(154, 84, 148),  // magenta
        )
        val sw = w / swatches.size
        for (i in swatches.indices) {
            p.color = swatches[i]
            c.drawRect(i * sw, stripTop, (i + 1) * sw + 1f, stripTop + stripH, p)
        }
        return bmp
    }

    fun decodeFromUri(ctx: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        val maxSide = max(bounds.outWidth, bounds.outHeight)
        while (maxSide / (sample * 2) >= MAX_PREVIEW_DIM) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null

        val curMax = max(decoded.width, decoded.height)
        if (curMax <= MAX_PREVIEW_DIM) {
            return if (decoded.config == Bitmap.Config.ARGB_8888) {
                decoded
            } else {
                decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
            }
        }
        val scale = MAX_PREVIEW_DIM.toFloat() / curMax.toFloat()
        val dstW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, dstW, dstH, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }
}
