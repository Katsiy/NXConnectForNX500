/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.sound

import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent

/**
 * Lightweight desktop WAV preview player built on JDK `javax.sound.sampled`.
 *
 * Note: JDK does not ship a native Vorbis `.ogg` decoder; callers should pass `.wav`
 * bytes for local preview and show a clear notice for `.ogg` (which still uploads & tests on camera).
 */
class DesktopSoundPlayer {

    @Volatile
    private var currentClip: Clip? = null

    fun playWav(bytes: ByteArray, onError: (String) -> Unit = {}) {
        stop()
        try {
            AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes)).use { ais ->
                val clip = AudioSystem.getClip()
                clip.addLineListener { ev ->
                    if (ev.type == LineEvent.Type.STOP) {
                        runCatching { clip.close() }
                        if (currentClip === clip) currentClip = null
                    }
                }
                clip.open(ais)
                currentClip = clip
                clip.start()
            }
        } catch (e: Exception) {
            stop()
            onError(e.message ?: e.javaClass.simpleName)
        }
    }

    fun stop() {
        val old = currentClip
        currentClip = null
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.close() }
        }
    }
}
