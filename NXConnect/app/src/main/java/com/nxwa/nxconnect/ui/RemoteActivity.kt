/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.databinding.ActivityRemoteBinding
import com.nxwa.nxconnect.lut.NxLutRepo
import com.nxwa.nxconnect.net.CameraProfile
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.remote.KeyMap
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Remote viewfinder, shutter, Bulb exposure, screen mirror (OSD), and camera key controls.
 */
class RemoteActivity : AppCompatActivity() {

    companion object {
        private const val AF_PRESS_WAIT_MS = 450L
        private const val SHUTTER_WAIT_MS = 2500L
        private const val SHOT_COOLDOWN_MS = 1200L

        /** Mild pacing only when sharing bandwidth with OSD mirror; normal live view runs unthrottled (0ms). */
        private const val LIVE_OVERLAY_INTERVAL_MS = 60L
        private const val OSD_IDLE_INTERVAL_MS = 1800L
        private const val OSD_ACTIVE_INTERVAL_MS = 250L
        private const val INPUT_OBSERVE_WINDOW_MS = 2200L
        private const val BACK_KEY = "Escape"
    }

    private lateinit var b: ActivityRemoteBinding

    /** Default to smooth LQ (360×240 native + GPU bilinear upscale) for ultra-fluid viewfinder; one tap toggles HQ. */
    private var lowQuality = true
    private var userStoppedPreview = false

    private enum class PreviewMode { OFF, LIVE, OVERLAY }
    private var previewMode = PreviewMode.OFF
    private var previewGeneration = 0
    private var previewSwitchJob: Job? = null
    private var osdJob: Job? = null
    private var changingPreview = false
    private lateinit var osdView: OsdView
    private val osdWake = Channel<Unit>(Channel.CONFLATED)

    private var liveStatusText = ""
    private var osdStatusText = ""
    private var previewNotice: String? = null
    private var overlayGeometryOk = true
    private var burstUntil = 0L

    @Volatile
    private var shooting = false
    private var silentMode = false
    private var appliedProfile: CameraProfile? = null

    @Volatile
    private var bulbRunning = false
    private var bulbStartedAt = 0L
    private var bulbTicker: Job? = null
    private var bulbLcdOff = true

    @Volatile
    private var cameraLcdOffed = false

    private val keyPanel: View by lazy { findViewById(R.id.keyPanel) }
    private val gridExposure: LinearLayout by lazy { findViewById(R.id.gridExposure) }
    private val gridMode: LinearLayout by lazy { findViewById(R.id.gridMode) }
    private val gridNav: LinearLayout by lazy { findViewById(R.id.gridNav) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityRemoteBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (!NxApp.isConnected) {
            toast(getString(R.string.not_connected_camera))
            finish()
            return
        }

        liveStatusText = getString(R.string.liveview_stopped_hint)
        osdStatusText = getString(R.string.osd_waiting_first_frame)

        b.toolbar.setNavigationOnClickListener { finish() }
        b.btnRemoteLut.visibility = View.GONE
        b.btnRemoteLut.setOnClickListener {
            startActivity(Intent(this, LutActivity::class.java))
        }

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
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences("nx", MODE_PRIVATE)
        bulbLcdOff = prefs.getBoolean("bulb_lcd_off", true)
        lowQuality = prefs.getBoolean("lv_low_quality", true)
        updateBulbLcdButton()

        setupOsdView()

        b.liveView.onViewportChanged = { rect, compatible ->
            overlayGeometryOk = compatible
            osdView.setViewport(rect, compatible)
            renderPreviewStatus()
        }
        b.liveView.onStatus = { text ->
            liveStatusText = text
            renderPreviewStatus()
        }
        b.liveView.onStopped = { reason ->
            liveStatusText = reason
            if (previewMode == PreviewMode.LIVE) previewMode = PreviewMode.OFF
            updatePreviewUi()
            renderPreviewStatus()
        }

        b.btnLive.setOnClickListener { toggleLive() }
        b.btnQuality.setOnClickListener {
            lowQuality = !lowQuality
            prefs.edit().putBoolean("lv_low_quality", lowQuality).apply()
            configureLiveView()
            updatePreviewUi()
        }

        b.btnShutter.setOnClickListener { fireShutter(silent = silentMode) }
        b.btnBulb.setOnClickListener { if (bulbRunning) stopBulb() else startBulb() }
        b.btnBulbLcd.setOnClickListener { toggleBulbLcdOff() }

        b.btnSilentToggle.setOnClickListener {
            silentMode = !silentMode
            styleTogglePill(b.btnSilentToggle, silentMode)
            b.btnSilentToggle.setText(if (silentMode) R.string.silent_short_on else R.string.silent_short_off)
        }
        b.btnPlayback.setOnClickListener { sendKey(getString(R.string.key_toggle_pb), KeyMap.PB) }
        b.btnOsdToggle.setOnClickListener {
            if (!changingPreview) {
                val enable = previewMode != PreviewMode.OVERLAY
                userStoppedPreview = false
                selectPreview(if (enable) PreviewMode.OVERLAY else PreviewMode.LIVE)
            }
        }
        b.btnKeysToggle.setOnClickListener { toggleKeyPanel() }

        buildKeyPanel()
        updatePreviewUi()
        loadStatus()
        probeMetolLut()
        startKeepAlive()
    }

