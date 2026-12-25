/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.stack

import com.nxwa.nxconnect.desktop.transfer.AtomicFileWriter
import com.nxwa.nxconnect.stack.BurstStacker
import com.nxwa.nxconnect.stack.FrameSource
import com.nxwa.nxconnect.stack.GhostRejectionPreset
import com.nxwa.nxconnect.stack.GrayImage
import com.nxwa.nxconnect.stack.PyramidAligner
import com.nxwa.nxconnect.stack.StackConfig
import com.nxwa.nxconnect.stack.StackProgress
import com.nxwa.nxconnect.stack.StackStats
import com.nxwa.nxconnect.stack.StripSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-JVM 28MP low-memory burst denoising pipeline for Windows Desktop.
 *
 * - Uses `javax.imageio.ImageReader` with `sourceSubsampling` for fast luma analysis/alignment
 *   and `sourceRegion` horizontal strip decoding to keep peak RAM low on 28MP JPEGs.
 * - Parallelizes frame probing and lets `:core`'s [BurstStacker] parallelize strip merging.
 * - Preserves the reference JPEG's raw `APP1` (`0xFFE1`, `Exif\0\0`) segment via pure-Kotlin
 *   marker splicing (zero external EXIF dependencies).
 * - Writes the final output atomically via `.nxpart` -> `Files.move(REPLACE_EXISTING)`.
 */
object DesktopBurstPipeline {

    const val MIN_FRAMES = 2
    const val MAX_FRAMES = 16
    private const val MAX_PREVIEW_EDGE = 2048
    private const val JPEG_QUALITY = 0.95f

    private val EXIF_HEADER = byteArrayOf(
        'E'.code.toByte(),
        'x'.code.toByte(),
        'i'.code.toByte(),
        'f'.code.toByte(),
        0x00,
        0x00,
    )

    private val STAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    enum class Phase {
        ANALYZING,
        ALIGNING,
        MERGING,
        ENCODING,
        SAVING,
        DONE,
    }

    data class Options(
        val preset: GhostRejectionPreset = GhostRejectionPreset.BALANCED,
        val autoAlign: Boolean = true,
        val rejectBlurryFrames: Boolean = true,
        val minSharpnessRatio: Float = 0.55f,
        val referenceIndex: Int = -1,
        val maxThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
        val outputFileName: String? = null,
        val jpegQuality: Float = JPEG_QUALITY,
        val generatePreviews: Boolean = true,
    )

    data class ExifMeta(
        val orientation: Int = 1,
        val iso: Int = 0,
    )

    data class PipelineResult(
        val outputFile: File,
        val stats: StackStats,
        val elapsedMs: Long,
        val refFile: File,
        val refIso: Int,
        val exifPreserved: Boolean,
        val estimatedSnrGainDb: Double,
        val refNoiseSigma: Float,
        val outNoiseSigma: Float,
        val previewRef: BufferedImage?,
        val previewOut: BufferedImage?,
    )

    /**
     * Suspends on [Dispatchers.IO] and cancels cleanly when the calling coroutine is cancelled.
     */
    suspend fun runAsync(
        files: List<File>,
        outputDir: File,
        options: Options = Options(),
        onProgress: (phase: Phase, done: Int, total: Int, fraction: Float) -> Unit = { _, _, _, _ -> },
    ): PipelineResult = withContext(Dispatchers.IO) {
        val ioCtx = this.coroutineContext
        run(
            files = files,
            outputDir = outputDir,
            options = options,
            isCancelled = { !ioCtx.isActive },
            onProgress = onProgress,
        )
    }

    /**
     * Executes the full burst alignment, linear-light YCbCr stacking, EXIF splicing,
     * and atomic save pipeline on the calling thread.
     */
    fun run(
        files: List<File>,
        outputDir: File,
        options: Options = Options(),
        isCancelled: () -> Boolean = { false },
        onProgress: (phase: Phase, done: Int, total: Int, fraction: Float) -> Unit = { _, _, _, _ -> },
    ): PipelineResult {
        require(files.size >= MIN_FRAMES) { "At least $MIN_FRAMES frames are required" }
        require(files.size <= MAX_FRAMES) { "At most $MAX_FRAMES frames are supported" }
        for (f in files) {
            require(f.exists() && f.isFile) { "Frame file does not exist: ${f.absolutePath}" }
        }

        val checkCancelled: () -> Unit = {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Burst stacking cancelled")
            }
        }

