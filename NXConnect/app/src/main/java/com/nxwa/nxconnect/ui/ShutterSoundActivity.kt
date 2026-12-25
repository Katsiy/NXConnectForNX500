/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.ui

import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.databinding.ActivityShutterSoundBinding
import com.nxwa.nxconnect.sound.NxSoundRepo
import com.nxwa.nxconnect.sound.PhoneSoundPlayer
import com.nxwa.nxconnect.sound.ShutterSoundPresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Custom Shutter Sound manager (compatible with both Metol and Reframe Companion Pack).
 *
 * Features:
 *  - Built-in synthesized WAV shutter presets with phone preview & one-tap camera push
 *  - Local `.ogg` / `.wav` file picker (<= 512 KB, magic-header validated)
 *  - Camera test-play (`paplay`) & one-tap reset to stock shutter sound
 *  - Audible electronic shutter toggle (`nx-eshutter-sound` + `ADJUSTSHUTTERTYPE`)
 */
class ShutterSoundActivity : AppCompatActivity() {

    private lateinit var b: ActivityShutterSoundBinding
    private lateinit var player: PhoneSoundPlayer

    private var suppressSwitchEvent = false
    private var busy = false
    private var lastState: NxSoundRepo.CameraSoundState? = null
    private val presetButtons = mutableListOf<View>()

    private var pickedName: String? = null
    private var pickedBytes: ByteArray? = null
    private var pickedFormat: NxSoundRepo.SoundFormat? = null

    private val presets = listOf(
        ShutterSoundPresets.Preset("slr_classic", R.string.sound_preset_slr_name, R.string.sound_preset_slr_desc, 105),
        ShutterSoundPresets.Preset("rangefinder", R.string.sound_preset_rf_name, R.string.sound_preset_rf_desc, 60),
        ShutterSoundPresets.Preset("mirrorless_crisp", R.string.sound_preset_ml_name, R.string.sound_preset_ml_desc, 72),
        ShutterSoundPresets.Preset("street_soft", R.string.sound_preset_soft_name, R.string.sound_preset_soft_desc, 48),
        ShutterSoundPresets.Preset("film_retro", R.string.sound_preset_film_name, R.string.sound_preset_film_desc, 210),
    )

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onAudioFilePicked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityShutterSoundBinding.inflate(layoutInflater)
        setContentView(b.root)