    override fun onResume() {
        super.onResume()
        // Auto-start live view when entering Remote so the user sees the camera feed immediately
        if (previewMode == PreviewMode.OFF && !userStoppedPreview && NxApp.isConnected) {
            selectPreview(PreviewMode.LIVE)
        }
    }

    override fun onPause() {
        super.onPause()
        stopPreviewForLifecycle()
    }

    private fun probeMetolLut() {
        val cam = NxApp.camera
        if (cam != null && cam.daemonCaps.isV2) {
            if (cam.daemonCaps.lut) b.btnRemoteLut.visibility = View.VISIBLE
            return
        }
        val ip = NxApp.cameraIp ?: return
        lifecycleScope.launch {
            if (NxLutRepo.isSupported(ip)) {
                b.btnRemoteLut.visibility = View.VISIBLE
            }
        }
    }

    private fun setupOsdView() {
        val previewContainer = b.liveView.parent as FrameLayout
        osdView = OsdView(this).apply {
            visibility = View.INVISIBLE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        previewContainer.addView(osdView, previewContainer.indexOfChild(b.liveView) + 1)

        // Compact 2×4 D-pad + Menu/Fn/Back navigation strip when OSD mirror is active
        val keys = listOf(
            KeyMap.UP, KeyMap.DOWN, KeyMap.LEFT, KeyMap.RIGHT,
            KeyMap.OK, KeyMap.MENU, KeyMap.FN,
        )
        val defs = keys.map { k -> KeyMap.GROUP_NAV.first { it.keysym == k } } +
            KeyMap.KeyDef(getString(R.string.back), BACK_KEY)
        fillRows(b.osdNavContainer, defs, columns = 4)
    }

    private fun styleTogglePill(btn: MaterialButton, active: Boolean) {
        val bg = ContextCompat.getColor(
            this,
            if (active) R.color.nx_primary_container else R.color.nx_surface_container,
        )
        val fg = ContextCompat.getColor(
            this,
            if (active) R.color.nx_on_primary_container else R.color.nx_on_surface,
        )
        val stroke = ContextCompat.getColor(
            this,
            if (active) R.color.nx_primary else R.color.nx_outline_variant,
        )
        btn.backgroundTintList = ColorStateList.valueOf(bg)
        btn.setTextColor(fg)
        btn.strokeColor = ColorStateList.valueOf(stroke)
    }

    private fun toggleLive() {
        if (previewMode == PreviewMode.OVERLAY && !b.liveView.isRunning) {
            liveStatusText = getString(R.string.liveview_retrying)
            configureLiveView()
            b.liveView.start()
            updatePreviewUi()
            renderPreviewStatus()
            return
        }
        val turningOn = previewMode == PreviewMode.OFF
        userStoppedPreview = !turningOn
        selectPreview(if (turningOn) PreviewMode.LIVE else PreviewMode.OFF)
    }

    private fun configureLiveView() {
        val overlay = previewMode == PreviewMode.OVERLAY
        b.liveView.lowQuality = overlay || lowQuality
        b.liveView.minFrameIntervalMs = if (overlay) LIVE_OVERLAY_INTERVAL_MS else 0L
        applyCameraProfile()
    }

    private fun applyCameraProfile() {
        val profile = NxApp.camera?.profile ?: CameraProfile.UNKNOWN
        b.liveView.osdFrameW = profile.osdFrameW
        b.liveView.osdFrameH = profile.osdFrameH
        if (appliedProfile == profile) return
        appliedProfile = profile
        buildKeyPanel()
    }

    private fun updatePreviewUi() {
        if (!::osdView.isInitialized) return
        val overlay = previewMode == PreviewMode.OVERLAY
        osdView.visibility = if (overlay) View.VISIBLE else View.INVISIBLE
        b.osdNavContainer.visibility = if (overlay) View.VISIBLE else View.GONE
        b.btnOsdToggle.isEnabled = !changingPreview
        styleTogglePill(b.btnOsdToggle, overlay)
        b.btnOsdToggle.setText(if (overlay) R.string.osd_short_on else R.string.osd_short_off)

        b.btnLive.isEnabled = !changingPreview
        b.btnQuality.isEnabled = !changingPreview && !overlay
        b.btnQuality.setText(if (overlay || lowQuality) R.string.quality_lq else R.string.quality_hq)
        b.btnLive.setText(
            if (previewMode != PreviewMode.OFF && b.liveView.isRunning) {
                R.string.liveview_stop
            } else {
                R.string.liveview_start
            },
        )
        if (overlay && !b.liveView.isRunning && !changingPreview) {
            b.btnLive.setText(R.string.liveview_retry)
        }
    }

    private fun renderPreviewStatus() {
        if (!::osdView.isInitialized) return
        b.liveStatus.text = when {
            previewMode == PreviewMode.OVERLAY && !overlayGeometryOk ->
                "$liveStatusText · ${getString(R.string.osd_aspect_unsupported)}"
            previewMode == PreviewMode.OVERLAY -> "$liveStatusText · $osdStatusText"
            previewNotice != null -> previewNotice
            else -> liveStatusText
        }
    }

    private fun selectPreview(target: PreviewMode) {
        val generation = ++previewGeneration
        previewSwitchJob?.cancel()
        val previousOsd = osdJob
        previousOsd?.cancel()
        previewMode = target
        previewNotice = null
        changingPreview = true
        burstUntil = 0L
        while (osdWake.tryReceive().isSuccess) Unit
        configureLiveView()
        if (target == PreviewMode.OFF) b.liveView.stop()
        updatePreviewUi()

        previewSwitchJob = lifecycleScope.launch {
            try {
                if (target == PreviewMode.OFF) b.liveView.stopAndJoin()
                previousOsd?.join()
                coroutineContext.ensureActive()
                if (generation != previewGeneration) return@launch
                if (osdJob === previousOsd) osdJob = null
                if (target != PreviewMode.OFF) {
                    if (!b.liveView.isRunning) liveStatusText = getString(R.string.liveview_starting)
                    b.liveView.start()
                }
                when (target) {
                    PreviewMode.OVERLAY -> {
                        val cam = NxApp.camera ?: error(getString(R.string.not_connected_camera))
                        osdView.reset()
                        osdStatusText = getString(R.string.osd_waiting_first_frame)
                        startOsdLoop(cam, generation)
                    }
                    PreviewMode.LIVE -> Unit
                    PreviewMode.OFF -> liveStatusText = getString(R.string.liveview_stopped_hint)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (generation == previewGeneration) failOsd(t)
            } finally {
                if (generation == previewGeneration) {
                    changingPreview = false
                    updatePreviewUi()
                    renderPreviewStatus()
                }
            }
        }
    }

    private fun startOsdLoop(cam: NxCamera, generation: Int) {
        osdJob = lifecycleScope.launch {
            var failures = 0
            try {
                while (isActive && generation == previewGeneration) {
                    check(NxApp.camera === cam) { "Camera connection changed" }
                    val started = SystemClock.elapsedRealtime()
                    val hashs = osdView.hashsParam()
                    val raw = try {
                        withContext(Dispatchers.IO) { cam.osd(hashs) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        failures++
                        if (failures >= 6) throw e
                        osdStatusText = getString(R.string.osd_retrying_fmt, "$failures/6")
                        renderPreviewStatus()
                        delay(400L)
                        continue
                    }
                    coroutineContext.ensureActive()
                    if (generation != previewGeneration) return@launch
                    val requestMs = SystemClock.elapsedRealtime() - started
                    failures = 0
                    if (raw.isEmpty()) {
                        osdStatusText = getString(R.string.osd_unavailable)
                        renderPreviewStatus()
                        waitForOsdPoll(started, unavailable = true)
                        continue
                    }
                    val prepared = withContext(Dispatchers.Default) {
                        OsdView.prepareFrame(OsdView.parseResponse(raw))
                    }
                    osdView.submitPrepared(prepared)
                    osdStatusText = getString(R.string.osd_synced_fmt, requestMs)
                    renderPreviewStatus()
                    waitForOsdPoll(started)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (generation == previewGeneration) failOsd(t)
            }
        }
    }

    private suspend fun waitForOsdPoll(started: Long, unavailable: Boolean = false) {
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val interval = if (!unavailable && now < burstUntil) {
                OSD_ACTIVE_INTERVAL_MS
            } else {
                OSD_IDLE_INTERVAL_MS
            }
            val wait = interval - (now - started)
            if (wait <= 0L) return
            withTimeoutOrNull(wait) { osdWake.receive() }
        }
    }

    private fun failOsd(t: Throwable) {
        NxApp.log("OSD 已停止：${t.javaClass.simpleName}: ${t.message}")
        previewMode = if (b.liveView.isRunning) PreviewMode.LIVE else PreviewMode.OFF
        val notice = getString(R.string.osd_stopped_fmt, t.message ?: t.javaClass.simpleName)
        previewNotice = notice
        configureLiveView()
        updatePreviewUi()
        renderPreviewStatus()
        toast(notice)
    }

    private fun stopPreviewForLifecycle() {
        ++previewGeneration
        previewSwitchJob?.cancel()
        osdJob?.cancel()
        b.liveView.stop()
        previewMode = PreviewMode.OFF
        changingPreview = false
        previewNotice = null
        updatePreviewUi()
        liveStatusText = getString(R.string.liveview_stopped_hint)
        renderPreviewStatus()
    }

    private fun pokeOsdBurst() {
        if (previewMode == PreviewMode.OVERLAY) {
            burstUntil = SystemClock.elapsedRealtime() + INPUT_OBSERVE_WINDOW_MS
            osdWake.trySend(Unit)
        }
    }

    // ---- Shutter & Keys ----

    private fun fireShutter(silent: Boolean, skipAf: Boolean = false) {
        if (shooting) return
        shooting = true
        lifecycleScope.launch {
            val cam = NxApp.camera ?: run { shooting = false; return@launch }
            try {
                runCatching { withContext(Dispatchers.IO) { cam.shutter(silent = silent) } }
                withContext(Dispatchers.IO) {
                    if (!skipAf) {
                        cam.keyDown(KeyMap.S1)
                        delay(AF_PRESS_WAIT_MS)
                    }
                    cam.sendKey(KeyMap.S2)
                    delay(SHUTTER_WAIT_MS)
                    if (!skipAf) cam.keyUp(KeyMap.S1)
                }
                toast(getString(if (silent) R.string.shutter_captured_silent else R.string.shutter_captured))
            } catch (e: Exception) {
                toast(getString(R.string.shutter_failed_fmt, e.message ?: ""))
            } finally {
                delay(SHOT_COOLDOWN_MS)
                shooting = false
            }
        }
    }

    private fun sendKey(label: String, keysym: String) {
        lifecycleScope.launch {
            val cam = NxApp.camera ?: return@launch
            pokeOsdBurst()
            try {
                withContext(Dispatchers.IO) { cam.sendKey(keysym) }
                pokeOsdBurst()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(getString(R.string.key_failed_fmt, e.message ?: ""))
            }
        }
    }

    private fun toggleKeyPanel() {
        val show = keyPanel.visibility != View.VISIBLE
        keyPanel.visibility = if (show) View.VISIBLE else View.GONE
        styleTogglePill(b.btnKeysToggle, show)
    }

    private fun buildKeyPanel() {
        val groups = KeyMap.groupsFor(NxApp.camera?.profile ?: CameraProfile.UNKNOWN)
        fillRows(gridExposure, groups.exposure, columns = 4)
        fillRows(gridMode, groups.mode, columns = 4)
        fillRows(gridNav, groups.nav, columns = 4)
    }

    private fun fillRows(container: LinearLayout, defs: List<KeyMap.KeyDef>, columns: Int) {
        container.removeAllViews()
        if (columns <= 0) return
        val gap = dp(3)

        defs.chunked(columns).forEach { rowDefs ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            rowDefs.forEach { def ->
                val btn = buildKeyButton(def)
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(gap, gap, gap, gap)
                btn.layoutParams = lp
                row.addView(btn)
            }
            repeat(columns - rowDefs.size) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
            }
            container.addView(row)
        }
    }

    private fun buildKeyButton(def: KeyMap.KeyDef): MaterialButton {
        val isHold = def.hold
        val label = UiLabels.keyLabel(this, def)
        val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            insetTop = 0
            insetBottom = 0
            minimumWidth = 0
            minWidth = 0
            minHeight = dp(40)
            minimumHeight = dp(40)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
            cornerRadius = dp(10)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(
                    this@RemoteActivity,
                    if (isHold) R.color.nx_primary else R.color.nx_outline_variant,
                ),
            )
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this@RemoteActivity, R.color.nx_surface_container_high),
            )
            setTextColor(
                ContextCompat.getColor(
                    this@RemoteActivity,
                    if (isHold) R.color.nx_primary else R.color.nx_on_surface,
                ),
            )
        }

        if (def.hold) {
            btn.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        holdKey(def, down = true)
                        v.isPressed = true
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        holdKey(def, down = false)
                        v.isPressed = false
                        true
                    }
                    else -> false
                }
            }
        } else {
            btn.setOnClickListener { sendKey(label, def.keysym) }
        }
        return btn
    }

    private fun holdKey(def: KeyMap.KeyDef, down: Boolean) {
        val label = UiLabels.keyLabel(this, def)
        lifecycleScope.launch {
            val cam = NxApp.camera ?: return@launch
            pokeOsdBurst()
            try {
                withContext(Dispatchers.IO) {
                    if (down) cam.keyDown(def.keysym) else cam.keyUp(def.keysym)
                }
                pokeOsdBurst()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!down) toast(getString(R.string.key_release_stuck_fmt, label))
            }
        }
    }

    // ---- Bulb Mode ----

    private fun startBulb() {
        if (bulbRunning || shooting) return
        bulbRunning = true
        bulbStartedAt = System.currentTimeMillis()
        b.btnShutter.isEnabled = false
        b.bulbBar.visibility = View.VISIBLE
        b.btnBulb.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.nx_error_container),
        )
        b.btnBulb.setTextColor(ContextCompat.getColor(this, R.color.nx_on_error_container))

        lifecycleScope.launch {
            val cam = NxApp.camera ?: run { endBulbUi(); return@launch }
            try {
                withContext(Dispatchers.IO) {
                    cam.keyDown(KeyMap.S1)
                    delay(AF_PRESS_WAIT_MS)
                    cam.keyDown(KeyMap.S2)
                }
                startBulbTicker()
                if (bulbLcdOff) {
                    runCatching {
                        withContext(Dispatchers.IO) { cam.lcd(on = false) }
                        cameraLcdOffed = true
                    }
                }
            } catch (e: Exception) {
                toast(getString(R.string.bulb_failed, e.message ?: getString(R.string.unknown)))
                runCatching {
                    withContext(Dispatchers.IO) {
                        cam.keyUp(KeyMap.S2)
                        cam.keyUp(KeyMap.S1)
                    }
                }
                endBulbUi()
            }
        }
    }

    private fun stopBulb() {
        if (!bulbRunning) return
        bulbRunning = false
        val elapsed = System.currentTimeMillis() - bulbStartedAt
        lifecycleScope.launch {
            val cam = NxApp.camera
            try {
                if (cam != null) {
                    withContext(Dispatchers.IO) {
                        cam.keyUp(KeyMap.S2)
                        delay(120)
                        cam.keyUp(KeyMap.S1)
                    }
                }
                toast(getString(R.string.bulb_done, formatDuration(elapsed)))
            } catch (e: Exception) {
                toast(getString(R.string.bulb_stop_error_fmt, e.message ?: ""))
            } finally {
                restoreCameraLcd()
                endBulbUi()
            }
        }
    }

    private fun restoreCameraLcd() {
        if (!cameraLcdOffed) return
        val cam = NxApp.camera ?: run { cameraLcdOffed = false; return }
        cameraLcdOffed = false
        runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) { cam.lcd(on = true) }
        }
    }

    private fun toggleBulbLcdOff() {
        bulbLcdOff = !bulbLcdOff
        getSharedPreferences("nx", MODE_PRIVATE).edit()
            .putBoolean("bulb_lcd_off", bulbLcdOff).apply()
        updateBulbLcdButton()
    }

    private fun updateBulbLcdButton() {
        b.btnBulbLcd.setText(if (bulbLcdOff) R.string.bulb_lcd_off_on else R.string.bulb_lcd_off_off)
    }

    private fun startBulbTicker() {
        bulbTicker?.cancel()
        bulbTicker = lifecycleScope.launch {
            while (isActive && bulbRunning) {
                val elapsed = System.currentTimeMillis() - bulbStartedAt
                val dur = formatDuration(elapsed)
                b.btnBulb.text = getString(R.string.bulb_stop_short, dur)
                b.bulbInfo.text = getString(R.string.bulb_running, dur)
                delay(100)
            }
        }
    }

    private fun endBulbUi() {
        bulbRunning = false
        bulbTicker?.cancel()
        bulbTicker = null
        b.btnShutter.isEnabled = true
        b.bulbBar.visibility = View.GONE
        b.btnBulb.setText(R.string.bulb_short)
        b.btnBulb.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.nx_secondary_container),
        )
        b.btnBulb.setTextColor(ContextCompat.getColor(this, R.color.nx_on_secondary_container))
    }

    private fun formatDuration(ms: Long): String {
        val sec = ms / 1000.0
        return if (sec < 60) "%.1fs".format(sec) else "%dm%02ds".format((sec / 60).toInt(), (sec % 60).toInt())
    }

    override fun onDestroy() {
        stopPreviewForLifecycle()
        if (bulbRunning) {
            bulbRunning = false
            bulbTicker?.cancel()
            val cam = NxApp.camera
            if (cam != null) {
                runCatching {
                    kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                        runCatching { cam.keyUp(KeyMap.S2) }
                        runCatching { cam.keyUp(KeyMap.S1) }
                    }
                }
            }
        }
        restoreCameraLcd()
        super.onDestroy()
    }

    private fun loadStatus() {
        lifecycleScope.launch {
            val cam = NxApp.camera ?: return@launch
            try {
                val s = withContext(Dispatchers.IO) { cam.status() }
                val parts = buildList {
                    s.batteryPercent?.let { add(getString(R.string.remote_subtitle_battery_fmt, "$it%")) }
                    s.charging?.let { if (it) add(getString(R.string.remote_subtitle_charging)) }
                    s.mode?.takeIf { it != "UNKNOWN" }?.let { add(it) }
                    s.drive?.takeIf { it != "UNKNOWN" }?.let { add(it) }
                }
                if (parts.isNotEmpty()) b.toolbar.subtitle = parts.joinToString(" · ")
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    private fun startKeepAlive() {
        lifecycleScope.launch {
            while (isActive) {
                delay(30_000)
                val cam = NxApp.camera ?: continue
                runCatching { withContext(Dispatchers.IO) { cam.keepAlive() } }
            }
        }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
