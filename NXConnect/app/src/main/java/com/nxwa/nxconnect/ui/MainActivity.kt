/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 <https://www.gnu.org/licenses/>。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.data.CameraOverview
import com.nxwa.nxconnect.net.CapdtmLabels
import com.nxwa.nxconnect.net.NxCapdtmReader
import com.nxwa.nxconnect.data.NxNetworkFacts
import com.nxwa.nxconnect.databinding.ActivityMainBinding
import com.nxwa.nxconnect.net.CameraDiscovery
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.net.NxShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 拒绝也不影响核心功能 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.helpText.text = getString(R.string.help_text)
        b.versionLine.text = buildString {
            append("v").append(com.nxwa.nxconnect.BuildConfig.VERSION_NAME)
            append(" · ").append(com.nxwa.nxconnect.BuildConfig.BUILD_STAMP)
        }
        b.deviceLine.text = getString(
            R.string.local_ip_label,
            com.nxwa.nxconnect.net.NetworkBinder.localIpv4(this)
                ?: getString(R.string.local_ip_unavailable),
        )

        // 系统栏适配：与其它页面统一用「根布局吃系统 inset」的做法。
        // 原来用 padTop(header)，该写法在遥控页被用户实测确认内容会被状态栏挡住。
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
        EdgeToEdge.padBottom(findViewById(R.id.scroll), extraDp = 8)

        // 恢复上次连接的 IP 与端口
        val prefs = getSharedPreferences("nx", MODE_PRIVATE)
        prefs.getString("last_ip", null)?.let { b.ipInput.setText(it) }
        val savedDaemonPort = prefs.getInt("daemon_port", NxCamera.PORT)
        val savedCgiPort = prefs.getInt("cgi_port", NxCamera.CGI_PORT)
        b.portInput.setText(savedDaemonPort.toString())
        b.cgiPortInput.setText(savedCgiPort.toString())
        setAdvancedPortsVisible(savedDaemonPort != NxCamera.PORT || savedCgiPort != NxCamera.CGI_PORT)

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

        NxApp.cameraIp?.let {
            b.ipInput.setText(it)
            refreshConnectedUi()
        }

        b.btnDetect.setOnClickListener { detect() }
        b.btnConnect.setOnClickListener { connect(b.ipInput.text?.toString().orEmpty()) }
        b.btnDisconnect.setOnClickListener {
            NxApp.disconnect()
            refreshConnectedUi()
            toast(getString(R.string.status_disconnected))
        }
        b.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }
        b.btnRemote.setOnClickListener {
            startActivity(Intent(this, RemoteActivity::class.java))
        }
        b.btnSyncTime.setOnClickListener { syncCameraTime(manual = true) }

        askNotificationPermission()
        showCrashReportIfAny()
    }

    /**
     * 上次会话崩溃过就把记录弹出来。
     *
     * 背景：真机出现过"切低画质 → UI 卡 1 秒 → 直接返回上一级、连接中断"，
     * 那是进程崩溃。用户不方便连数据线取 logcat，所以让 App 自己把崩溃摊在屏幕上，
     * 截图即可反馈。
     */
    private fun showCrashReportIfAny() {
        val report = com.nxwa.nxconnect.CrashLog.readLast(this) ?: return
        androidx.appcompat.app.AlertDialog.Builder(this)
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

    override fun onResume() {
        super.onResume()
        refreshConnectedUi()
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
        b.statusLine.setTextColor(ContextCompat.getColor(this, colorRes))
        // 状态点跟着变色，一眼能看出连接状态
        val dotColor = when (colorRes) {
            R.color.nx_ok -> R.color.nx_ok
            R.color.nx_warn -> R.color.nx_warn
            R.color.nx_err -> R.color.nx_error
            else -> R.color.nx_outline
        }
        TintUtil.tintBackground(b.statusDot.background, dotColor)?.let { b.statusDot.background = it }
    }

    private fun refreshConnectedUi() {
        val connected = NxApp.isConnected
        b.actionRow.visibility = if (connected) View.VISIBLE else View.GONE
        b.infoCard.visibility = if (connected) View.VISIBLE else View.GONE
        setHelpExpanded(!connected)
        if (connected) {
            status(getString(R.string.status_connected_ip, NxApp.cameraIp ?: ""), R.color.nx_ok)
            loadOverview(autoSyncTime = true)
        } else {
            status(getString(R.string.status_not_connected))
            b.infoTable.removeAllViews()
            b.infoNotes.text = ""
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

    /**
     * 读取并展示相机概览。
     *
     * @param autoSyncTime 连接后自动同步一次相机时间（只在偏差 > 60 秒时才真的写）。
     *   相机时钟实测停在 2015 年，不同步的话照片时间戳全是错的。
     */
    /** 直读拍摄参数用的 shell 连接（SSH 22 优先，自动回退 Telnet 23；拿不到就一直是 null） */
    private var capdtmReader: NxCapdtmReader? = null

    /** 参数行是否已追加过，避免重复 */
    private var capdtmRowsShown = false

    private fun loadOverview(autoSyncTime: Boolean) {
        val cam = NxApp.camera ?: return
        val ip = NxApp.cameraIp ?: return
        // 读取中：先清空表格并显示一行提示
        b.infoTable.removeAllViews()
        b.infoNotes.text = getString(R.string.status_reading_info)
        lifecycleScope.launch {
            val overview = cam.readOverview(ip)
            renderOverview(overview)

            if (autoSyncTime && overview.shellAvailable && overview.timeNeedsSync) {
                NxApp.log("相机时间偏差 ${overview.timeDriftText}，自动同步")
                syncCameraTime(manual = false)
            }

            // SSH/Telnet 可用时再补一层"直读参数"，失败静默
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
            add(
                getString(R.string.info_battery) to buildString {
                    append(batteryText)
                    if (chargingText.isNotEmpty()) append(" (").append(chargingText).append(")")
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
            o.uptime?.let { add(getString(R.string.info_uptime) to it) }
            o.shellTransportText?.let { add(getString(R.string.info_shell_transport) to it) }
            o.mac?.let { add(getString(R.string.info_mac) to it) }
        }

        b.infoTable.removeAllViews()
        for ((label, value) in rows) addInfoRow(label, value)

        val hasNotes = o.notes.isNotEmpty()
        b.infoDivider.visibility = if (hasNotes) View.VISIBLE else View.GONE
        b.infoNotes.visibility = if (hasNotes) View.VISIBLE else View.GONE
        b.infoNotes.text = if (hasNotes) o.notes.joinToString("\n") { "· $it" } else ""

        if (o.timeNeedsSync && driftText != null) {
            b.btnSyncTime.text = getString(R.string.sync_time_with_drift_fmt, driftText)
        } else {
            b.btnSyncTime.setText(R.string.sync_time)
        }
    }

    /** 往信息表里追加一行「标签 → 值」 */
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
                setPadding(0, dp(7), dp(12), dp(7))
            },
        )
        row.addView(
            TextView(this).apply {
                text = value
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nx_on_surface))
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(7), 0, dp(7))
            },
        )
        b.infoTable.addView(row)
    }

    /**
     * 通过 SSH（22）/ Telnet（23）直读拍摄参数并追加到信息表。
     *
     * 这是**可选能力**：原厂固件没有 shell，只有装了相机端组件（Metol / NX-KS 等）才有。
     * 拿不到就静默跳过，界面上不会出现任何错误提示 —— 少显示几行，而不是报错。
     *
     * 读到的值是相机给的**确切枚举名**（`ISO_100` / `WB_AUTO` …），不需要换算，
     * 这是它比"镜像屏幕自己看"可靠的地方。
     */
    private fun loadCapdtmParams() {
        val ip = NxApp.cameraIp ?: return
        val reader = capdtmReader ?: NxCapdtmReader(ip).also { capdtmReader = it }
        lifecycleScope.launch {
            val params = reader.read() ?: return@launch
            if (params.isEmpty) return@launch
            // 已经渲染过一轮，这里只**追加**，不重建整张表（避免闪烁）
            if (capdtmRowsShown) return@launch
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

    /** 页面销毁时断开 shell 连接，避免残留会话占着相机端槽位 */
    override fun onDestroy() {
        capdtmReader?.disconnect()
        capdtmReader = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    /** 同步相机时间（用手机当前本地时间） */
    private fun syncCameraTime(manual: Boolean) {
        val ip = NxApp.cameraIp ?: return
        if (!manual && !NxApp.isConnected) return
        b.btnSyncTime.isEnabled = false
        if (manual) toast(getString(R.string.syncing_time))
        lifecycleScope.launch {
            val (ok, msg) = NxShell.setTime(ip)
            if (ok) {
                NxApp.log("相机时间同步成功：$msg")
                toast(getString(R.string.sync_time_success_fmt, msg))
                // 同步后重读一次，刷新偏差显示
                NxApp.camera?.let { cam -> renderOverview(cam.readOverview(ip)) }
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
                // 先绑网络，再验证 daemon 是否在线
                withContext(Dispatchers.IO) {
                    com.nxwa.nxconnect.net.NetworkBinder.candidateNetworks(this@MainActivity)
                        .firstOrNull()?.let { com.nxwa.nxconnect.net.NetworkBinder.bindTo(it) }
                }
                val cam = NxCamera(ip, daemonPort, cgiPort)
                val verify = CameraDiscovery.verify(ip, ctx = this@MainActivity)
                when (verify) {
                    is CameraDiscovery.Result.Found -> {
                        NxApp.connect(ip, daemonPort, cgiPort)
                        getSharedPreferences("nx", MODE_PRIVATE).edit()
                            .putString("last_ip", ip)
                            .putInt("daemon_port", daemonPort)
                            .putInt("cgi_port", cgiPort)
                            .apply()
                        val info = verify.info
                        val detail = listOfNotNull(
                            info.model?.let { "${getString(R.string.info_model)} $it" },
                            info.firmware?.let { "${getString(R.string.info_firmware)} $it" },
                            info.mac?.let { "${getString(R.string.info_mac)} $it" },
                        ).joinToString(" · ")
                        val connectedText = if (detail.isNotEmpty()) {
                            getString(R.string.status_connected_fmt, ip, detail)
                        } else {
                            getString(R.string.status_connected_ip, ip)
                        }
                        status(connectedText, R.color.nx_ok)
                        refreshConnectedUi()

                        // 运行期能力探测：装了 mod 才是完全体，缺 8080 则只能列目录+下原图
                        val caps = withContext(Dispatchers.IO) { cam.detectCapabilities() }
                        status(
                            UiLabels.capabilitiesSummary(this@MainActivity, caps),
                            if (caps.mode == com.nxwa.nxconnect.net.CameraMode.FULL_MOD) R.color.nx_ok else R.color.nx_warn,
                        )
                        caps.notes.forEach { NxApp.log("能力探测：$it") }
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

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
