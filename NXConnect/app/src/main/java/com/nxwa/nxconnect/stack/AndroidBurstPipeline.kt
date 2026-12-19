/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 https://www.gnu.org/licenses/。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.stack

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.nxwa.nxconnect.transfer.MediaStoreWriter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/**
 * Android 端 28MP 低内存流式多帧降噪管线。
 *
 * 设计要点：
 *  - 使用 [BitmapRegionDecoder] 按条带解码原始传感器像素，避免多张 28MP Bitmap 同驻内存 OOM；
 *  - 保持原始传感器方向对齐融合，完整复制参考帧 EXIF（含 Orientation / ISO / 快门 / 镜头 / GPS）；
 *  - 成片先落盘到应用缓存 temp JPG 并立刻回收 28MP Bitmap，再按方向生成 ≤2048px 对比预览图。
 */
object AndroidBurstPipeline {

    data class PipelineResult(
        val tempOutputFile: File,
        val stats: StackStats,
        val elapsedMs: Long,
        val refIso: Int,
        val previewRef: Bitmap,
        val previewOut: Bitmap,
    )

    private val EXIF_TAGS_TO_COPY = arrayOf(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
    )

    /**
     * 在选图回调触发后立刻将系统选择器返回的临时 URI 一次性拷贝到本地缓存目录，
     * 避免 HyperOS 等厂商的临时 FileProvider URI 在二次打开时失效。
     */
    fun stageUrisToCache(ctx: Context, uris: List<Uri>): List<File> {
        val dir = File(ctx.cacheDir, "stack_input")
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        } else {
            dir.mkdirs()
        }
        val out = ArrayList<File>(uris.size)
        val buf = ByteArray(64 * 1024)
        for ((idx, uri) in uris.withIndex()) {
            val dst = File(dir, "frame_%02d.jpg".format(Locale.US, idx))
            var copied = false
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dst).use { fos ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                }
                copied = dst.length() > 0L
            }
            if (!copied) {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { input ->
                        FileOutputStream(dst).use { fos ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    copied = dst.length() > 0L
                }
            }
            if (!copied) {
                throw IllegalStateException("Cannot read selected photo #${idx + 1}: $uri")
            }
            out.add(dst)
        }
        return out
    }

    /** 清理选图暂存目录 */
    fun clearStagedCache(ctx: Context) {
        val dir = File(ctx.cacheDir, "stack_input")
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    /** 仅读取首帧尺寸与 ISO 信息，供选图后即时展示 */
    fun probeFirstFrame(file: File): Triple<Int, Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val iso = readIso(file)
        return Triple(opts.outWidth.coerceAtLeast(0), opts.outHeight.coerceAtLeast(0), iso)
    }

    /**
     * 执行完整的多帧对齐降噪管线（须在后台线程调用）。
     */
    fun run(
        ctx: Context,
        files: List<File>,
        preset: GhostRejectionPreset,
        onProgress: (StackProgress) -> Unit,
    ): PipelineResult {
        require(files.size >= 2) { "At least 2 photos are required" }
        val t0 = System.currentTimeMillis()
        val sources = ArrayList<AndroidFileFrameSource>(files.size)
        try {
            for (f in files) {
                sources.add(AndroidFileFrameSource(f))
            }
            val w = sources[0].width
            val h = sources[0].height
            require(w > 0 && h > 0) { "Invalid image dimensions: ${w}x$h" }
            for (i in 1 until sources.size) {
                require(sources[i].width == w && sources[i].height == h) {
                    "Photo #${i + 1} size (${sources[i].width}x${sources[i].height}) does not match #1 (${w}x$h)"
                }
            }

            val isoHint = readIso(files[0])
            val config = StackConfig(
                preset = preset,
                referenceIndex = -1,
                isoHint = isoHint,
                stripHeight = if (max(w, h) >= 4000) 256 else 512,
            )

            val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val stats: StackStats
            val tempFile = File(ctx.cacheDir, "nx_stack_latest.jpg")
            try {
                val sink = object : StripSink {
                    override fun writeStrip(yStart: Int, stripHeight: Int, argb: IntArray) {
                        outBitmap.setPixels(argb, 0, w, 0, yStart, w, stripHeight)
                    }
                }
                stats = BurstStacker.stack(
                    frames = sources,
                    sink = sink,
                    config = config,
                    onProgress = onProgress,
                )

                FileOutputStream(tempFile).use { fos ->
                    if (!outBitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)) {
                        throw IllegalStateException("Failed to encode output JPEG")
                    }
                }
            } finally {
                outBitmap.recycle()
            }

            val refFile = files[stats.referenceIndex]
            val refIso = readIso(refFile)
            val orientation = copyExif(refFile, tempFile, stats.usedFrames)

            val previewRef = decodePreviewFile(refFile, orientation, maxEdge = 2048)
            val previewOut = decodePreviewFile(tempFile, orientation, maxEdge = 2048)

            return PipelineResult(
                tempOutputFile = tempFile,
                stats = stats,
                elapsedMs = System.currentTimeMillis() - t0,
                refIso = refIso,
                previewRef = previewRef,
                previewOut = previewOut,
            )
        } finally {
            for (s in sources) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    /** 将已生成并写入 EXIF 的完整分辨率 JPG 直接保存到系统相册 DCIM/NXConnect/ */
    fun saveToGallery(ctx: Context, tempFile: File): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "NX_STACK_$stamp.jpg"
        val target = MediaStoreWriter.createImageTarget(ctx, displayName)
        try {
            FileInputStream(tempFile).use { input ->
                val out = target.output ?: throw IllegalStateException("Output stream unavailable")
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            MediaStoreWriter.finish(ctx, target)
            return target.displayPath
        } catch (e: Exception) {
            MediaStoreWriter.abort(ctx, target)
            throw e
        }
    }

    private fun readIso(file: File): Int = try {
        val exif = ExifInterface(file)
        exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
    } catch (_: Exception) {
        0
    }

    private fun copyExif(refFile: File, dstFile: File, usedFrames: Int): Int {
        var orientation = ExifInterface.ORIENTATION_NORMAL
        try {
            val srcExif = ExifInterface(refFile)
            val dstExif = ExifInterface(dstFile)
            orientation = srcExif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            for (tag in EXIF_TAGS_TO_COPY) {
                val v = srcExif.getAttribute(tag)
                if (v != null) dstExif.setAttribute(tag, v)
            }
            dstExif.setAttribute(
                ExifInterface.TAG_SOFTWARE,
                "NXConnect Multi-Frame Denoise ($usedFrames frames)",
            )
            dstExif.saveAttributes()
        } catch (_: Exception) {
        }
        return orientation
    }

    private fun decodePreviewFile(file: File, orientation: Int, maxEdge: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("Failed to decode output preview")
        return applyOrientation(raw, orientation)
    }

    private fun computeInSampleSize(w: Int, h: Int, maxEdge: Int): Int {
        var sample = 1
        var longest = max(w, h)
        while (longest / 2 >= maxEdge) {
            sample *= 2
            longest /= 2
        }
        return sample
    }

    private fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return src
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (rotated !== src) src.recycle()
        return rotated
    }

    /**
     * 基于本地文件 [BitmapRegionDecoder] 的单帧流式数据源。
     */
    private class AndroidFileFrameSource(
        private val file: File,
    ) : FrameSource, Closeable {

        override val width: Int
        override val height: Int
        private var decoder: BitmapRegionDecoder? = null

        init {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                throw IllegalStateException("Cannot decode photo dimensions: ${file.name}")
            }
            width = opts.outWidth
            height = opts.outHeight
        }

        private fun ensureDecoder(): BitmapRegionDecoder {
            decoder?.let { return it }
            val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(file.absolutePath)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(file.absolutePath, false)
            }
            decoder = created
            return created
        }

        override fun readStrip(yStart: Int, stripHeight: Int, dst: IntArray) {
            val dec = ensureDecoder()
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val rect = Rect(0, yStart, width, yStart + stripHeight)
            val stripBmp = dec.decodeRegion(rect, opts)
                ?: throw IllegalStateException("decodeRegion returned null for y=$yStart..${yStart + stripHeight}")
            try {
                stripBmp.getPixels(dst, 0, width, 0, 0, width, stripHeight)
            } finally {
                stripBmp.recycle()
            }
        }

        override fun readDownsampledLuma(factor: Int): GrayImage {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = factor.coerceAtLeast(1)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return super.readDownsampledLuma(factor)
            try {
                val bw = bmp.width
                val bh = bmp.height
                val px = IntArray(bw * bh)
                bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
                val gray = FloatArray(bw * bh)
                for (i in px.indices) {
                    val c = px[i]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    gray[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
                }
                return GrayImage(bw, bh, gray)
            } finally {
                bmp.recycle()
            }
        }

        override fun close() {
            decoder?.recycle()
            decoder = null
        }
    }
}
