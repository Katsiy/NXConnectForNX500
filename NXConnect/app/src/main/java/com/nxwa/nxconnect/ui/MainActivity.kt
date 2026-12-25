/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nxwa.nxconnect.BuildConfig
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.data.CameraOverview
import com.nxwa.nxconnect.databinding.ActivityMainBinding
import com.nxwa.nxconnect.lut.NxLutRepo
import com.nxwa.nxconnect.net.AutoTransferMode
import com.nxwa.nxconnect.net.CameraDiscovery
import com.nxwa.nxconnect.net.CameraMode
import com.nxwa.nxconnect.net.FirmwareProfile
import com.nxwa.nxconnect.net.NetworkBinder
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxCapdtmReader
import com.nxwa.nxconnect.net.NxDaemonUpdater
import com.nxwa.nxconnect.net.NxShell
import com.nxwa.nxconnect.remote.KeyMap
import com.nxwa.nxconnect.transfer.AutoTransferService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private companion object {
        const val STATE_TAB = "nx_active_tab"
    }

    private lateinit var b: ActivityMainBinding
    private var capdtmReader: NxCapdtmReader? = null
    private var capdtmRowsShown = false
    private var updatingThemeToggle = false
    private var updatingTetherMode = false
    private var activeTabId: Int = R.id.nav_connect
    private var foldersLoadedForIp: String? = null
    private var selectedTetherMode: AutoTransferMode = AutoTransferMode.JPG_ONLY

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.helpText.text = getString(R.string.help_text)
        b.versionLine.text = "v${BuildConfig.VERSION_NAME}"
        b.deviceLine.text = getString(
            R.string.local_ip_label,
            NetworkBinder.localIpv4(this) ?: getString(R.string.local_ip_unavailable),
        )

        EdgeToEdge.setup(this)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val top = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            ).top
            val bottom = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars(),
            ).bottom
            b.tabContainer.setPadding(0, top, 0, 0)
            b.bottomNav.setPadding(0, 0, 0, bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(b.root)

        // Style BottomNavigationView active pill indicator cleanly
        b.bottomNav.itemActiveIndicatorColor = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.nx_primary_container),
        )

        val prefs = getSharedPreferences("nx", MODE_PRIVATE)
        prefs.getString("last_ip", null)?.let { b.ipInput.setText(it) }
        val savedDaemonPort = prefs.getInt("daemon_port", NxCamera.PORT)
        val savedCgiPort = prefs.getInt("cgi_port", NxCamera.CGI_PORT)
        b.portInput.setText(savedDaemonPort.toString())
        b.cgiPortInput.setText(savedCgiPort.toString())
        setAdvancedPortsVisible(savedDaemonPort != NxCamera.PORT || savedCgiPort != NxCamera.CGI_PORT)
        selectedTetherMode = AutoTransferMode.fromPref(prefs.getString("auto_transfer_mode", null))

        // Restore active tab across Day/Night recreate
        activeTabId = savedInstanceState?.getInt(STATE_TAB, R.id.nav_connect) ?: R.id.nav_connect
        b.bottomNav.selectedItemId = activeTabId
        showTab(activeTabId)

        b.bottomNav.setOnItemSelectedListener { item ->
            activeTabId = item.itemId
            showTab(item.itemId)
            true
        }

        // ---- Connect tab wiring ----
        b.ipInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                connect(b.ipInput.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }
        b.btnAdvancedPorts.setOnClickListener {
            setAdvancedPortsVisible(b.advancedPortRow.visibility != View.VISIBLE)
        }
        b.helpHeader.setOnClickListener {
            setHelpExpanded(b.helpText.visibility != View.VISIBLE)
        }
        b.btnDetect.setOnClickListener { detect() }
        b.btnConnect.setOnClickListener { connect(b.ipInput.text?.toString().orEmpty()) }
        b.btnDisconnect.setOnClickListener {
            AutoTransferService.stop(this)
            NxApp.disconnect()
            foldersLoadedForIp = null
            refreshConnectedUi()
            toast(getString(R.string.status_disconnected))
        }
        b.btnSyncTime.setOnClickListener { syncCameraTime(manual = true) }
        b.btnUpgradeDaemon.setOnClickListener { confirmUpgradeDaemon() }
        b.btnRestoreDaemon.setOnClickListener { confirmRestoreDaemon() }
        b.btnReframeGuide.setOnClickListener { showReframeCompanionDialog() }

        // ---- Gallery tab wiring ----
        b.btnGalleryGoConnect.setOnClickListener { selectTab(R.id.nav_connect) }
        b.btnOpenFullGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }
        b.btnGalleryRefresh.setOnClickListener { loadInlineFolders(force = true) }

        // ---- Live View tab wiring ----
        b.btnLiveGoConnect.setOnClickListener { selectTab(R.id.nav_connect) }
        b.btnOpenRemote.setOnClickListener {
            startActivity(Intent(this, RemoteActivity::class.java))
        }
        b.btnQuickAf.setOnClickListener {
            val cam = NxApp.camera ?: return@setOnClickListener
            lifecycleScope.launch {
                runCatching { cam.sendKey(KeyMap.S1) }
                    .onFailure { toast(it.message ?: "AF failed") }
            }
        }
        b.btnQuickShutter.setOnClickListener {
            val cam = NxApp.camera ?: return@setOnClickListener
            lifecycleScope.launch {
                runCatching { cam.shutter(silent = false) }
                    .onFailure { toast(it.message ?: "Shutter failed") }
            }
        }
        b.btnQuickSilent.setOnClickListener {
            val cam = NxApp.camera ?: return@setOnClickListener
            lifecycleScope.launch {
                runCatching { cam.shutter(silent = true) }
                    .onFailure { toast(it.message ?: "Shutter failed") }
            }
        }

        // ---- Tether tab wiring ----
        b.btnTetherGoConnect.setOnClickListener { selectTab(R.id.nav_connect) }
        syncTetherModeToggle(selectedTetherMode)
        b.tetherModeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingTetherMode) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnTetherBoth -> AutoTransferMode.JPG_AND_RAW
                R.id.btnTetherPreview -> AutoTransferMode.PREVIEW_ONLY
                else -> AutoTransferMode.JPG_ONLY
            }
            selectedTetherMode = mode
            prefs.edit().putString("auto_transfer_mode", mode.prefValue).apply()
            if (AutoTransferService.state.value.running) {
                AutoTransferService.start(this, mode)
                toast(getString(R.string.auto_transfer_started_fmt, autoTransferModeLabel(mode)))
            }
        }
        b.btnTetherToggle.setOnClickListener {
            val running = AutoTransferService.state.value.running
            if (running) {
                AutoTransferService.stop(this)
                toast(getString(R.string.auto_transfer_stopped))
            } else {
                AutoTransferService.start(this, selectedTetherMode)
                toast(getString(R.string.auto_transfer_started_fmt, autoTransferModeLabel(selectedTetherMode)))
            }
        }

        // ---- Tools tab wiring ----
        b.btnLut.setOnClickListener {
            if (!NxApp.isConnected) {
                toast(getString(R.string.tab_tools_lut_offline))
                return@setOnClickListener
            }
            startActivity(Intent(this, LutActivity::class.java))
        }
        b.btnShutterSound.setOnClickListener {
            if (!NxApp.isConnected) {
                toast(getString(R.string.tab_connect_required))
                return@setOnClickListener
            }
            startActivity(Intent(this, ShutterSoundActivity::class.java))
        }
        b.btnStack.setOnClickListener {
            startActivity(Intent(this, StackActivity::class.java))
        }

        // Appearance segmented control (dismiss-safe / post to avoid recreate flicker)
        syncThemeToggle()
        b.themeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingThemeToggle) return@addOnButtonCheckedListener
            val chosen = when (checkedId) {
                R.id.btnThemeLight -> ThemePrefs.Mode.LIGHT
                R.id.btnThemeDark -> ThemePrefs.Mode.DARK
                else -> ThemePrefs.Mode.SYSTEM
            }
            if (ThemePrefs.get(this) != chosen) {
                b.root.post { ThemePrefs.set(this, chosen) }
            }
        }

        NxApp.cameraIp?.let {
            b.ipInput.setText(it)
            refreshConnectedUi()
        } ?: refreshConnectedUi()

        lifecycleScope.launch {
            AutoTransferService.state.collect { renderTetherTab(it) }
        }

        askNotificationPermission()
        showCrashReportIfAny()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_TAB, activeTabId)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        syncThemeToggle()
        refreshConnectedUi()
    }

    private fun selectTab(tabId: Int) {
        activeTabId = tabId
        if (b.bottomNav.selectedItemId != tabId) {
            b.bottomNav.selectedItemId = tabId
        }
        showTab(tabId)
    }

    private fun showTab(tabId: Int) {
        b.pageConnect.visibility = if (tabId == R.id.nav_connect) View.VISIBLE else View.GONE
        b.pageGallery.visibility = if (tabId == R.id.nav_gallery) View.VISIBLE else View.GONE
        b.pageLive.visibility = if (tabId == R.id.nav_live) View.VISIBLE else View.GONE
        b.pageTether.visibility = if (tabId == R.id.nav_tether) View.VISIBLE else View.GONE
        b.pageTools.visibility = if (tabId == R.id.nav_tools) View.VISIBLE else View.GONE

        if (tabId == R.id.nav_gallery && NxApp.isConnected) {
            loadInlineFolders(force = false)
        }
    }

    private fun showCrashReportIfAny() {
        val report = com.nxwa.nxconnect.CrashLog.readLast(this) ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.crash_dialog_title)
            .setMessage(
                getString(R.string.crash_dialog_intro) +
                    report.take(3000) +
                    if (report.length > 3000) getString(R.string.crash_dialog_truncated) else "",
            )
            .setPositiveButton(R.string.crash_dialog_ok) { _, _ -> com.nxwa.nxconnect.CrashLog.clear(this) }
            .setNeutralButton(R.string.crash_dialog_keep) { _, _ -> }
            .show()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setBusy(busy: Boolean, text: String? = null) {
        b.progress.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnConnect.isEnabled = !busy
        b.btnDetect.isEnabled = !busy
        text?.let { b.statusLine.text = it }
    }

    private fun status(text: String, colorRes: Int = R.color.nx_text_dim) {
        b.statusLine.text = text
        b.statusLine.setTextColor(
            ContextCompat.getColor(
                this,
                if (colorRes == R.color.nx_text_dim) R.color.nx_on_surface else colorRes,
            ),
        )
        val dotColor = when (colorRes) {
            R.color.nx_ok -> R.color.nx_ok
            R.color.nx_warn -> R.color.nx_warn
            R.color.nx_err -> R.color.nx_error
            else -> R.color.nx_outline
        }
        TintUtil.tintBackground(b.statusDot.background, dotColor, context = this)?.let { b.statusDot.background = it }
    }

    private fun syncThemeToggle() {
        updatingThemeToggle = true
        val targetId = when (ThemePrefs.get(this)) {
            ThemePrefs.Mode.LIGHT -> R.id.btnThemeLight
            ThemePrefs.Mode.DARK -> R.id.btnThemeDark
            ThemePrefs.Mode.SYSTEM -> R.id.btnThemeSystem
        }
        if (b.themeToggleGroup.checkedButtonId != targetId) {
            b.themeToggleGroup.check(targetId)
        }
        updatingThemeToggle = false
    }

    private fun syncTetherModeToggle(mode: AutoTransferMode) {
        updatingTetherMode = true
        val targetId = when (mode) {
            AutoTransferMode.JPG_AND_RAW -> R.id.btnTetherBoth
            AutoTransferMode.PREVIEW_ONLY -> R.id.btnTetherPreview
            AutoTransferMode.JPG_ONLY -> R.id.btnTetherJpg
        }
        if (b.tetherModeGroup.checkedButtonId != targetId) {
            b.tetherModeGroup.check(targetId)
        }
        updatingTetherMode = false
    }

    private fun showReframeCompanionDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.reframe_companion_dialog_title)
            .setMessage(R.string.reframe_companion_dialog_msg)
            .setPositiveButton(R.string.crash_dialog_ok, null)
            .show()
    }

    private fun firmwareProfileLabel(profile: FirmwareProfile): String? = when (profile) {
        FirmwareProfile.PURE_REFRAME -> getString(R.string.env_pure_reframe)
        FirmwareProfile.REFRAME_COMPANION -> getString(R.string.env_reframe_companion)
        FirmwareProfile.PURE_METOL -> getString(R.string.env_pure_metol)
        FirmwareProfile.REFRAME_METOL -> getString(R.string.env_reframe_metol)
        FirmwareProfile.UNKNOWN -> null
    }

    private fun refreshConnectedUi() {
        val connected = NxApp.isConnected
        b.infoCard.visibility = if (connected) View.VISIBLE else View.GONE
        b.btnDisconnect.visibility = if (connected) View.VISIBLE else View.GONE
        setHelpExpanded(!connected)

        // Gallery tab state
        b.galleryEmptyCard.visibility = if (connected) View.GONE else View.VISIBLE
        b.galleryConnectedContent.visibility = if (connected) View.VISIBLE else View.GONE
        b.btnGalleryRefresh.visibility = if (connected) View.VISIBLE else View.GONE

        if (connected) {
            val cam = NxApp.camera
            val profile = cam?.firmwareProfile ?: FirmwareProfile.UNKNOWN
            val remoteOk = profile.supportsRemote

            b.btnSyncTime.visibility = if (remoteOk) View.VISIBLE else View.GONE
            b.reframeBanner.visibility = if (profile.isReframeOnly) View.VISIBLE else View.GONE
            b.lutConflictBanner.visibility = if (profile.hasLutConflictWarning) View.VISIBLE else View.GONE

            // Live View tab state
            b.liveEmptyCard.visibility = if (remoteOk) View.GONE else View.VISIBLE
            b.liveConnectedContent.visibility = if (remoteOk) View.VISIBLE else View.GONE
            if (!remoteOk) {
                b.liveEmptyText.setText(R.string.tab_live_reframe_note)
                b.btnLiveGoConnect.visibility = View.GONE
            } else {
                val p = cam?.profile
                b.liveCameraLabel.text = p?.displayName ?: getString(R.string.remote_control)
                val feats = cam?.daemonCaps?.shortFeatureList()?.joinToString(" · ").orEmpty()
                val res = if (p != null) "${p.osdFrameW}×${p.osdFrameH}" else "720×480"
                b.liveCapsLabel.text = if (feats.isNotEmpty()) "$res · $feats" else res
            }

            // Tools tab state
            b.btnShutterSound.visibility = if (remoteOk) View.VISIBLE else View.GONE
            b.lutTileSub.setText(R.string.tile_lut_sub)

            val statusText = if (profile.isReframeOnly) {
                getString(R.string.status_connected_reframe_fmt, NxApp.cameraIp ?: "")
            } else {
                getString(R.string.status_connected_ip, NxApp.cameraIp ?: "")
            }
            status(statusText, R.color.nx_ok)
            loadOverview(autoSyncTime = remoteOk)
            probeMetolLutSupport()
            probeDaemonUpgradeStatus()
            renderTetherTab(AutoTransferService.state.value)
            if (activeTabId == R.id.nav_gallery) {
                loadInlineFolders(force = false)
            }
        } else {
            status(getString(R.string.status_not_connected))
            b.infoTable.removeAllViews()
            b.daemonActionRow.visibility = View.GONE
            b.reframeBanner.visibility = View.GONE
            b.lutConflictBanner.visibility = View.GONE

            // Live View tab disconnected
            b.liveEmptyCard.visibility = View.VISIBLE
            b.liveConnectedContent.visibility = View.GONE
            b.liveEmptyText.setText(R.string.tab_connect_required)
            b.btnLiveGoConnect.visibility = View.VISIBLE

            // Tools tab disconnected
            b.btnLut.visibility = View.VISIBLE
            b.lutTileSub.setText(R.string.tab_tools_lut_offline)
            b.btnShutterSound.visibility = View.GONE

            // Tether tab disconnected
            renderTetherTab(AutoTransferService.state.value)
        }
    }

    private fun loadInlineFolders(force: Boolean) {
        val cam = NxApp.camera ?: return
        val ip = NxApp.cameraIp ?: return
        if (!force && foldersLoadedForIp == ip && b.galleryFoldersList.childCount > 0) return

        b.galleryFoldersProgress.visibility = View.VISIBLE
        b.galleryFoldersStatus.visibility = View.GONE
        lifecycleScope.launch {
            try {
                val folders = withContext(Dispatchers.IO) { cam.listFolders() }
                if (NxApp.camera !== cam) return@launch
                foldersLoadedForIp = ip
                b.galleryFoldersList.removeAllViews()
                if (folders.isEmpty()) {
                    b.galleryFoldersStatus.text = getString(R.string.no_dcim_folders)
                    b.galleryFoldersStatus.visibility = View.VISIBLE
                    return@launch
                }
                for (name in folders.reversed()) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(16), dp(14), dp(14), dp(14))
                        isClickable = true
                        isFocusable = true
                        val outValue = android.util.TypedValue()
                        theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                        setBackgroundResource(outValue.resourceId)
                        setOnClickListener {
                            startActivity(
                                Intent(this@MainActivity, GalleryActivity::class.java)
                                    .putExtra(GalleryActivity.EXTRA_FOLDER, name),
                            )
                        }
                    }
                    val icon = ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_photo_library)
                        setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.nx_primary))
                        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                    }
                    val title = TextView(this@MainActivity).apply {
                        text = name
                        textSize = 15f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nx_on_surface))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(12)
                        }
                    }
                    val chev = ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_chevron_right)
                        setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.nx_text_note))
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    }
                    row.addView(icon)
                    row.addView(title)
                    row.addView(chev)
                    b.galleryFoldersList.addView(row)
                }
            } catch (e: Exception) {
                b.galleryFoldersStatus.text = getString(R.string.load_folders_failed_fmt, e.message ?: "")
                b.galleryFoldersStatus.visibility = View.VISIBLE
            } finally {
                b.galleryFoldersProgress.visibility = View.GONE
            }
        }
    }

    private fun autoTransferModeLabel(mode: AutoTransferMode): String = when (mode) {
        AutoTransferMode.JPG_ONLY -> getString(R.string.auto_transfer_mode_jpg)
        AutoTransferMode.JPG_AND_RAW -> getString(R.string.auto_transfer_mode_jpg_raw)
        AutoTransferMode.PREVIEW_ONLY -> getString(R.string.auto_transfer_mode_preview)
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> "%.1f MB/s".format(bytesPerSec / 1024.0 / 1024.0)
        bytesPerSec >= 1024L -> "%d KB/s".format(bytesPerSec / 1024L)
        else -> "%d B/s".format(bytesPerSec.coerceAtLeast(0L))
    }

    private fun renderTetherTab(st: AutoTransferService.State) {
        val connected = NxApp.isConnected
        val supported = connected && NxApp.camera?.daemonCaps?.fsEvents == true

        b.tetherEmptyCard.visibility = if (supported) View.GONE else View.VISIBLE
        b.tetherConnectedContent.visibility = if (supported) View.VISIBLE else View.GONE
        if (!supported) {
            b.tetherEmptyText.setText(
                if (connected) R.string.tab_tether_unsupported else R.string.tab_connect_required,
            )
            b.btnTetherGoConnect.visibility = if (connected) View.GONE else View.VISIBLE
            return
        }

        val dotColor = when {
            st.running && st.connected -> R.color.nx_ok
            st.running -> R.color.nx_warn
            else -> R.color.nx_outline
        }
        TintUtil.tintBackground(b.tetherStatusDot.background, dotColor, context = this)?.let {
            b.tetherStatusDot.background = it
        }
        b.tetherBadge.visibility = if (st.running) View.VISIBLE else View.GONE
        b.btnTetherToggle.setText(if (st.running) R.string.auto_transfer_stop else R.string.auto_transfer_start)
        if (st.running) {
            syncTetherModeToggle(st.mode)
        }

        b.tetherStatSaved.text = st.transferredCount.toString()
        b.tetherStatQueued.text = st.queuedCount.toString()
        b.tetherStatFailed.text = st.failedCount.toString()

        val activeFile = st.activeFileName
        if (st.running && activeFile != null) {
            val pct = st.progressPercent
            b.tetherProgress.visibility = View.VISIBLE
            b.tetherProgress.isIndeterminate = pct < 0
            if (pct >= 0) b.tetherProgress.progress = pct
            b.tetherStatusText.text = if (pct >= 0) {
                getString(R.string.auto_transfer_sub_receiving_fmt, activeFile, pct, formatSpeed(st.speedBytesPerSec))
            } else {
                getString(R.string.auto_transfer_sub_receiving_indet_fmt, activeFile)
            }
        } else {
            b.tetherProgress.visibility = View.GONE
            b.tetherStatusText.text = when {
                !st.running -> getString(R.string.auto_transfer_sub_off)
                !st.connected -> getString(R.string.auto_transfer_sub_connecting_fmt, autoTransferModeLabel(st.mode))
                else -> getString(R.string.auto_transfer_sub_listening_fmt, autoTransferModeLabel(st.mode))
            }
        }

        val last = st.lastPhotoName
        if (last != null) {
            b.tetherLastPhoto.text = getString(R.string.tab_tether_last_fmt, last)
            b.tetherLastPhoto.visibility = View.VISIBLE
        } else {
            b.tetherLastPhoto.visibility = View.GONE
        }
    }

    private fun probeMetolLutSupport() {
        val cam = NxApp.camera
        if (cam != null) {
            val profile = cam.firmwareProfile
            if (!profile.supportsLut) {
                b.btnLut.visibility = View.GONE
                return
            }
            if (cam.daemonCaps.isV2) {
                b.btnLut.visibility = if (cam.daemonCaps.lut) View.VISIBLE else View.GONE
                return
            }
        }
        val ip = NxApp.cameraIp ?: return
        lifecycleScope.launch {
            val supported = NxLutRepo.isSupported(ip)
            b.btnLut.visibility = if (supported) View.VISIBLE else View.GONE
        }
    }

    private fun probeDaemonUpgradeStatus() {
        val cam = NxApp.camera ?: return
        val ip = NxApp.cameraIp ?: return
        b.daemonActionRow.visibility = View.GONE
        b.btnUpgradeDaemon.visibility = View.GONE
        b.btnRestoreDaemon.visibility = View.GONE
        if (cam.isReframeOnly) return

        lifecycleScope.launch {
            val insp = NxDaemonUpdater.inspect(ip)
            if (!NxApp.isConnected || NxApp.camera !== cam) return@launch
            val showUpgrade = !cam.daemonCaps.isV2 && insp.canUpgrade
            val showRestore = cam.daemonCaps.isV2 && insp.canRestore
            b.btnUpgradeDaemon.visibility = if (showUpgrade) View.VISIBLE else View.GONE
            b.btnRestoreDaemon.visibility = if (showRestore) View.VISIBLE else View.GONE
            b.daemonActionRow.visibility = if (showUpgrade || showRestore) View.VISIBLE else View.GONE
        }
    }

    private fun confirmUpgradeDaemon() {
        val cam = NxApp.camera ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.daemon_upgrade_title)
            .setMessage(R.string.daemon_upgrade_msg)
            .setPositiveButton(R.string.daemon_upgrade_confirm) { _, _ -> runDaemonUpgrade(cam) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runDaemonUpgrade(cam: NxCamera) {
        b.btnUpgradeDaemon.isEnabled = false
        setBusy(true, getString(R.string.daemon_upgrade_running))
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { assets.open(NxDaemonUpdater.ASSET_NAME).use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) {
                setBusy(false)
                b.btnUpgradeDaemon.isEnabled = true
                toast(getString(R.string.daemon_upgrade_failed_fmt, "asset missing"))
                return@launch
            }
            val res = NxDaemonUpdater.upgradeToV2(cam, bytes) { step ->
                runOnUiThread {
                    val label = when (step) {
                        "upload" -> getString(R.string.daemon_step_upload)
                        "verify_checksum" -> getString(R.string.daemon_step_verify)
                        "swap_restart" -> getString(R.string.daemon_step_restart)
                        "verify_live" -> getString(R.string.daemon_step_probe)
                        "rollback" -> getString(R.string.daemon_step_rollback)
                        else -> getString(R.string.daemon_upgrade_running)
                    }
                    b.statusLine.text = label
                }
            }
            setBusy(false)
            b.btnUpgradeDaemon.isEnabled = true
            if (res.ok) {
                NxApp.log("相机端 v2 守护进程升级成功：${res.message}")
                toast(getString(R.string.daemon_upgrade_success))
                withContext(Dispatchers.IO) { cam.detectCapabilities() }
                refreshConnectedUi()
            } else {
                NxApp.log("相机端 v2 升级失败：${res.message} (rolledBack=${res.rolledBack})")
                val msg = if (res.rolledBack) {
                    getString(R.string.daemon_upgrade_rolled_back_fmt, res.message)
                } else {
                    getString(R.string.daemon_upgrade_failed_fmt, res.message)
                }
                toast(msg)
                refreshConnectedUi()
            }
        }
    }

    private fun confirmRestoreDaemon() {
        val cam = NxApp.camera ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.daemon_restore_title)
            .setMessage(R.string.daemon_restore_msg)
            .setPositiveButton(R.string.daemon_restore_confirm) { _, _ -> runDaemonRestore(cam) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runDaemonRestore(cam: NxCamera) {
        b.btnRestoreDaemon.isEnabled = false
        setBusy(true, getString(R.string.daemon_restore_running))
        lifecycleScope.launch {
            val res = NxDaemonUpdater.restoreV1(cam)
            setBusy(false)
            b.btnRestoreDaemon.isEnabled = true
            if (res.ok) {
                NxApp.log("已还原相机端原版 v1 守护进程")
                toast(getString(R.string.daemon_restore_success))
                withContext(Dispatchers.IO) { cam.detectCapabilities() }
                refreshConnectedUi()
            } else {
                NxApp.log("还原 v1 守护进程失败：${res.message}")
                toast(getString(R.string.daemon_restore_failed_fmt, res.message))
                refreshConnectedUi()
            }
        }
    }

    private fun setAdvancedPortsVisible(visible: Boolean) {
        b.advancedPortRow.visibility = if (visible) View.VISIBLE else View.GONE
        b.btnAdvancedPorts.setText(
            if (visible) R.string.advanced_ports_hide else R.string.advanced_ports_show,
        )
    }

    private fun setHelpExpanded(expanded: Boolean) {
        b.helpText.visibility = if (expanded) View.VISIBLE else View.GONE
        b.helpToggle.setText(if (expanded) R.string.how_to_collapse else R.string.how_to_expand)
    }

    private fun loadOverview(autoSyncTime: Boolean) {
        val cam = NxApp.camera ?: return
        val ip = NxApp.cameraIp ?: return
        b.infoTable.removeAllViews()
        lifecycleScope.launch {
            val overview = cam.readOverview(ip)
            renderOverview(overview)

            if (autoSyncTime && overview.shellAvailable && overview.timeNeedsSync) {
                NxApp.log("相机时间偏差 ${overview.timeDriftText}，自动同步")
                syncCameraTime(manual = false)
            }

            capdtmRowsShown = false
            if (overview.shellAvailable) loadCapdtmParams()
        }
    }

    private fun renderOverview(o: CameraOverview) {
        val unknown = getString(R.string.unknown)
        val batteryText = UiLabels.batteryText(this, o)
        val chargingText = UiLabels.chargingText(this, o.charging)
        val driftText = UiLabels.timeDriftText(this, o.timeDriftSeconds)
        val inSync = getString(R.string.drift_in_sync)

        val rows = buildList {
            add(getString(R.string.info_model) to (o.model ?: unknown))
            o.firmware?.let { add(getString(R.string.info_firmware) to it) }
            NxApp.camera?.firmwareProfile?.let { firmwareProfileLabel(it) }?.let { envLabel ->
                add(getString(R.string.info_env) to envLabel)
            }
            add(
                getString(R.string.info_battery) to buildString {
                    append(batteryText)
                    if (chargingText.isNotEmpty()) append(" · ").append(chargingText)
                },
            )
            o.mode?.takeIf { it != "UNKNOWN" }?.let { add(getString(R.string.info_mode) to it) }
            o.drive?.takeIf { it != "UNKNOWN" }?.let { add(getString(R.string.info_drive) to it) }
            add(
                getString(R.string.info_camera_time) to buildString {
                    append(o.cameraTime ?: unknown)
                    driftText?.takeIf { it != inSync }?.let { append(" (").append(it).append(")") }
                },
            )
            if (o.sdTotalText != null) {
                add(
                    getString(R.string.info_sd_card) to getString(
                        R.string.sd_free_total_fmt,
                        o.sdFreeText ?: "?",
                        o.sdTotalText,
                    ),
                )
            }
            o.shellTransportText?.let { add(getString(R.string.info_shell_transport) to it) }
            NxApp.camera?.daemonCaps?.takeIf { it.isV2 }?.let { caps ->
                val features = caps.shortFeatureList().joinToString(" · ")
                val value = if (features.isNotEmpty()) "v${caps.version} ($features)" else "v${caps.version}"
                add(getString(R.string.info_daemon) to value)
            }
        }

        b.infoTable.removeAllViews()
        for ((label, value) in rows) addInfoRow(label, value)

        if (o.timeNeedsSync && driftText != null) {
            b.btnSyncTime.text = getString(R.string.sync_time_with_drift_fmt, driftText)
        } else {
            b.btnSyncTime.setText(R.string.sync_time)
        }
    }

    private fun addInfoRow(label: String, value: String) {
        val row = android.widget.TableRow(this).apply {
            layoutParams = android.widget.TableLayout.LayoutParams(
                android.widget.TableLayout.LayoutParams.MATCH_PARENT,
                android.widget.TableLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        row.addView(
            TextView(this).apply {
                text = label
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nx_on_surface_variant))
                setPadding(0, dp(6), dp(14), dp(6))
            },
        )
        row.addView(
            TextView(this).apply {
                text = value
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nx_on_surface))
                setTypeface(null, Typeface.BOLD)
                fontFeatureSettings = "tnum"
                setPadding(0, dp(6), 0, dp(6))
            },
        )
        b.infoTable.addView(row)
    }

    private fun loadCapdtmParams() {
        val ip = NxApp.cameraIp ?: return
        val reader = capdtmReader ?: NxCapdtmReader(ip).also { capdtmReader = it }
        lifecycleScope.launch {
            val params = reader.read() ?: return@launch
            if (params.isEmpty || capdtmRowsShown) return@launch
            capdtmRowsShown = true
            params.iso?.let { addInfoRow(getString(R.string.info_iso), UiLabels.iso(this@MainActivity, it)) }
            params.whiteBalance?.let { addInfoRow(getString(R.string.info_wb), UiLabels.whiteBalance(this@MainActivity, it)) }
            params.metering?.let { addInfoRow(getString(R.string.info_metering), UiLabels.metering(this@MainActivity, it)) }
            params.driveMode?.let { addInfoRow(getString(R.string.info_drive), UiLabels.drive(this@MainActivity, it)) }
            params.imageQuality?.let { addInfoRow(getString(R.string.info_quality), UiLabels.imageQuality(this@MainActivity, it)) }
            params.afMode?.let { addInfoRow(getString(R.string.info_focus_mode), UiLabels.afMode(this@MainActivity, it)) }
            params.shootingMode?.let { addInfoRow(getString(R.string.info_exposure_mode), UiLabels.shootingMode(this@MainActivity, it)) }
            NxApp.log("capdtm 直读成功（${reader.transportName ?: "?"}）：${params.summaryLine()}")
        }
    }

    override fun onDestroy() {
        capdtmReader?.disconnect()
        capdtmReader = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun syncCameraTime(manual: Boolean) {
        val ip = NxApp.cameraIp ?: return
        if (!manual && !NxApp.isConnected) return
        b.btnSyncTime.isEnabled = false
        if (manual) toast(getString(R.string.syncing_time))
        lifecycleScope.launch {
            val cam = NxApp.camera
            val (ok, msg) = if (cam != null && cam.daemonCaps.timeSync) {
                val httpRes = cam.syncTimeHttp()
                if (httpRes.first) httpRes else NxShell.setTime(ip)
            } else {
                NxShell.setTime(ip)
            }
            if (ok) {
                NxApp.log("相机时间同步成功：$msg")
                toast(getString(R.string.sync_time_success_fmt, msg))
                NxApp.camera?.let { c -> renderOverview(c.readOverview(ip)) }
            } else {
                NxApp.log("相机时间同步失败：$msg")
                toast(getString(R.string.sync_time_failed_fmt, msg))
            }
            b.btnSyncTime.isEnabled = true
        }
    }

    private fun detect() {
        setBusy(true, getString(R.string.discover_start))
        lifecycleScope.launch {
            val result = CameraDiscovery.discover(this@MainActivity) { msg ->
                runOnUiThread { b.statusLine.text = msg }
            }
            setBusy(false)
            when (result) {
                is CameraDiscovery.Result.Found -> {
                    b.ipInput.setText(result.ip)
                    status(getString(R.string.discover_found_fmt, result.ip), R.color.nx_ok)
                    connect(result.ip)
                }

                is CameraDiscovery.Result.CameraWithoutDaemon -> {
                    status(getString(R.string.discover_without_daemon_fmt, result.ip, result.hint), R.color.nx_warn)
                    toast(getString(R.string.discover_without_daemon_toast))
                }

                is CameraDiscovery.Result.NotFound -> {
                    status(getString(R.string.discover_not_found_fmt, result.reason), R.color.nx_err)
                }
            }
        }
    }

    private fun connect(ipRaw: String) {
        val ip = ipRaw.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
        if (ip.isBlank()) {
            toast(getString(R.string.enter_ip_first))
            return
        }
        val daemonPort = b.portInput.text?.toString()?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: NxCamera.PORT
        val cgiPort = b.cgiPortInput.text?.toString()?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: NxCamera.CGI_PORT

        setBusy(true, getString(R.string.connecting_fmt, ip))
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    NetworkBinder.candidateNetworks(this@MainActivity)
                        .firstOrNull()?.let { NetworkBinder.bindTo(it) }
                }
                val explicitPort = daemonPort.takeIf { it != NxCamera.PORT }
                val verify = CameraDiscovery.verify(ip, port = explicitPort, ctx = this@MainActivity)
                when (verify) {
                    is CameraDiscovery.Result.Found -> {
                        val effectivePort = if (verify.isReframeOnly) verify.port else daemonPort
                        NxApp.connect(ip, effectivePort, cgiPort, reframeOnly = verify.isReframeOnly)
                        val activeCam = NxApp.camera!!
                        getSharedPreferences("nx", MODE_PRIVATE).edit()
                            .putString("last_ip", ip)
                            .putInt("daemon_port", daemonPort)
                            .putInt("cgi_port", cgiPort)
                            .apply()
                        val info = verify.info
                        val detail = listOfNotNull(info.model, info.firmware).joinToString(" · ")
                        val connectedText = when {
                            verify.isReframeOnly -> getString(R.string.status_connected_reframe_fmt, ip)
                            detail.isNotEmpty() -> getString(R.string.status_connected_fmt, ip, detail)
                            else -> getString(R.string.status_connected_ip, ip)
                        }
                        status(connectedText, R.color.nx_ok)
                        withContext(Dispatchers.IO) { activeCam.probeDaemonCaps(force = true) }
                        refreshConnectedUi()

                        if (!verify.isReframeOnly) {
                            val caps = withContext(Dispatchers.IO) { activeCam.detectCapabilities() }
                            if (caps.mode != CameraMode.FULL_MOD) {
                                status(UiLabels.capabilitiesSummary(this@MainActivity, caps), R.color.nx_warn)
                            }
                        }
                    }

                    is CameraDiscovery.Result.CameraWithoutDaemon -> {
                        status(getString(R.string.connect_without_daemon_fmt, ip), R.color.nx_warn)
                        toast(verify.hint)
                    }

                    is CameraDiscovery.Result.NotFound -> {
                        status(getString(R.string.connect_failed_fmt, verify.reason), R.color.nx_err)
                    }
                }
            } catch (e: Exception) {
                status(getString(R.string.connect_error_fmt, e.message ?: ""), R.color.nx_err)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
