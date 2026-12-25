/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.stack

import com.nxwa.nxconnect.desktop.transfer.AtomicFileWriter
import com.nxwa.nxconnect.stack.GhostRejectionPreset
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.sin

class DesktopBurstPipelineTest {

    private lateinit var tempDir: File
    private lateinit var outputDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("nx_desktop_stack_test_").toFile()
        outputDir = File(tempDir, "out").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun stacksFourNoisyJpegsReducesNoiseAndPreservesExifApp1() {
        val w = 256
        val h = 192
        val clean = makeSyntheticScene(w, h)
        val exifApp1 = buildSyntheticExifApp1(orientation = 1, iso = 6400)

        val frames = (0 until 4).map { idx ->
            val noisy = addGaussianNoise(clean, w, h, sigma = 22f, seed = 42L + idx)
            val jpegBytes = encodeJpegBytes(noisy, w, h, quality = 0.96f)
            val withExif = DesktopBurstPipeline.spliceExifApp1Segment(jpegBytes, exifApp1)
            File(tempDir, "frame_0$idx.jpg").also { it.writeBytes(withExif) }
        }

        val phasesSeen = ArrayList<DesktopBurstPipeline.Phase>()
        val result = DesktopBurstPipeline.run(
            files = frames,
            outputDir = outputDir,
            options = DesktopBurstPipeline.Options(
                preset = GhostRejectionPreset.STATIC,
                autoAlign = true,
                rejectBlurryFrames = false,
                outputFileName = "stacked_test.jpg",
                generatePreviews = true,
            ),
            onProgress = { phase, _, _, _ ->
                if (phasesSeen.lastOrNull() != phase) phasesSeen.add(phase)
            },
        )

        // 1. Output exists & no leftover .nxpart temp file
        assertTrue("Output JPEG must exist", result.outputFile.exists())
        assertTrue("Output JPEG must be non-empty", result.outputFile.length() > 0L)
        assertFalse(
            "Atomic temp file should be moved away",
            File(outputDir, "stacked_test.jpg${AtomicFileWriter.TEMP_SUFFIX}").exists(),
        )
        assertEquals(DesktopBurstPipeline.Phase.DONE, phasesSeen.lastOrNull())
        assertTrue("Expected ANALYZING phase", DesktopBurstPipeline.Phase.ANALYZING in phasesSeen)
        assertTrue("Expected MERGING phase", DesktopBurstPipeline.Phase.MERGING in phasesSeen)

        // 2. Dimensions match source frames
        val decodedOut = ImageIO.read(result.outputFile)
        assertNotNull("Output JPEG must decode cleanly", decodedOut)
        assertEquals(w, decodedOut.width)
        assertEquals(h, decodedOut.height)
        assertEquals(4, result.stats.usedFrames)

        // 3. Noise variance drops significantly compared to a single frame
        val singleFrameImg = ImageIO.read(result.refFile)
        val singleVar = computeErrorVariance(clean, singleFrameImg, margin = 12)
        val stackedVar = computeErrorVariance(clean, decodedOut, margin = 12)
        assertTrue(
            "Expected stacked error variance ($stackedVar) < single ($singleVar) * 0.55",
            stackedVar < singleVar * 0.55,
        )

        // 4. Raw EXIF APP1 segment is preserved byte-for-byte on output JPEG
        assertTrue("exifPreserved flag should be true", result.exifPreserved)
        assertEquals(6400, result.refIso)
        val outExif = DesktopBurstPipeline.extractExifApp1Segment(result.outputFile.readBytes())
        assertNotNull("Output JPEG must contain raw EXIF APP1 segment", outExif)
        assertArrayEquals("EXIF APP1 bytes must match reference exactly", exifApp1, outExif)
    }

    @Test
    fun parseExifMetaHandlesBigAndLittleEndian() {
        val le = buildSyntheticExifApp1(orientation = 6, iso = 3200, littleEndian = true)
        val metaLe = DesktopBurstPipeline.parseExifMeta(le)
        assertEquals(6, metaLe.orientation)
        assertEquals(3200, metaLe.iso)

        val be = buildSyntheticExifApp1(orientation = 8, iso = 12800, littleEndian = false)
        val metaBe = DesktopBurstPipeline.parseExifMeta(be)
        assertEquals(8, metaBe.orientation)
        assertEquals(12800, metaBe.iso)
    }

    @Test(expected = CancellationException::class)
    fun cancelsPromptlyWhenIsCancelledReturnsTrue() {
        val w = 96
        val h = 96
        val clean = makeSyntheticScene(w, h)
        val frames = (0 until 2).map { idx ->
            val jpeg = encodeJpegBytes(clean, w, h, quality = 0.9f)
            File(tempDir, "cancel_$idx.jpg").also { it.writeBytes(jpeg) }
        }
        DesktopBurstPipeline.run(
            files = frames,
            outputDir = outputDir,
            options = DesktopBurstPipeline.Options(outputFileName = "should_not_exist.jpg"),
            isCancelled = { true },
        )
    }

    // ---- Synthetic image & EXIF helpers ----