        EdgeToEdge.setup(this)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val top = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.statusBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
            ).top
            val bottom = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.navigationBars(),
            ).bottom
            v.setPadding(v.paddingLeft, top, v.paddingRight, bottom)
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
        androidx.core.view.ViewCompat.requestApplyInsets(b.root)
        EdgeToEdge.padBottom(b.scroll, extraDp = 8)

        player = PhoneSoundPlayer(this)

        if (!NxApp.isConnected) {
            toast(getString(R.string.not_connected_camera))
            finish()
            return
        }

        b.toolbar.setNavigationOnClickListener { finish() }
        b.btnTestCamera.setOnClickListener { runCameraTest() }
        b.btnResetStock.setOnClickListener { runResetStock() }
        b.btnPickLocal.setOnClickListener {
            pickAudioLauncher.launch(arrayOf("audio/ogg", "audio/wav", "audio/x-wav", "application/ogg", "audio/*"))
        }
        b.btnPreviewLocal.setOnClickListener {
            val bytes = pickedBytes ?: return@setOnClickListener
            val fmt = pickedFormat ?: return@setOnClickListener
            playPreviewAsync(bytes, fmt.ext)
        }
        b.btnPushLocal.setOnClickListener {
            val bytes = pickedBytes ?: return@setOnClickListener
            val name = pickedName ?: "custom"
            pushSoundBytes(bytes, name)
        }
        b.switchEshutter.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchEvent) toggleEshutter(isChecked)
        }

        buildPresetRows()
        refreshState()
    }

    override fun onStop() {
        player.release()
        super.onStop()
    }

    override fun onDestroy() {
        player.release()
        super.onDestroy()
    }

    private fun playPreviewAsync(bytes: ByteArray, ext: String) {
        player.release()
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    java.io.File(cacheDir, "nx_shutter_preview.$ext").also { it.writeBytes(bytes) }
                }.getOrNull()
            }
            if (file == null) {
                toast(getString(R.string.sound_read_failed_fmt, "cache write failed"))
                return@launch
            }
            player.playFile(file) { err -> toast(err) }
        }
    }

    private fun buildPresetRows() {
        b.presetsContainer.removeAllViews()
        presetButtons.clear()
        presets.forEachIndexed { idx, preset ->
            if (idx > 0) {
                b.presetsContainer.addView(
                    View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(1),
                        ).apply {
                            topMargin = dp(8)
                            bottomMargin = dp(8)
                        }
                        setBackgroundColor(ContextCompat.getColor(this@ShutterSoundActivity, R.color.nx_outline_variant))
                    },
                )
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(
                TextView(this).apply {
                    text = getString(preset.nameResId)
                    setTextColor(ContextCompat.getColor(this@ShutterSoundActivity, R.color.nx_on_surface))
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                },
            )
            textCol.addView(
                TextView(this).apply {
                    text = getString(preset.descResId)
                    setTextColor(ContextCompat.getColor(this@ShutterSoundActivity, R.color.nx_text_note))
                    textSize = 12f
                    setPadding(0, dp(2), dp(8), 0)
                },
            )

            val btnPreview = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.sound_preview_short)
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(34)
                minimumHeight = dp(34)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(10), 0, dp(10), 0)
                cornerRadius = dp(10)
                setOnClickListener {
                    lifecycleScope.launch {
                        val bytes = withContext(Dispatchers.Default) { ShutterSoundPresets.wavBytes(preset.id) }
                        playPreviewAsync(bytes, "wav")
                    }
                }
            }

            val btnApply = MaterialButton(this).apply {
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@ShutterSoundActivity, R.color.nx_primary_container),
                )
                setTextColor(ContextCompat.getColor(this@ShutterSoundActivity, R.color.nx_on_primary_container))
                text = getString(R.string.sound_apply_short)
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(34)
                minimumHeight = dp(34)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(10), 0, dp(10), 0)
                cornerRadius = dp(10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(6) }
                setOnClickListener {
                    lifecycleScope.launch {
                        val bytes = withContext(Dispatchers.Default) { ShutterSoundPresets.wavBytes(preset.id) }
                        pushSoundBytes(bytes, getString(preset.nameResId))
                    }
                }
            }

            presetButtons += btnPreview
            presetButtons += btnApply
            row.addView(textCol)
            row.addView(btnPreview)
            row.addView(btnApply)
            b.presetsContainer.addView(row)
        }
    }

    private fun refreshState() {
        val ip = NxApp.cameraIp ?: return
        setBusy(true)
        lifecycleScope.launch {
            val st = NxSoundRepo.loadState(ip, camera = NxApp.camera)
            setBusy(false)
            renderState(st)
        }
    }

    private fun renderState(st: NxSoundRepo.CameraSoundState) {
        if (st.error != null) {
            b.statusSummary.text = getString(R.string.sound_state_error_fmt, st.error)
            b.statusSummary.setTextColor(ContextCompat.getColor(this, R.color.nx_error))
            return
        }
        lastState = st
        b.statusSummary.setTextColor(ContextCompat.getColor(this, R.color.nx_on_surface))
        val customFormat = st.customFormat
        b.statusSummary.text = if (customFormat != null) {
            val kb = (st.customBytes / 1024L).coerceAtLeast(1L)
            getString(R.string.sound_state_custom_fmt, customFormat.ext.uppercase(), kb)
        } else {
            getString(R.string.sound_state_stock)
        }

        suppressSwitchEvent = true
        b.switchEshutter.isChecked = st.running
        b.switchEshutter.isEnabled = !busy && st.binaryInstalled
        suppressSwitchEvent = false

        b.eshutterSub.text = when {
            !st.binaryInstalled -> getString(R.string.sound_eshutter_not_installed)
            st.running -> getString(R.string.sound_eshutter_running)
            else -> getString(R.string.sound_eshutter_sub)
        }
        b.btnTestCamera.isEnabled = !busy && st.paplayAvailable
        b.btnResetStock.isEnabled = !busy && st.customFormat != null
    }

    private fun onAudioFilePicked(uri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (name, declaredSize) = queryDisplayMeta(uri)
                    if (declaredSize != null && declaredSize > NxSoundRepo.MAX_SOUND_BYTES) {
                        return@runCatching PickResult.TooLarge(declaredSize)
                    }
                    val bytes = contentResolver.openInputStream(uri)?.use { input ->
                        readCapped(input, NxSoundRepo.MAX_SOUND_BYTES + 1)
                    } ?: error("Cannot open selected file")
                    if (bytes.size > NxSoundRepo.MAX_SOUND_BYTES) {
                        PickResult.TooLarge(bytes.size.toLong())
                    } else {
                        PickResult.Ok(name ?: uri.lastPathSegment ?: "shutter", bytes)
                    }
                }
            }
            val picked = result.getOrElse { e ->
                toast(getString(R.string.sound_read_failed_fmt, e.message ?: ""))
                return@launch
            }
            val (name, bytes) = when (picked) {
                is PickResult.TooLarge -> {
                    toast(getString(R.string.sound_too_large_fmt, (picked.bytes / 1024L).toInt()))
                    return@launch
                }
                is PickResult.Ok -> picked.name to picked.bytes
            }
            val fmt = NxSoundRepo.detectFormat(bytes)
            if (fmt == null) {
                toast(getString(R.string.sound_invalid_format))
                return@launch
            }
            pickedName = name
            pickedBytes = bytes
            pickedFormat = fmt
            b.pickedBox.visibility = View.VISIBLE
            b.pickedTitle.text = name
            b.pickedMeta.text = getString(
                R.string.sound_picked_meta_fmt,
                fmt.ext.uppercase(),
                (bytes.size / 1024).coerceAtLeast(1),
            )
        }
    }

    private sealed class PickResult {
        data class Ok(val name: String, val bytes: ByteArray) : PickResult()
        data class TooLarge(val bytes: Long) : PickResult()
    }

    private fun readCapped(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val want = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun pushSoundBytes(bytes: ByteArray, label: String) {
        if (busy) return
        val ip = NxApp.cameraIp ?: return
        setBusy(true)
        lifecycleScope.launch {
            val res = NxSoundRepo.upload(ip, bytes, camera = NxApp.camera)
            setBusy(false)
            if (res.ok) {
                NxApp.log("自定义快门声已下发：$label (${bytes.size} B)")
                toast(getString(R.string.sound_push_success_fmt, label))
                refreshState()
            } else {
                toast(getString(R.string.sound_op_failed_fmt, res.message))
            }
        }
    }

    private fun runCameraTest() {
        if (busy) return
        val ip = NxApp.cameraIp ?: return
        setBusy(true)
        lifecycleScope.launch {
            val res = NxSoundRepo.testOnCamera(ip, camera = NxApp.camera)
            setBusy(false)
            if (res.ok) {
                toast(getString(R.string.sound_test_played))
            } else {
                toast(getString(R.string.sound_op_failed_fmt, res.message))
            }
        }
    }

    private fun runResetStock() {
        if (busy) return
        val ip = NxApp.cameraIp ?: return
        setBusy(true)
        lifecycleScope.launch {
            val res = NxSoundRepo.resetToStock(ip, camera = NxApp.camera)
            setBusy(false)
            if (res.ok) {
                NxApp.log("已恢复原厂快门声")
                toast(getString(R.string.sound_reset_success))
                refreshState()
            } else {
                toast(getString(R.string.sound_op_failed_fmt, res.message))
            }
        }
    }

    private fun toggleEshutter(enabled: Boolean) {
        if (busy) {
            suppressSwitchEvent = true
            b.switchEshutter.isChecked = !enabled
            suppressSwitchEvent = false
            return
        }
        val ip = NxApp.cameraIp ?: return
        setBusy(true)
        lifecycleScope.launch {
            val res = NxSoundRepo.setEshutterEnabled(ip, enabled, camera = NxApp.camera)
            setBusy(false)
            if (res.ok) {
                NxApp.log("有声电子快门已${if (enabled) "开启" else "关闭"}")
                toast(getString(if (enabled) R.string.sound_eshutter_enabled_toast else R.string.sound_eshutter_disabled_toast))
                refreshState()
            } else {
                suppressSwitchEvent = true
                b.switchEshutter.isChecked = !enabled
                suppressSwitchEvent = false
                toast(getString(R.string.sound_op_failed_fmt, res.message))
            }
        }
    }

    private fun queryDisplayMeta(uri: Uri): Pair<String?, Long?> {
        val cols = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return contentResolver.query(uri, cols, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null to null
            val name = if (!c.isNull(0)) c.getString(0) else null
            val size = if (!c.isNull(1)) c.getLong(1) else null
            name to size
        } ?: (null to null)
    }

    private fun setBusy(on: Boolean) {
        busy = on
        b.progress.visibility = if (on) View.VISIBLE else View.GONE
        b.btnTestCamera.isEnabled = !on && (lastState?.paplayAvailable == true)
        b.btnResetStock.isEnabled = !on && (lastState?.customFormat != null)
        b.switchEshutter.isEnabled = !on && (lastState?.binaryInstalled == true)
        b.btnPickLocal.isEnabled = !on
        b.btnPushLocal.isEnabled = !on
        for (v in presetButtons) v.isEnabled = !on
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
