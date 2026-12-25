/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.sound

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Built-in procedural shutter sound presets encoded as standard 16-bit mono PCM WAV (44.1 kHz).
 *
 * Every preset is tiny (~10–25 KB, well below the 512 KB camera limit), zero-dependency,
 * and playable directly by both Android MediaPlayer and camera PulseAudio (`paplay`).
 */
object ShutterSoundPresets {

    private const val SAMPLE_RATE = 44_100

    data class Preset(
        val id: String,
        val nameResId: Int,
        val descResId: Int,
        val durationMs: Int,
    )

    private val cache = HashMap<String, ByteArray>()

    fun wavBytes(id: String): ByteArray = synchronized(cache) {
        cache.getOrPut(id) { synthesize(id) }
    }

    private fun synthesize(id: String): ByteArray {
        val samples = when (id) {
            "slr_classic" -> synthSlrClassic()
            "rangefinder" -> synthRangefinder()
            "mirrorless_crisp" -> synthMirrorlessCrisp()
            "street_soft" -> synthStreetSoft()
            "film_retro" -> synthFilmRetro()
            else -> synthMirrorlessCrisp()
        }
        return encodeWav16(samples, SAMPLE_RATE)
    }

    /** Two-stage mechanical SLR mirror slap + shutter curtain snap (~105 ms). */
    private fun synthSlrClassic(): ShortArray {
        val n = (SAMPLE_RATE * 0.105).toInt()
        val out = DoubleArray(n)
        var rng = 0x5EED1234L
        fun noise(): Double {
            rng = (rng * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (rng.toDouble() / 0x7FFFFFFFL) - 1.0
        }
        var lp1 = 0.0
        var lp2 = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val nRaw = noise()
            lp1 += 0.35 * (nRaw - lp1)
            val hp = nRaw - lp1
            lp2 += 0.12 * (nRaw - lp2)

            // Stage 1: Mirror up & first curtain at t=0
            val env1 = exp(-t / 0.0085)
            val body1 = sin(2.0 * PI * 210.0 * t) * exp(-t / 0.014) * 0.65
            val click1 = (hp * 0.85 + lp2 * 0.45) * env1

            // Stage 2: Second curtain & mirror return at t=0.036s
            var stage2 = 0.0
            val t2 = t - 0.036
            if (t2 >= 0.0) {
                val env2 = exp(-t2 / 0.011)
                val body2 = sin(2.0 * PI * 165.0 * t2) * exp(-t2 / 0.018) * 0.55
                stage2 = ((hp * 0.72 + lp2 * 0.50) * env2 + body2) * 0.88
            }

            out[i] = tanh((click1 + body1 + stage2) * 1.35) * 0.92
        }
        return toPcm16(out)
    }

    /** Tactile Leica-like rangefinder cloth/leaf click (~60 ms). */
    private fun synthRangefinder(): ShortArray {
        val n = (SAMPLE_RATE * 0.060).toInt()
        val out = DoubleArray(n)
        var rng = 0xCAFEBABEL
        fun noise(): Double {
            rng = (rng * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (rng.toDouble() / 0x7FFFFFFFL) - 1.0
        }
        var lp = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val nRaw = noise()
            lp += 0.25 * (nRaw - lp)
            val bp = nRaw - lp

            val tick1 = (bp * 0.75 + sin(2.0 * PI * 1850.0 * t) * 0.30) * exp(-t / 0.0042)
            val brass = sin(2.0 * PI * 920.0 * t) * exp(-t / 0.009) * 0.22
            var tick2 = 0.0
            val t2 = t - 0.019
            if (t2 >= 0.0) {
                tick2 = (bp * 0.55 + sin(2.0 * PI * 1320.0 * t2) * 0.25) * exp(-t2 / 0.0055)
            }
            out[i] = tanh((tick1 + brass + tick2) * 1.25) * 0.86
        }
        return toPcm16(out)
    }

