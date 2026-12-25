/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.lut

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.nxwa.nxconnect.lut.NxLutCodec
import com.nxwa.nxconnect.lut.NxLutRepo
import com.nxwa.nxconnect.net.NxCamera
import java.awt.Color
import java.awt.GradientPaint
import java.awt.LinearGradientPaint
import java.awt.RadialGradientPaint
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/**
 * Pure-JVM backend helpers for the Desktop LUT Studio:
 *  - Procedural colorful sample photo (skin tone + foliage + sky + ColorChecker + neutral ramp)
 *  - Local `.jpg`/`.png` photo loading & camera thumbnail fetching (scaled for snappy real-time preview)
 *  - Real-time `:core` [NxLutCodec] 17³ CrCbY rendering on [Dispatchers.Default] -> Skia [ImageBitmap]
 *  - Local `.cube` (17³/33³/65³) / `.bin` (19,652 / 19,712 B) parse, compile, sanitize, and upload
 *  - Thread-safe pure-Kotlin LRU cache for downloaded camera `.bin` slot tables
 */
object DesktopLutStudio {

    const val MAX_PREVIEW_DIM = 640
    private const val SAMPLE_W = 640
    private const val SAMPLE_H = 400

    /** Immutable preview source image with pre-extracted ARGB_8888 pixels and Skia bitmap. */
    data class PreviewSource(
        val width: Int,
        val height: Int,
        val pixelsArgb: IntArray,
        val imageBitmap: ImageBitmap,
        val label: String,
        val isBuiltInSample: Boolean = false,
    )

    /** Result of parsing & compiling a local `.cube` or `.bin` LUT file. */
    data class ImportedLut(
        val sourceFile: File,
        val format: String,
        val cubeSize: Int?,
        val title: String?,
        val suggestedName: String,
        val slotBytes: ByteArray,
    )

    /** Thread-safe pure-Kotlin LRU cache of downloaded camera `.bin` tables for instant switching. */
    class LutSlotCache(private val maxEntries: Int = 64) {
        private val lock = Any()
        private val slots = object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
                size > maxEntries
        }
        private val stockTables = HashMap<String, ByteArray>()

        private fun key(ip: String, domain: NxLutRepo.Domain, name: String): String =
            "$ip|${domain.name}|$name"

        fun getSlot(ip: String, domain: NxLutRepo.Domain, name: String): ByteArray? =
            synchronized(lock) { slots[key(ip, domain, name)] }

        fun putSlot(ip: String, domain: NxLutRepo.Domain, name: String, bytes: ByteArray) {
            if (!NxLutCodec.isValidNativeSlot(bytes)) return
            synchronized(lock) { slots[key(ip, domain, name)] = bytes }
        }

        fun invalidateSlot(ip: String, domain: NxLutRepo.Domain, name: String) {
            synchronized(lock) { slots.remove(key(ip, domain, name)) }
        }

        fun hasSlot(ip: String, domain: NxLutRepo.Domain, name: String): Boolean =
            synchronized(lock) { slots.containsKey(key(ip, domain, name)) }

        fun getStock(ip: String): ByteArray? =
            synchronized(lock) { stockTables[ip] }

        fun putStock(ip: String, bytes: ByteArray) {
            if (!NxLutCodec.isValidNativeSlot(bytes)) return
            synchronized(lock) { stockTables[ip] = bytes }
        }

        fun clearForCamera(ip: String) {
            val prefix = "$ip|"
            synchronized(lock) {
                val it = slots.keys.iterator()
                while (it.hasNext()) {
                    if (it.next().startsWith(prefix)) it.remove()
                }
                stockTables.remove(ip)
            }
        }