    private fun makeSyntheticScene(w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = (55 + (x * 110 / w) + (28 * sin(x * 0.12) * sin(y * 0.09)).toInt()).coerceIn(0, 255)
                val g = (65 + (y * 95 / h) + (22 * sin(x * 0.08 + y * 0.06)).toInt()).coerceIn(0, 255)
                val b = (80 + ((x + y) * 60 / (w + h))).coerceIn(0, 255)
                out[y * w + x] = (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private fun addGaussianNoise(src: IntArray, w: Int, h: Int, sigma: Float, seed: Long): IntArray {
        val rnd = Random(seed)
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            val px = src[i]
            val r = (((px ushr 16) and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            val g = (((px ushr 8) and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            val b = ((px and 0xFF) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            out[i] = (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun encodeJpegBytes(rgb: IntArray, w: Int, h: Int, quality: Float): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        img.setRGB(0, 0, w, h, rgb, 0, w)
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality
            }
            val baos = ByteArrayOutputStream()
            MemoryCacheImageOutputStream(baos).use { out ->
                writer.output = out
                writer.write(null, IIOImage(img, null, null), param)
                out.flush()
            }
            return baos.toByteArray()
        } finally {
            writer.dispose()
            img.flush()
        }
    }

    private fun computeErrorVariance(clean: IntArray, img: BufferedImage, margin: Int): Double {
        val w = img.width
        val h = img.height
        val actual = IntArray(w * h)
        img.getRGB(0, 0, w, h, actual, 0, w)

        var sum = 0.0
        var sumSq = 0.0
        var cnt = 0L
        for (y in margin until (h - margin)) {
            for (x in margin until (w - margin)) {
                val idx = y * w + x
                val c = clean[idx]
                val a = actual[idx]
                val dr = (((a ushr 16) and 0xFF) - ((c ushr 16) and 0xFF)).toDouble()
                val dg = (((a ushr 8) and 0xFF) - ((c ushr 8) and 0xFF)).toDouble()
                val db = ((a and 0xFF) - (c and 0xFF)).toDouble()
                sum += dr + dg + db
                sumSq += dr * dr + dg * dg + db * db
                cnt += 3
            }
        }
        val mean = sum / cnt
        return (sumSq / cnt) - mean * mean
    }

    /**
     * Constructs a valid JPEG `APP1` (`0xFFE1`, `Exif\0\0`) segment containing IFD0 Orientation
     * and Exif SubIFD ISO tags.
     */
    private fun buildSyntheticExifApp1(
        orientation: Int,
        iso: Int,
        littleEndian: Boolean = true,
    ): ByteArray {
        val tiff = ByteArrayOutputStream()
        fun writeU16(v: Int) {
            if (littleEndian) {
                tiff.write(v and 0xFF)
                tiff.write((v ushr 8) and 0xFF)
            } else {
                tiff.write((v ushr 8) and 0xFF)
                tiff.write(v and 0xFF)
            }
        }
        fun writeU32(v: Int) {
            if (littleEndian) {
                tiff.write(v and 0xFF)
                tiff.write((v ushr 8) and 0xFF)
                tiff.write((v ushr 16) and 0xFF)
                tiff.write((v ushr 24) and 0xFF)
            } else {
                tiff.write((v ushr 24) and 0xFF)
                tiff.write((v ushr 16) and 0xFF)
                tiff.write((v ushr 8) and 0xFF)
                tiff.write(v and 0xFF)
            }
        }
        fun writeShortEntry(tag: Int, value: Int) {
            writeU16(tag)
            writeU16(3) // SHORT
            writeU32(1)
            writeU16(value)
            writeU16(0)
        }
        fun writeLongEntry(tag: Int, value: Int) {
            writeU16(tag)
            writeU16(4) // LONG
            writeU32(1)
            writeU32(value)
        }

        // TIFF header (8 bytes): endian, magic 42, IFD0 offset = 8
        if (littleEndian) {
            tiff.write('I'.code)
            tiff.write('I'.code)
        } else {
            tiff.write('M'.code)
            tiff.write('M'.code)
        }
        writeU16(0x002A)
        writeU32(8)

        // IFD0: 2 entries (Orientation 0x0112, ExifIFD pointer 0x8769)
        // offset = 8 + 2 + 2*12 + 4 = 38
        writeU16(2)
        writeShortEntry(0x0112, orientation)
        writeLongEntry(0x8769, 38)
        writeU32(0) // next IFD = none

        // Exif SubIFD at offset 38: 1 entry (PhotographicSensitivity / ISO 0x8827)
        writeU16(1)
        writeShortEntry(0x8827, iso)
        writeU32(0)

        val tiffBytes = tiff.toByteArray()
        val payloadLen = 6 + tiffBytes.size // "Exif\0\0" + TIFF
        val segLen = 2 + payloadLen

        val out = ByteArrayOutputStream(2 + segLen)
        out.write(0xFF)
        out.write(0xE1)
        out.write((segLen ushr 8) and 0xFF)
        out.write(segLen and 0xFF)
        out.write(byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0))
        out.write(tiffBytes)
        return out.toByteArray()
    }
}