    /** Tight modern mirrorless dual-curtain crisp click (~72 ms). */
    private fun synthMirrorlessCrisp(): ShortArray {
        val n = (SAMPLE_RATE * 0.072).toInt()
        val out = DoubleArray(n)
        var rng = 0x13579BDFL
        fun noise(): Double {
            rng = (rng * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (rng.toDouble() / 0x7FFFFFFFL) - 1.0
        }
        var lp = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val nRaw = noise()
            lp += 0.30 * (nRaw - lp)
            val hp = nRaw - lp

            val c1 = (hp * 0.82 + sin(2.0 * PI * 2400.0 * t) * 0.28 + sin(2.0 * PI * 360.0 * t) * 0.35) *
                exp(-t / 0.0052)
            var c2 = 0.0
            val t2 = t - 0.024
            if (t2 >= 0.0) {
                c2 = (hp * 0.68 + sin(2.0 * PI * 1750.0 * t2) * 0.22 + sin(2.0 * PI * 280.0 * t2) * 0.30) *
                    exp(-t2 / 0.0068)
            }
            out[i] = tanh((c1 + c2) * 1.3) * 0.88
        }
        return toPcm16(out)
    }

    /** Ultra-discreet muted click for street photography (~48 ms). */
    private fun synthStreetSoft(): ShortArray {
        val n = (SAMPLE_RATE * 0.048).toInt()
        val out = DoubleArray(n)
        var rng = 0x2468ACE0L
        fun noise(): Double {
            rng = (rng * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (rng.toDouble() / 0x7FFFFFFFL) - 1.0
        }
        var lp = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val nRaw = noise()
            lp += 0.14 * (nRaw - lp)
            val soft = (lp * 0.90 + sin(2.0 * PI * 680.0 * t) * 0.22) * exp(-t / 0.0065)
            out[i] = tanh(soft * 1.1) * 0.62
        }
        return toPcm16(out)
    }

    /** Retro mechanical shutter + short film advance wind zip (~210 ms). */
    private fun synthFilmRetro(): ShortArray {
        val n = (SAMPLE_RATE * 0.210).toInt()
        val out = DoubleArray(n)
        var rng = 0x9E3779B9L
        fun noise(): Double {
            rng = (rng * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return (rng.toDouble() / 0x7FFFFFFFL) - 1.0
        }
        var lp = 0.0
        for (i in 0 until n) {
            val t = i.toDouble() / SAMPLE_RATE
            val nRaw = noise()
            lp += 0.28 * (nRaw - lp)
            val hp = nRaw - lp

            // Shutter snap
            val snap = (hp * 0.80 + sin(2.0 * PI * 240.0 * t) * 0.45) * exp(-t / 0.0075)

            // Short film advance motor/ratchet from t=0.055s to 0.195s
            var wind = 0.0
            val tw = t - 0.055
            if (tw in 0.0..0.140) {
                val attack = (tw / 0.012).coerceAtMost(1.0)
                val release = ((0.140 - tw) / 0.025).coerceIn(0.0, 1.0)
                val ratchet = 0.55 + 0.45 * sin(2.0 * PI * 82.0 * tw)
                val pitch = 520.0 + 260.0 * (tw / 0.140)
                wind = (sin(2.0 * PI * pitch * tw) * 0.26 + hp * 0.24) * ratchet * attack * release
            }
            out[i] = tanh((snap + wind) * 1.25) * 0.88
        }
        return toPcm16(out)
    }

    private fun toPcm16(samples: DoubleArray): ShortArray {
        val pcm = ShortArray(samples.size)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1.0, 1.0)
            pcm[i] = (clamped * 32767.0).toInt().toShort()
        }
        return pcm
    }

    private fun encodeWav16(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataSize = pcm.size * 2
        val byteRate = sampleRate * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeLe32(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 24) and 0xFF)
        }
        fun writeLe16(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeLe32(36 + dataSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeLe32(16) // PCM chunk size
        writeLe16(1) // PCM format
        writeLe16(1) // mono
        writeLe32(sampleRate)
        writeLe32(byteRate)
        writeLe16(2) // block align
        writeLe16(16) // bits per sample
        writeAscii("data")
        writeLe32(dataSize)
        for (s in pcm) {
            val v = s.toInt()
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
        return out.toByteArray()
    }
}