        fun clearAll() {
            synchronized(lock) {
                slots.clear()
                stockTables.clear()
            }
        }
    }

    /** Generates a rich built-in test image with sky, sun glow, foliage, skin tones, patches & neutral ramp. */
    fun createSamplePhoto(width: Int = SAMPLE_W, height: Int = SAMPLE_H): PreviewSource {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_COLOR_RENDERING, RenderingHints.VALUE_COLOR_RENDER_QUALITY)

            val w = width.toFloat()
            val h = height.toFloat()

            // 1) Sky gradient (deep blue zenith -> soft azure -> warm golden-hour horizon)
            g.paint = LinearGradientPaint(
                0f, 0f, 0f, h * 0.60f,
                floatArrayOf(0f, 0.42f, 0.78f, 1f),
                arrayOf(
                    Color(32, 76, 138),
                    Color(88, 146, 200),
                    Color(228, 180, 142),
                    Color(248, 206, 152),
                ),
            )
            g.fillRect(0, 0, width, (h * 0.66f).roundToInt())

            // 2) Warm sun glow (highlight roll-off & color cast check)
            g.paint = RadialGradientPaint(
                w * 0.73f, h * 0.34f, w * 0.30f,
                floatArrayOf(0f, 0.35f, 1f),
                arrayOf(
                    Color(255, 246, 218, 245),
                    Color(252, 196, 126, 145),
                    Color(240, 158, 96, 0),
                ),
            )
            val sunR = w * 0.30f
            g.fillOval((w * 0.73f - sunR).toInt(), (h * 0.34f - sunR).toInt(), (sunR * 2).toInt(), (sunR * 2).toInt())

            // 3) Distant blue-green mountain ridge
            val ridge1 = Path2D.Float().apply {
                moveTo(0f, h * 0.56f)
                quadTo(w * 0.22f, h * 0.38f, w * 0.48f, h * 0.52f)
                quadTo(w * 0.76f, h * 0.42f, w, h * 0.55f)
                lineTo(w, h)
                lineTo(0f, h)
                closePath()
            }
            g.paint = GradientPaint(0f, h * 0.40f, Color(66, 96, 124), 0f, h * 0.72f, Color(38, 62, 84))
            g.fill(ridge1)

            // 4) Midground lush foliage hill (green separation & shadow density)
            val ridge2 = Path2D.Float().apply {
                moveTo(0f, h * 0.63f)
                quadTo(w * 0.28f, h * 0.53f, w * 0.56f, h * 0.65f)
                quadTo(w * 0.80f, h * 0.72f, w, h * 0.60f)
                lineTo(w, h)
                lineTo(0f, h)
                closePath()
            }
            g.paint = GradientPaint(0f, h * 0.54f, Color(72, 124, 70), 0f, h * 0.88f, Color(28, 56, 36))
            g.fill(ridge2)

            // 5) Foreground warm sunlit foliage accents (emerald + olive highlights)
            val clusters = arrayOf(
                Triple(0.08f, 0.72f, Color(52, 108, 54)),
                Triple(0.14f, 0.76f, Color(84, 138, 64)),
                Triple(0.84f, 0.70f, Color(62, 118, 58)),
                Triple(0.92f, 0.75f, Color(98, 146, 62)),
                Triple(0.60f, 0.74f, Color(46, 94, 48)),
            )
            for ((cx, cy, col) in clusters) {
                val r = w * 0.085f
                g.paint = RadialGradientPaint(
                    w * cx - r * 0.25f, h * cy - r * 0.25f, r,
                    floatArrayOf(0f, 1f),
                    arrayOf(col.brighter(), col.darker()),
                )
                g.fillOval((w * cx - r).toInt(), (h * cy - r).toInt(), (r * 2).toInt(), (r * 2).toInt())
            }

            // 6) Skin-tone portrait lighting sphere (warm midtones, specular & deep shadow)
            val spX = w * 0.28f
            val spY = h * 0.56f
            val spR = w * 0.115f
            g.paint = RadialGradientPaint(
                spX - spR * 0.28f, spY - spR * 0.30f, spR * 1.15f,
                floatArrayOf(0f, 0.42f, 0.78f, 1f),
                arrayOf(
                    Color(246, 214, 190),
                    Color(214, 162, 130),
                    Color(142, 90, 68),
                    Color(56, 36, 30),
                ),
            )
            g.fillOval((spX - spR).toInt(), (spY - spR).toInt(), (spR * 2).toInt(), (spR * 2).toInt())

            // 7) Subtle neutral white-balance sphere (neutral midtone tint check)
            val nsX = w * 0.46f
            val nsY = h * 0.62f
            val nsR = w * 0.055f
            g.paint = RadialGradientPaint(
                nsX - nsR * 0.3f, nsY - nsR * 0.3f, nsR * 1.2f,
                floatArrayOf(0f, 0.55f, 1f),
                arrayOf(Color(242, 242, 240), Color(164, 164, 164), Color(62, 62, 66)),
            )
            g.fillOval((nsX - nsR).toInt(), (nsY - nsR).toInt(), (nsR * 2).toInt(), (nsR * 2).toInt())

            // 8) Neutral ramp (top half of bottom chart)
            val neutralTop = (h * 0.80f).roundToInt()
            val neutralH = (h * 0.065f).roundToInt()
            val grays = intArrayOf(16, 48, 84, 120, 156, 192, 224, 246)
            val gw = w / grays.size
            for (i in grays.indices) {
                val v = grays[i]
                g.color = Color(v, v, v)
                g.fillRect((i * gw).toInt(), neutralTop, gw.roundToInt() + 1, neutralH)
            }

            // 9) ColorChecker patches strip along bottom edge
            val patchTop = neutralTop + neutralH
            val patchH = height - patchTop
            val patches = arrayOf(
                Color(198, 148, 124), // light skin
                Color(138, 92, 72),   // dark skin
                Color(198, 58, 62),   // crimson red
                Color(232, 122, 54),  // orange
                Color(230, 186, 52),  // warm yellow
                Color(74, 152, 82),   // foliage green
                Color(44, 148, 168),  // teal / cyan
                Color(54, 96, 174),   // sky blue
                Color(112, 78, 164),  // violet
                Color(168, 82, 148),  // magenta
                Color(186, 166, 134), // sand / warm neutral
                Color(84, 108, 128),  // slate cool neutral
            )
            val pw = w / patches.size
            for (i in patches.indices) {
                g.color = patches[i]
                g.fillRect((i * pw).toInt(), patchTop, pw.roundToInt() + 1, patchH)
            }
        } finally {
            g.dispose()
        }
        return bufferedToPreviewSource(img, label = "Sample Chart", isBuiltInSample = true)
    }

    /** Loads a local `.jpg`/`.jpeg`/`.png` photo, scaled cleanly to [maxDim] for fast real-time LUT preview. */
    suspend fun loadLocalPhoto(file: File, maxDim: Int = MAX_PREVIEW_DIM): PreviewSource =
        withContext(Dispatchers.IO) {
            val decoded = ImageIO.read(file)
                ?: throw IOException("Unsupported or unreadable image: ${file.name}")
            val scaled = scaleToArgb(decoded, maxDim)
            bufferedToPreviewSource(scaled, label = file.name, isBuiltInSample = false)
        }

    /** Decodes encoded JPEG/PNG bytes (e.g., from a camera thumbnail) into a [PreviewSource]. */
    suspend fun decodePhotoBytes(
        bytes: ByteArray,
        label: String,
        maxDim: Int = MAX_PREVIEW_DIM,
    ): PreviewSource = withContext(Dispatchers.IO) {
        val decoded = ByteArrayInputStream(bytes).use { ImageIO.read(it) }
            ?: throw IOException("Failed to decode thumbnail bytes ($label)")
        val scaled = scaleToArgb(decoded, maxDim)
        bufferedToPreviewSource(scaled, label = label, isBuiltInSample = false)
    }

    /**
     * Pulls the newest thumbnail from the connected camera (or [preferredRelPath] if supplied).
     * Works on both daemon v2 (incl. `.SRW` embedded preview) and legacy / Reframe 8181.
     */
    suspend fun fetchCameraThumbnail(
        camera: NxCamera,
        preferredRelPath: String? = null,
    ): PreviewSource = withContext(Dispatchers.IO) {
        val relPath = preferredRelPath ?: run {
            val folders = camera.listFolders()
            if (folders.isEmpty()) throw IOException("No DCIM folders found on camera")
            var found: String? = null
            for (folder in folders) {
                val items = camera.listMedia(folder)
                val pick = items.firstOrNull { it.isPlainImage }
                    ?: if (!camera.isReframeOnly && camera.daemonCaps.rawThumb) items.firstOrNull { it.isRaw } else null
                if (pick != null) {
                    found = pick.relPath
                    break
                }
            }
            found ?: throw IOException("No previewable photo found on camera")
        }
        val bytes = camera.fetchThumb(relPath, width = MAX_PREVIEW_DIM, quality = 85)
        decodePhotoBytes(bytes, label = relPath.substringAfterLast('/'), maxDim = MAX_PREVIEW_DIM)
    }

    /**
     * Applies a 17³ CrCbY [slotBytes] table to [source] at [strengthPercent] (0..100%)
     * on [Dispatchers.Default] and returns a Skia [ImageBitmap].
     */
    suspend fun renderPreview(
        source: PreviewSource,
        slotBytes: ByteArray,
        strengthPercent: Int,
        stockBaseSlot: ByteArray? = null,
        dstBuffer: IntArray? = null,
    ): ImageBitmap = withContext(Dispatchers.Default) {
        val count = source.pixelsArgb.size
        val dst = if (dstBuffer != null && dstBuffer.size >= count) dstBuffer else IntArray(count)
        NxLutCodec.applySlotToArgb(
            srcArgb = source.pixelsArgb,
            dstArgb = dst,
            slotBytes = slotBytes,
            strengthPercent = strengthPercent.coerceIn(0, 100),
            stockBaseSlot = stockBaseSlot,
        )
        argbToImageBitmap(dst, source.width, source.height)
    }

    /**
     * Parses & compiles a local `.cube` (17³/33³/65³) or native `.bin` (19,652 / 19,712 B)
     * file into a validated 19,712-byte CrCbY slot table ready for instant preview and upload.
     */
    suspend fun parseAndCompileFile(file: File): ImportedLut = withContext(Dispatchers.Default) {
        if (!file.exists() || !file.isFile) {
            throw IOException("File not found: ${file.name}")
        }
        val ext = file.extension.lowercase()
        val raw = file.readBytes()
        when (ext) {
            "bin" -> {
                if (!NxLutCodec.isValidNativeSlot(raw)) {
                    throw IllegalArgumentException(
                        "Invalid .bin size: ${raw.size} bytes (expected ${NxLutCodec.TABLE_BYTES} or ${NxLutCodec.SLOT_BYTES})",
                    )
                }
                val normalized = if (raw.size == NxLutCodec.SLOT_BYTES) {
                    raw
                } else {
                    // Pad 19,652 B raw table into standard 19,712 B slot using identity blend at 100%
                    NxLutCodec.blendSlots(raw, raw, 100)
                }
                ImportedLut(
                    sourceFile = file,
                    format = ".bin (${raw.size} B)",
                    cubeSize = NxLutCodec.GRID_SIZE,
                    title = null,
                    suggestedName = NxLutCodec.sanitizeLutName(file.name),
                    slotBytes = normalized,
                )
            }
            "cube" -> {
                val text = raw.toString(Charsets.UTF_8)
                val cube = NxLutCodec.parseCube(text)
                val slot = NxLutCodec.compileCubeToNativeSlot(cube)
                val baseTitle = cube.title?.takeIf { it.isNotBlank() }
                ImportedLut(
                    sourceFile = file,
                    format = ".cube ${cube.size}³",
                    cubeSize = cube.size,
                    title = baseTitle,
                    suggestedName = NxLutCodec.sanitizeLutName(file.name),
                    slotBytes = slot,
                )
            }
            else -> throw IllegalArgumentException("Unsupported LUT format: .$ext (expected .cube or .bin)")
        }
    }

    /** Validates an imported LUT target name per [NxLutCodec.isValidImportName] (1–24 ASCII chars). */
    fun isValidImportName(name: String): Boolean = NxLutCodec.isValidImportName(name)

    /** Suggests a valid camera-safe LUT name from any raw filename or text. */
    fun sanitizeName(raw: String): String = NxLutCodec.sanitizeLutName(raw)

    /** Uploads a compiled slot table to the camera via [NxLutRepo] (HTTP-first + SSH fallback). */
    suspend fun uploadImportedLut(
        camera: NxCamera,
        name: String,
        slotBytes: ByteArray,
        domain: NxLutRepo.Domain,
    ): NxLutRepo.OpResult {
        val trimmed = name.trim()
        if (!NxLutCodec.isValidImportName(trimmed)) {
            return NxLutRepo.OpResult(
                ok = false,
                message = "Name must be 1–24 ASCII chars (A-Z, a-z, 0-9, _, -), not starting with _ or .",
            )
        }
        return NxLutRepo.uploadLutSlot(
            ip = camera.ip,
            name = trimmed,
            slotBytes = slotBytes,
            domain = domain,
            camera = camera,
        )
    }

    /** Converts a packed ARGB_8888 [IntArray] into a Skia Compose [ImageBitmap] (little-endian BGRA_8888). */
    fun argbToImageBitmap(argb: IntArray, width: Int, height: Int): ImageBitmap {
        val count = width * height
        val buf = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asIntBuffer().put(argb, 0, count)
        val bmp = SkiaBitmap()
        bmp.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
        bmp.installPixels(bmp.imageInfo, buf.array(), width * 4)
        return bmp.asComposeImageBitmap()
    }

    private fun scaleToArgb(src: BufferedImage, maxDim: Int): BufferedImage {
        val srcW = src.width.coerceAtLeast(1)
        val srcH = src.height.coerceAtLeast(1)
        val longest = max(srcW, srcH)
        val (dstW, dstH) = if (longest <= maxDim) {
            srcW to srcH
        } else {
            val scale = maxDim.toDouble() / longest.toDouble()
            (srcW * scale).roundToInt().coerceAtLeast(1) to (srcH * scale).roundToInt().coerceAtLeast(1)
        }
        if (src.type == BufferedImage.TYPE_INT_ARGB && dstW == srcW && dstH == srcH) {
            return src
        }
        val out = BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, dstW, dstH, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun bufferedToPreviewSource(
        img: BufferedImage,
        label: String,
        isBuiltInSample: Boolean,
    ): PreviewSource {
        val w = img.width
        val h = img.height
        val pixels = IntArray(w * h)
        img.getRGB(0, 0, w, h, pixels, 0, w)
        // Force opaque alpha so Skia ColorAlphaType.OPAQUE never displays transparent fringes
        for (i in pixels.indices) {
            pixels[i] = pixels[i] or 0xFF000000.toInt()
        }
        return PreviewSource(
            width = w,
            height = h,
            pixelsArgb = pixels,
            imageBitmap = argbToImageBitmap(pixels, w, h),
            label = label,
            isBuiltInSample = isBuiltInSample,
        )
    }
}