        val t0 = System.currentTimeMillis()
        checkCancelled()

        val sources = openSourcesParallel(files, options.maxThreads, checkCancelled)
        try {
            val width = sources[0].width
            val height = sources[0].height
            require(width > 0 && height > 0) { "Invalid image dimensions: ${width}x$height" }
            for (i in 1 until sources.size) {
                require(sources[i].width == width && sources[i].height == height) {
                    "Frame #${i + 1} (${files[i].name}) size ${sources[i].width}x${sources[i].height} " +
                        "does not match #1 (${width}x$height)"
                }
            }

            // Read first frame ISO hint for Immerkaer noise floor calibration
            val firstExifBytes = readHeaderExifApp1(files[0])
            val isoHint = firstExifBytes?.let { parseExifMeta(it).iso } ?: 0

            val config = StackConfig(
                preset = options.preset,
                referenceIndex = options.referenceIndex,
                isoHint = isoHint,
                maxGlobalShiftPx = if (options.autoAlign) 128 else 0,
                tileSearchRadiusPx = if (options.autoAlign) 12 else 0,
                stripHeight = if (max(width, height) >= 4000) 256 else 512,
                rejectBlurryFrames = options.rejectBlurryFrames,
                minSharpnessRatio = options.minSharpnessRatio,
                maxThreads = options.maxThreads.coerceIn(1, 8),
            )

            val sink = BufferedImageStripSink(width, height, checkCancelled)
            val stats = BurstStacker.stack(
                frames = sources,
                sink = sink,
                config = config,
                onProgress = { progress ->
                    checkCancelled()
                    val phase = when (progress.stage) {
                        StackProgress.Stage.ANALYZING -> Phase.ANALYZING
                        StackProgress.Stage.ALIGNING -> Phase.ALIGNING
                        StackProgress.Stage.MERGING -> Phase.MERGING
                        StackProgress.Stage.DONE -> Phase.ENCODING
                    }
                    // Reserve top 12% of progress bar for encoding & saving
                    val scaledFraction = when (progress.stage) {
                        StackProgress.Stage.DONE -> 0.88f
                        else -> (progress.fraction * 0.88f).coerceIn(0f, 0.88f)
                    }
                    onProgress(phase, progress.currentStep, progress.totalSteps, scaledFraction)
                },
            )

            checkCancelled()
            onProgress(Phase.ENCODING, 0, 1, 0.90f)

            val refFile = files[stats.referenceIndex]
            val refExifApp1 = readHeaderExifApp1(refFile)
            val refMeta = refExifApp1?.let { parseExifMeta(it) } ?: ExifMeta()

            // Encode stacked RGB image to JPEG bytes in memory, then splice reference APP1 EXIF
            val rawJpegBytes = encodeJpeg(sink.image, options.jpegQuality.coerceIn(0.5f, 1.0f))
            val finalJpegBytes: ByteArray
            val exifPreserved: Boolean
            if (refExifApp1 != null) {
                finalJpegBytes = spliceExifApp1Segment(rawJpegBytes, refExifApp1)
                exifPreserved = true
            } else {
                finalJpegBytes = rawJpegBytes
                exifPreserved = false
            }

            checkCancelled()
            onProgress(Phase.SAVING, 0, 1, 0.95f)

            val fileName = options.outputFileName?.takeIf { it.isNotBlank() }
                ?: "NX_STACK_${STAMP_FORMAT.format(LocalDateTime.now())}.jpg"
            val outputPath = AtomicFileWriter.writeBytes(outputDir.toPath(), fileName, finalJpegBytes)
            val outputFile = outputPath.toFile()

            checkCancelled()

            val previewRef = if (options.generatePreviews) {
                decodePreview(refFile, refMeta.orientation, MAX_PREVIEW_EDGE)
            } else {
                null
            }
            val previewOut = if (options.generatePreviews) {
                scaleAndOrient(sink.image, refMeta.orientation, MAX_PREVIEW_EDGE)
            } else {
                null
            }

            // Estimate residual noise sigma on preview (or downsampled image if previews disabled)
            val refSigma = previewRef?.let { estimateSigma(it) } ?: stats.estimatedNoiseSigma
            val outSigma = previewOut?.let { estimateSigma(it) } ?: estimateSigma(sink.image)

            // Release full-resolution backing raster promptly
            sink.image.flush()

            val theoreticalGainDb = if (stats.usedFrames > 1) {
                10.0 * log10(stats.usedFrames.toDouble())
            } else {
                0.0
            }

            val elapsedMs = System.currentTimeMillis() - t0
            onProgress(Phase.DONE, 1, 1, 1f)

            return PipelineResult(
                outputFile = outputFile,
                stats = stats,
                elapsedMs = elapsedMs,
                refFile = refFile,
                refIso = refMeta.iso,
                exifPreserved = exifPreserved,
                estimatedSnrGainDb = theoreticalGainDb,
                refNoiseSigma = refSigma,
                outNoiseSigma = outSigma,
                previewRef = previewRef,
                previewOut = previewOut,
            )
        } finally {
            for (src in sources) {
                runCatching { src.close() }
            }
        }
    }

    private fun openSourcesParallel(
        files: List<File>,
        maxThreads: Int,
        checkCancelled: () -> Unit,
    ): List<ImageIoFrameSource> {
        val threads = maxThreads.coerceIn(1, files.size)
        if (threads <= 1) {
            return files.map { file ->
                checkCancelled()
                ImageIoFrameSource(file, checkCancelled)
            }
        }
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val tasks = files.map { file ->
                Callable {
                    checkCancelled()
                    ImageIoFrameSource(file, checkCancelled)
                }
            }
            val opened = ArrayList<ImageIoFrameSource>(files.size)
            try {
                for (future in pool.invokeAll(tasks)) {
                    opened.add(future.get())
                }
                return opened
            } catch (e: Exception) {
                for (s in opened) runCatching { s.close() }
                val cause = e.cause
                if (cause is CancellationException) throw cause
                if (cause is RuntimeException) throw cause
                throw e
            }
        } finally {
            pool.shutdown()
        }
    }

    private fun encodeJpeg(image: BufferedImage, quality: Float): ByteArray {
        val writers = ImageIO.getImageWritersByFormatName("jpeg")
        check(writers.hasNext()) { "No JPEG ImageWriter available in this JVM" }
        val writer = writers.next()
        try {
            val rgbImage = if (image.type == BufferedImage.TYPE_INT_RGB) {
                image
            } else {
                val copy = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
                val g = copy.createGraphics()
                g.drawImage(image, 0, 0, null)
                g.dispose()
                copy
            }
            val param = writer.defaultWriteParam
            if (param.canWriteCompressed()) {
                param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = quality
            }
            val baos = ByteArrayOutputStream(2 * 1024 * 1024)
            MemoryCacheImageOutputStream(baos).use { out ->
                writer.output = out
                writer.write(null, IIOImage(rgbImage, null, null), param)
                out.flush()
            }
            if (rgbImage !== image) rgbImage.flush()
            return baos.toByteArray()
        } finally {
            writer.dispose()
        }
    }

    private fun estimateSigma(image: BufferedImage): Float {
        val step = when {
            max(image.width, image.height) >= 2400 -> 4
            max(image.width, image.height) >= 1200 -> 2
            else -> 1
        }
        val gw = (image.width + step - 1) / step
        val gh = (image.height + step - 1) / step
        val data = FloatArray(gw * gh)
        val row = IntArray(image.width)
        var outY = 0
        var y = 0
        while (y < image.height && outY < gh) {
            image.getRGB(0, y, image.width, 1, row, 0, image.width)
            val base = outY * gw
            var outX = 0
            var x = 0
            while (x < image.width && outX < gw) {
                val px = row[x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                data[base + outX] = 0.2126f * r + 0.7152f * g + 0.0722f * b
                x += step
                outX++
            }
            y += step
            outY++
        }
        return PyramidAligner.estimateNoiseSigma(GrayImage(gw, gh, data))
    }

    private fun decodePreview(file: File, orientation: Int, maxEdge: Int): BufferedImage {
        val iis = ImageIO.createImageInputStream(file)
            ?: throw IllegalStateException("Cannot open preview stream: ${file.name}")
        iis.use { stream ->
            val readers = ImageIO.getImageReaders(stream)
            check(readers.hasNext()) { "No ImageReader for ${file.name}" }
            val reader = readers.next()
            try {
                reader.setInput(stream, true, true)
                val w = reader.getWidth(0)
                val h = reader.getHeight(0)
                val sub = computeSubsampling(w, h, maxEdge)
                val param = reader.defaultReadParam
                if (sub > 1) {
                    param.setSourceSubsampling(sub, sub, 0, 0)
                }
                val raw = reader.read(0, param)
                return try {
                    scaleAndOrient(raw, orientation, maxEdge)
                } finally {
                    raw.flush()
                }
            } finally {
                reader.dispose()
            }
        }
    }

    private fun scaleAndOrient(src: BufferedImage, orientation: Int, maxEdge: Int): BufferedImage {
        val longest = max(src.width, src.height)
        val scale = if (longest > maxEdge) maxEdge.toDouble() / longest.toDouble() else 1.0
        val scaledW = max(1, (src.width * scale).roundToInt())
        val scaledH = max(1, (src.height * scale).roundToInt())

        val swapDims = orientation == 5 || orientation == 6 || orientation == 7 || orientation == 8
        val dstW = if (swapDims) scaledH else scaledW
        val dstH = if (swapDims) scaledW else scaledH

        val out = BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR,
            )
            val tx = AffineTransform()
            when (orientation) {
                2 -> { // Flip horizontal
                    tx.translate(scaledW.toDouble(), 0.0)
                    tx.scale(-1.0, 1.0)
                }
                3 -> { // Rotate 180
                    tx.translate(scaledW.toDouble(), scaledH.toDouble())
                    tx.rotate(Math.PI)
                }
                4 -> { // Flip vertical
                    tx.translate(0.0, scaledH.toDouble())
                    tx.scale(1.0, -1.0)
                }
                5 -> { // Transpose
                    tx.rotate(Math.PI / 2.0)
                    tx.scale(1.0, -1.0)
                }
                6 -> { // Rotate 90 CW
                    tx.translate(scaledH.toDouble(), 0.0)
                    tx.rotate(Math.PI / 2.0)
                }
                7 -> { // Transverse
                    tx.translate(scaledH.toDouble(), scaledW.toDouble())
                    tx.rotate(Math.PI / 2.0)
                    tx.scale(-1.0, 1.0)
                }
                8 -> { // Rotate 270 CW (90 CCW)
                    tx.translate(0.0, scaledW.toDouble())
                    tx.rotate(-Math.PI / 2.0)
                }
            }
            if (scale != 1.0) {
                tx.scale(scale, scale)
            }
            g.drawImage(src, tx, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun computeSubsampling(w: Int, h: Int, maxEdge: Int): Int {
        var sub = 1
        var longest = max(w, h)
        while (longest / 2 >= maxEdge) {
            sub *= 2
            longest /= 2
        }
        return sub
    }

    // ---- Pure-Kotlin EXIF APP1 (`0xFFE1`, `Exif\0\0`) extraction & splicing ----

    /**
     * Reads only the JPEG header segments of [file] up to `SOS` (`0xFFDA`) and extracts the
     * raw `APP1` (`0xFFE1`) segment starting with `Exif\0\0`, if present.
     */
    fun readHeaderExifApp1(file: File): ByteArray? = runCatching {
        Files.newInputStream(file.toPath()).use { input ->
            val soi0 = input.read()
            val soi1 = input.read()
            if (soi0 != 0xFF || soi1 != 0xD8) return@runCatching null

            while (true) {
                var b = input.read()
                if (b == -1) return@runCatching null
                if (b != 0xFF) return@runCatching null
                while (b == 0xFF) {
                    b = input.read()
                    if (b == -1) return@runCatching null
                }
                // Stop at Start Of Scan or End Of Image
                if (b == 0xDA || b == 0xD9) return@runCatching null
                // Standalone markers without length field
                if (b == 0x00 || b == 0x01 || b == 0xD8 || b in 0xD0..0xD7) continue

                val lenHi = input.read()
                val lenLo = input.read()
                if (lenHi == -1 || lenLo == -1) return@runCatching null
                val segLen = (lenHi shl 8) or lenLo
                if (segLen < 2) return@runCatching null
                val payloadLen = segLen - 2

                if (b == 0xE1 && payloadLen >= EXIF_HEADER.size) {
                    val payload = ByteArray(payloadLen)
                    var read = 0
                    while (read < payloadLen) {
                        val n = input.read(payload, read, payloadLen - read)
                        if (n <= 0) return@runCatching null
                        read += n
                    }
                    if (startsWith(payload, 0, EXIF_HEADER)) {
                        val segment = ByteArray(4 + payloadLen)
                        segment[0] = 0xFF.toByte()
                        segment[1] = 0xE1.toByte()
                        segment[2] = lenHi.toByte()
                        segment[3] = lenLo.toByte()
                        System.arraycopy(payload, 0, segment, 4, payloadLen)
                        return@runCatching segment
                    }
                } else {
                    var remaining = payloadLen.toLong()
                    while (remaining > 0L) {
                        val skipped = input.skip(remaining)
                        if (skipped > 0L) {
                            remaining -= skipped
                        } else {
                            if (input.read() == -1) return@runCatching null
                            remaining--
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    }.getOrNull()

    /**
     * Extracts the raw `APP1` (`0xFFE1`, `Exif\0\0`) segment from an in-memory JPEG byte array.
     */
    fun extractExifApp1Segment(jpegBytes: ByteArray): ByteArray? {
        if (jpegBytes.size < 4) return null
        if ((jpegBytes[0].toInt() and 0xFF) != 0xFF || (jpegBytes[1].toInt() and 0xFF) != 0xD8) {
            return null
        }
        var pos = 2
        while (pos < jpegBytes.size) {
            if ((jpegBytes[pos].toInt() and 0xFF) != 0xFF) return null
            while (pos < jpegBytes.size && (jpegBytes[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= jpegBytes.size) return null
            val marker = jpegBytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xDA || marker == 0xD9) return null
            if (marker == 0x00 || marker == 0x01 || marker == 0xD8 || marker in 0xD0..0xD7) continue
            if (pos + 2 > jpegBytes.size) return null
            val segStart = pos - 2
            val segLen = readU16BE(jpegBytes, pos)
            if (segLen < 2 || pos + segLen > jpegBytes.size) return null
            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            if (marker == 0xE1 && payloadLen >= EXIF_HEADER.size &&
                startsWith(jpegBytes, payloadStart, EXIF_HEADER)
            ) {
                return jpegBytes.copyOfRange(segStart, pos + segLen)
            }
            pos += segLen
        }
        return null
    }

    /**
     * Splices a raw `APP1` (`0xFFE1`, `Exif\0\0`) segment into [targetJpeg], immediately after
     * `SOI` and any `APP0` (JFIF) segments, stripping any preexisting `Exif\0\0` `APP1` segment.
     */
    fun spliceExifApp1Segment(targetJpeg: ByteArray, exifApp1: ByteArray): ByteArray {
        require(targetJpeg.size >= 4) { "Target JPEG too small" }
        require((targetJpeg[0].toInt() and 0xFF) == 0xFF && (targetJpeg[1].toInt() and 0xFF) == 0xD8) {
            "Target bytes are not a valid JPEG (missing SOI)"
        }
        if (exifApp1.size < 4 + EXIF_HEADER.size) return targetJpeg
        if ((exifApp1[0].toInt() and 0xFF) != 0xFF || (exifApp1[1].toInt() and 0xFF) != 0xE1) {
            return targetJpeg
        }
        if (!startsWith(exifApp1, 4, EXIF_HEADER)) return targetJpeg
        val declaredLen = readU16BE(exifApp1, 2)
        if (declaredLen != exifApp1.size - 2) return targetJpeg

        val out = ByteArrayOutputStream(targetJpeg.size + exifApp1.size)
        out.write(0xFF)
        out.write(0xD8)

        var pos = 2
        var inserted = false

        while (pos < targetJpeg.size) {
            val markerStart = pos
            if ((targetJpeg[pos].toInt() and 0xFF) != 0xFF) {
                // Unexpected non-marker byte; copy remainder safely
                if (!inserted) {
                    out.write(exifApp1)
                    inserted = true
                }
                out.write(targetJpeg, markerStart, targetJpeg.size - markerStart)
                return out.toByteArray()
            }
            while (pos < targetJpeg.size && (targetJpeg[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= targetJpeg.size) {
                if (!inserted) {
                    out.write(exifApp1)
                    inserted = true
                }
                out.write(targetJpeg, markerStart, targetJpeg.size - markerStart)
                return out.toByteArray()
            }
            val marker = targetJpeg[pos].toInt() and 0xFF
            pos++

            if (marker == 0xDA || marker == 0xD9) {
                if (!inserted) {
                    out.write(exifApp1)
                    inserted = true
                }
                out.write(targetJpeg, markerStart, targetJpeg.size - markerStart)
                return out.toByteArray()
            }

            if (marker == 0x00 || marker == 0x01 || marker == 0xD8 || marker in 0xD0..0xD7) {
                out.write(targetJpeg, markerStart, pos - markerStart)
                continue
            }

            if (pos + 2 > targetJpeg.size) {
                if (!inserted) {
                    out.write(exifApp1)
                    inserted = true
                }
                out.write(targetJpeg, markerStart, targetJpeg.size - markerStart)
                return out.toByteArray()
            }

            val segLen = readU16BE(targetJpeg, pos)
            val segEnd = pos + segLen
            if (segLen < 2 || segEnd > targetJpeg.size) {
                if (!inserted) {
                    out.write(exifApp1)
                    inserted = true
                }
                out.write(targetJpeg, markerStart, targetJpeg.size - markerStart)
                return out.toByteArray()
            }

            // Keep APP0 (JFIF) before EXIF APP1
            if (marker == 0xE0) {
                out.write(targetJpeg, markerStart, segEnd - markerStart)
                pos = segEnd
                continue
            }

            // Insert reference EXIF APP1 right after SOI + APP0
            if (!inserted) {
                out.write(exifApp1)
                inserted = true
            }

            // Skip any existing Exif\0\0 APP1 segment to prevent duplicates
            val isExistingExifApp1 = marker == 0xE1 &&
                segLen - 2 >= EXIF_HEADER.size &&
                startsWith(targetJpeg, pos + 2, EXIF_HEADER)
            if (!isExistingExifApp1) {
                out.write(targetJpeg, markerStart, segEnd - markerStart)
            }
            pos = segEnd
        }

        if (!inserted) {
            out.write(exifApp1)
        }
        return out.toByteArray()
    }

    /**
     * Minimal bounds-checked TIFF parser to extract Orientation (0x0112) and ISO (0x8827 / 0x8832)
     * from a raw `APP1` EXIF segment.
     */
    fun parseExifMeta(exifApp1: ByteArray): ExifMeta {
        val tiffStart = 10 // FF E1 lenHi lenLo 'E' 'x' 'i' 'f' 00 00
        if (exifApp1.size < tiffStart + 8) return ExifMeta()
        if (!startsWith(exifApp1, 4, EXIF_HEADER)) return ExifMeta()

        val b0 = exifApp1[tiffStart].toInt() and 0xFF
        val b1 = exifApp1[tiffStart + 1].toInt() and 0xFF
        val littleEndian = when {
            b0 == 'I'.code && b1 == 'I'.code -> true
            b0 == 'M'.code && b1 == 'M'.code -> false
            else -> return ExifMeta()
        }

        fun u16(offset: Int): Int {
            if (offset < 0 || offset + 2 > exifApp1.size) return 0
            val a = exifApp1[offset].toInt() and 0xFF
            val b = exifApp1[offset + 1].toInt() and 0xFF
            return if (littleEndian) (b shl 8) or a else (a shl 8) or b
        }

        fun u32(offset: Int): Int {
            if (offset < 0 || offset + 4 > exifApp1.size) return 0
            val a = exifApp1[offset].toInt() and 0xFF
            val b = exifApp1[offset + 1].toInt() and 0xFF
            val c = exifApp1[offset + 2].toInt() and 0xFF
            val d = exifApp1[offset + 3].toInt() and 0xFF
            return if (littleEndian) {
                (d shl 24) or (c shl 16) or (b shl 8) or a
            } else {
                (a shl 24) or (b shl 16) or (c shl 8) or d
            }
        }

        if (u16(tiffStart + 2) != 0x002A) return ExifMeta()
        val ifd0Rel = u32(tiffStart + 4)
        if (ifd0Rel <= 0) return ExifMeta()

        var orientation = 1
        var exifIfdRel = 0
        var iso = 0
        var rei = 0

        val ifd0Pos = tiffStart + ifd0Rel
        if (ifd0Pos + 2 <= exifApp1.size) {
            val count = u16(ifd0Pos)
            for (i in 0 until count) {
                val entry = ifd0Pos + 2 + i * 12
                if (entry + 12 > exifApp1.size) break
                val tag = u16(entry)
                val type = u16(entry + 2)
                when (tag) {
                    0x0112 -> if (type == 3) {
                        val v = u16(entry + 8)
                        if (v in 1..8) orientation = v
                    }
                    0x8769 -> if (type == 4) {
                        exifIfdRel = u32(entry + 8)
                    }
                }
            }
        }

        if (exifIfdRel > 0) {
            val exifPos = tiffStart + exifIfdRel
            if (exifPos + 2 <= exifApp1.size) {
                val count = u16(exifPos)
                for (i in 0 until count) {
                    val entry = exifPos + 2 + i * 12
                    if (entry + 12 > exifApp1.size) break
                    val tag = u16(entry)
                    val type = u16(entry + 2)
                    when (tag) {
                        0x8827 -> {
                            iso = if (type == 3) u16(entry + 8) else if (type == 4) u32(entry + 8) else 0
                        }
                        0x8832 -> {
                            rei = if (type == 4) u32(entry + 8) else if (type == 3) u16(entry + 8) else 0
                        }
                    }
                }
            }
        }

        return ExifMeta(
            orientation = orientation,
            iso = if (iso > 0) iso else rei,
        )
    }

    private fun readU16BE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun startsWith(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset < 0 || offset + prefix.size > data.size) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }

    /**
     * Streaming [FrameSource] backed by a persistent `javax.imageio.ImageReader`.
     * Uses `sourceSubsampling` for fast luma analysis/alignment and `sourceRegion` for low-RAM
     * strip decoding.
     */
    class ImageIoFrameSource(
        val file: File,
        private val checkCancelled: () -> Unit = {},
    ) : FrameSource, Closeable {

        private val inputStream = ImageIO.createImageInputStream(file)
            ?: throw IllegalStateException("Cannot open image stream: ${file.name}")
        private val reader: ImageReader

        override val width: Int
        override val height: Int

        init {
            val readers = ImageIO.getImageReaders(inputStream)
            if (!readers.hasNext()) {
                runCatching { inputStream.close() }
                throw IllegalStateException("No ImageReader available for ${file.name}")
            }
            reader = readers.next()
            try {
                reader.setInput(inputStream, true, true)
                width = reader.getWidth(0)
                height = reader.getHeight(0)
            } catch (e: Exception) {
                runCatching { reader.dispose() }
                runCatching { inputStream.close() }
                throw e
            }
        }

        @Synchronized
        override fun readStrip(yStart: Int, stripHeight: Int, dst: IntArray) {
            checkCancelled()
            val param = reader.defaultReadParam
            param.sourceRegion = Rectangle(0, yStart, width, stripHeight)
            val stripImg = reader.read(0, param)
            try {
                val readW = stripImg.width
                val readH = stripImg.height
                if (readW == width && readH == stripHeight) {
                    stripImg.getRGB(0, 0, width, stripHeight, dst, 0, width)
                } else {
                    val copyW = minOf(width, readW)
                    val copyH = minOf(stripHeight, readH)
                    stripImg.getRGB(0, 0, copyW, copyH, dst, 0, width)
                }
            } finally {
                stripImg.flush()
            }
        }

        @Synchronized
        override fun readDownsampledLuma(factor: Int): GrayImage {
            checkCancelled()
            val f = factor.coerceAtLeast(1)
            val param = reader.defaultReadParam
            if (f > 1) {
                param.setSourceSubsampling(f, f, 0, 0)
            }
            val img = reader.read(0, param)
            try {
                val bw = img.width
                val bh = img.height
                val px = IntArray(bw * bh)
                img.getRGB(0, 0, bw, bh, px, 0, bw)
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
                img.flush()
            }
        }

        @Synchronized
        override fun close() {
            runCatching { reader.dispose() }
            runCatching { inputStream.close() }
        }
    }

    /**
     * [StripSink] writing processed ARGB strips into a `TYPE_INT_RGB` [BufferedImage].
     */
    class BufferedImageStripSink(
        val width: Int,
        val height: Int,
        private val checkCancelled: () -> Unit = {},
    ) : StripSink {

        val image: BufferedImage = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)

        override fun writeStrip(yStart: Int, stripHeight: Int, argb: IntArray) {
            checkCancelled()
            image.setRGB(0, yStart, width, stripHeight, argb, 0, width)
        }
    }
}
