/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.transfer

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Atomic file writer tailored for Lightroom Classic / Capture One Watched Folders.
 *
 * Always streams bytes to `<name>.nxpart` first, then atomically renames into place so
 * tethering software never ingests a half-written JPG or SRW.
 */
object AtomicFileWriter {

    const val TEMP_SUFFIX = ".nxpart"

    fun writeBytes(targetDir: Path, fileName: String, bytes: ByteArray): Path {
        val safeName = sanitizeName(fileName)
        Files.createDirectories(targetDir)
        val finalPath = targetDir.resolve(safeName)
        val tempPath = targetDir.resolve("$safeName$TEMP_SUFFIX")
        try {
            Files.write(tempPath, bytes)
            return atomicReplace(tempPath, finalPath)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tempPath) }
            throw e
        }
    }

    /**
     * Streams a download via [writer] into `<fileName>.nxpart`, then atomically moves it to [fileName].
     */
    suspend fun writeStreamed(
        targetDir: Path,
        fileName: String,
        writer: suspend (writeChunk: (ByteArray, Int) -> Unit) -> Long,
    ): Path {
        val safeName = sanitizeName(fileName)
        Files.createDirectories(targetDir)
        val finalPath = targetDir.resolve(safeName)
        val tempPath = targetDir.resolve("$safeName$TEMP_SUFFIX")
        try {
            Files.newOutputStream(tempPath).use { out ->
                writer { buf, len ->
                    if (len > 0) out.write(buf, 0, len)
                }
                out.flush()
            }
            return atomicReplace(tempPath, finalPath)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tempPath) }
            throw e
        }
    }

    fun atomicReplace(tempPath: Path, finalPath: Path): Path {
        try {
            Files.move(tempPath, finalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tempPath, finalPath, StandardCopyOption.REPLACE_EXISTING)
        }
        return finalPath
    }

    private fun sanitizeName(name: String): String =
        name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "nx_photo.jpg" }
}
