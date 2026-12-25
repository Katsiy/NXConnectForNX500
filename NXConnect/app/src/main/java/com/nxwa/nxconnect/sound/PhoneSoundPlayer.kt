/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/**
 * Lightweight phone-side preview player for `.wav` and `.ogg` shutter clips.
 */
class PhoneSoundPlayer(private val ctx: Context) {

    private var player: MediaPlayer? = null
    private var previewFile: File? = null

    fun play(bytes: ByteArray, ext: String, onError: (String) -> Unit = {}) {
        release()
        try {
            val tmp = File(ctx.cacheDir, "nx_shutter_preview.$ext")
            tmp.writeBytes(bytes)
            playFile(tmp, onError)
        } catch (e: Exception) {
            release()
            onError(e.message ?: e.javaClass.simpleName)
        }
    }

    fun playFile(file: File, onError: (String) -> Unit = {}) {
        release(deleteFile = false)
        previewFile = file
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    it.release()
                    if (player === it) {
                        player = null
                        deletePreviewFile()
                    }
                }
                setOnErrorListener { p, what, extra ->
                    p.release()
                    if (player === p) {
                        player = null
                        deletePreviewFile()
                    }
                    onError("MediaPlayer error ($what/$extra)")
                    true
                }
                setOnPreparedListener { p ->
                    if (player === p) {
                        runCatching { p.start() }.onFailure { e ->
                            release()
                            onError(e.message ?: e.javaClass.simpleName)
                        }
                    } else {
                        runCatching { p.release() }
                    }
                }
                prepareAsync()
            }
            player = mp
        } catch (e: Exception) {
            release()
            onError(e.message ?: e.javaClass.simpleName)
        }
    }

    fun release(deleteFile: Boolean = true) {
        val old = player
        player = null
        runCatching { if (old?.isPlaying == true) old.stop() }
        runCatching { old?.release() }
        if (deleteFile) deletePreviewFile()
    }

    private fun deletePreviewFile() {
        val f = previewFile
        previewFile = null
        if (f != null) runCatching { f.delete() }
    }
}
