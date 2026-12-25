/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nxwa.nxconnect.desktop.live.DesktopOsdController
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.net.CameraProfile
import com.nxwa.nxconnect.net.NxCamera
import com.nxwa.nxconnect.remote.KeyMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val BULB_AF_WAIT_MS = 450L
private const val BULB_S2_TO_S1_RELEASE_MS = 120L

private data class TouchRipple(val x: Float, val y: Float, val seq: Long)

private data class RemoteKeyItem(
    val label: String,
    val keysym: String,
    val hold: Boolean = false,
    val accent: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveViewScreen(state: DesktopAppState) {
    val isZh = state.config.lang == AppLang.ZH
    val cam = state.camera

    if (cam == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                if (isZh) "请先连接相机。" else "Connect to a camera first.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    if (cam.isReframeOnly) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                if (isZh) "实时取景与遥控需要 80 端口守护进程（纯 Reframe 8181 模式不可用）。"
                else "Remote live view requires the port-80 daemon (unavailable in Pure Reframe 8181 mode).",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val scope = rememberCoroutineScope()
    val profile = remember(state.cameraInfo?.model, cam.profile) {
        CameraProfile.of(state.cameraInfo?.model ?: cam.profile.model)
    }

    // ---- OSD Mirror Controller ----
    val osdController = remember(cam) { DesktopOsdController() }
    var osdEnabled by remember(cam) { mutableStateOf(false) }

    DisposableEffect(osdController, osdEnabled, cam, profile.model) {
        if (osdEnabled) {
            osdController.start(cam, profile.model)
        } else {
            osdController.stop()
        }
        onDispose {
            osdController.stop()
        }
    }

    // ---- Controls state ----
    var silentMode by remember(cam) { mutableStateOf(false) }
    var showRemotePad by remember { mutableStateOf(true) }
    var lcdOn by remember(cam) { mutableStateOf(true) }
    var ledOn by remember(cam) { mutableStateOf(false) }
    var feedbackMsg by remember(cam) { mutableStateOf("") }
    var touchRipple by remember { mutableStateOf<TouchRipple?>(null) }

    // Clear touch ripple after a short pulse
    LaunchedEffect(touchRipple?.seq) {
        if (touchRipple != null) {
            delay(550L)
            touchRipple = null
        }
    }

    // ---- Bulb Long-Exposure State ----
    var bulbRunning by remember(cam) { mutableStateOf(false) }
    var bulbStopping by remember(cam) { mutableStateOf(false) }
    var bulbAutoSec by remember { mutableStateOf(0) } // 0 = manual, 15 / 30 / 60
    var bulbLcdOff by remember { mutableStateOf(true) }
    var bulbLcdWasTurnedOff by remember(cam) { mutableStateOf(false) }
    var bulbStartedAtMs by remember(cam) { mutableLongStateOf(0L) }
    var bulbElapsedMs by remember(cam) { mutableLongStateOf(0L) }
    var bulbJob by remember(cam) { mutableStateOf<Job?>(null) }

    suspend fun releaseBulbHardware(target: NxCamera, restoreLcd: Boolean) {
        withContext(NonCancellable + Dispatchers.IO) {
            // CRITICAL: Always release S2 BEFORE releasing S1!
            runCatching { target.keyUp(KeyMap.S2) }
            delay(BULB_S2_TO_S1_RELEASE_MS)
            runCatching { target.keyUp(KeyMap.S1) }
            if (restoreLcd) {
                runCatching { target.lcd(true) }
            }
        }
    }

    fun stopBulb(autoTriggered: Boolean = false) {
        if (!bulbRunning || bulbStopping) return
        bulbStopping = true
        bulbRunning = false
        val finalElapsed = (System.currentTimeMillis() - bulbStartedAtMs).coerceAtLeast(0L)
        val shouldRestoreLcd = bulbLcdWasTurnedOff
        bulbLcdWasTurnedOff = false
        bulbJob?.cancel()
        bulbJob = null
        scope.launch {
            try {
                releaseBulbHardware(cam, restoreLcd = shouldRestoreLcd)
                if (shouldRestoreLcd) lcdOn = true
                bulbElapsedMs = finalElapsed
                feedbackMsg = if (isZh) {
                    val tag = if (autoTriggered) "自动" else "手动"
                    "B 门${tag}结束：${formatBulbDuration(finalElapsed)}"
                } else {
                    val tag = if (autoTriggered) "auto-stopped" else "stopped"
                    "Bulb $tag: ${formatBulbDuration(finalElapsed)}"
                }
            } catch (e: Exception) {
                feedbackMsg = if (isZh) "B 门释放异常：${e.message}" else "Bulb release error: ${e.message}"
            } finally {
                bulbStopping = false
            }
        }
    }

    fun startBulb() {
        if (bulbRunning || bulbStopping) return
        bulbRunning = true
        bulbElapsedMs = 0L
        bulbStartedAtMs = System.currentTimeMillis()
        val autoMs = if (bulbAutoSec > 0) bulbAutoSec * 1_000L else 0L
        val turnOffLcd = bulbLcdOff
        feedbackMsg = if (isZh) "正在开启 B 门（S1 → S2）…" else "Starting Bulb (S1 → S2)…"

        bulbJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    cam.keyDown(KeyMap.S1)
                    delay(BULB_AF_WAIT_MS)
                    cam.keyDown(KeyMap.S2)
                    if (turnOffLcd) {
                        runCatching { cam.lcd(false) }
                    }
                }
                if (turnOffLcd) {
                    bulbLcdWasTurnedOff = true
                    lcdOn = false
                }
                bulbStartedAtMs = System.currentTimeMillis()
                feedbackMsg = if (isZh) "B 门曝光中…" else "Bulb exposing…"
                while (isActive && bulbRunning) {
                    val elapsed = (System.currentTimeMillis() - bulbStartedAtMs).coerceAtLeast(0L)
                    bulbElapsedMs = elapsed
                    if (autoMs > 0L && elapsed >= autoMs) {
                        stopBulb(autoTriggered = true)
                        break
                    }
                    delay(50L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                releaseBulbHardware(cam, restoreLcd = bulbLcdWasTurnedOff)
                bulbLcdWasTurnedOff = false
                bulbRunning = false
                feedbackMsg = if (isZh) "B 门启动失败：${e.message}" else "Bulb failed: ${e.message}"
            }
        }
    }

    // Safety guarantee: never leave S2 or S1 stuck down when navigating away or disconnecting
    DisposableEffect(cam) {
        onDispose {
            if (bulbRunning || bulbLcdWasTurnedOff) {
                val restore = bulbLcdWasTurnedOff
                bulbRunning = false
                bulbLcdWasTurnedOff = false
                bulbJob?.cancel()
                bulbJob = null
                // Use a detached scope because rememberCoroutineScope() is cancelled on dispose.
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    releaseBulbHardware(cam, restoreLcd = restore)
                }
            }
        }
    }

    // Periodic camera keep-alive while Live View screen is open
    LaunchedEffect(cam) {
        while (isActive) {
            delay(15_000L)
            withContext(Dispatchers.IO) {
                runCatching { cam.keepAlive() }
            }
        }
    }

    fun sendKeyAndBurst(keysym: String) {
        state.pressKey(keysym)
        if (osdEnabled) osdController.pokeBurst()
    }

    fun sendKeyHold(keysym: String, down: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    if (down) cam.keyDown(keysym) else cam.keyUp(keysym)
                }.onFailure { err ->
                    withContext(Dispatchers.Main) {
                        feedbackMsg = err.message ?: "Key hold error"
                    }
                }
            }
            if (osdEnabled) osdController.pokeBurst()
        }
    }

    fun toggleLcd(on: Boolean) {
        lcdOn = on
        state.setLcd(on)
        feedbackMsg = if (isZh) {
            if (on) "LCD 已开启" else "LCD 已关闭"
        } else {
            if (on) "LCD turned on" else "LCD turned off"
        }
    }

    fun toggleLed(on: Boolean) {
        ledOn = on
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { cam.led(on) }.isSuccess
            }
            feedbackMsg = if (ok) {
                if (isZh) {
                    if (on) "指示灯已开启" else "指示灯已关闭"
                } else {
                    if (on) "LED turned on" else "LED turned off"
                }
            } else {
                if (isZh) "指示灯切换失败" else "LED toggle failed"
            }
        }
    }

    fun triggerClickOnCamera(camX: Int, camY: Int, uiX: Float, uiY: Float) {
        touchRipple = TouchRipple(uiX, uiY, System.nanoTime())
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { cam.mouseClick(camX, camY) }
                    .onFailure { err ->
                        withContext(Dispatchers.Main) {
                            feedbackMsg = if (isZh) "触控注入失败：${err.message}" else "Touch inject failed: ${err.message}"
                        }
                    }
            }
            if (osdEnabled) osdController.pokeBurst()
        }
    }

    // Focusable root for keyboard shortcuts
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.Spacebar -> {
                        if (!bulbRunning) state.fireShutter(silentMode)
                        true
                    }
                    Key.F -> {
                        sendKeyAndBurst(KeyMap.S1)
                        true
                    }
                    Key.S -> {
                        if (!bulbRunning) state.fireShutter(true)
                        true
                    }
                    Key.DirectionUp -> { sendKeyAndBurst(KeyMap.UP); true }
                    Key.DirectionDown -> { sendKeyAndBurst(KeyMap.DOWN); true }
                    Key.DirectionLeft -> { sendKeyAndBurst(KeyMap.LEFT); true }
                    Key.DirectionRight -> { sendKeyAndBurst(KeyMap.RIGHT); true }
                    Key.Enter -> { sendKeyAndBurst(KeyMap.OK); true }
                    Key.Escape -> { sendKeyAndBurst("Escape"); true }
                    else -> false
                }
            },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ---- Header Row ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (isZh) "实时取景与遥控" else "Live View & Remote",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        "${profile.displayName} · ${profile.osdFrameW}×${profile.osdFrameH}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FpsPill(
                    isZh = isZh,
                    streaming = state.liveStreaming,
                    liveFps = state.liveFps,
                    liveLabel = state.liveStatus,
                    osdEnabled = osdEnabled,
                    osdFps = osdController.fps,
                )
                CompactTogglePill(
                    label = if (isZh) "遥控面板" else "Remote Pad",
                    active = showRemotePad,
                    onClick = { showRemotePad = !showRemotePad },
                )
            }
        }

        // ---- Main Split: Viewport + Collapsible 30-Key Remote Pad ----
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Left: Live View + Primary Controls + Bulb Timer
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Viewfinder Canvas with seamlessly stacked OSD overlay & exact click-to-touch
                LiveViewViewport(
                    state = state,
                    profile = profile,
                    osdController = osdController,
                    osdEnabled = osdEnabled,
                    isZh = isZh,
                    ripple = touchRipple,
                    onCameraClick = { cx, cy, ux, uy -> triggerClickOnCamera(cx, cy, ux, uy) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )

                // Primary Controls Bar
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
                ) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!state.liveStreaming) {
                            Button(
                                onClick = { state.startLiveView() },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Text(if (isZh) "开启取景" else "Start Stream", maxLines = 1)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { state.stopLiveView() },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Text(if (isZh) "停止取景" else "Stop Stream", maxLines = 1)
                            }
                        }

                        CompactTogglePill(
                            label = if (state.liveHighQuality) {
                                "HQ ${profile.osdFrameW}×${profile.osdFrameH}"
                            } else {
                                "LQ ${profile.osdFrameW / 2}×${profile.osdFrameH / 2}"
                            },
                            active = state.liveHighQuality,
                            onClick = {
                                state.liveHighQuality = !state.liveHighQuality
                                if (state.liveStreaming) state.startLiveView()
                            },
                        )

                        CompactTogglePill(
                            label = if (isZh) {
                                if (osdEnabled) "OSD 叠层：开" else "OSD 叠层"
                            } else {
                                if (osdEnabled) "OSD Overlay: ON" else "OSD Overlay"
                            },
                            active = osdEnabled,
                            onClick = { osdEnabled = !osdEnabled },
                        )

                        if (osdEnabled) {
                            OutlinedButton(
                                onClick = { osdController.reset() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.height(34.dp),
                            ) {
                                Text(
                                    if (isZh) "刷新 OSD" else "Refresh OSD",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            }
                        }

                        // AF Half-press (S1)
                        OutlinedButton(
                            onClick = { sendKeyAndBurst(KeyMap.S1) },
                            enabled = !bulbRunning,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Text(
                                if (isZh) "对焦 (S1)" else "AF (S1)",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }

                        // Shutter (S2)
                        Button(
                            onClick = { state.fireShutter(silentMode) },
                            enabled = !bulbRunning && !bulbStopping,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = NxColors.ShutterRedLight,
                                contentColor = Color.White,
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Canvas(modifier = Modifier.size(8.dp)) {
                                    drawCircle(color = Color.White)
                                }
                                Text(
                                    if (silentMode) {
                                        if (isZh) "静音快门 (S2)" else "Silent (S2)"
                                    } else {
                                        if (isZh) "快门 (S2)" else "Shutter (S2)"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }

                        CompactTogglePill(
                            label = if (isZh) {
                                if (silentMode) "静音：开" else "静音快门"
                            } else {
                                if (silentMode) "Silent: ON" else "Silent"
                            },
                            active = silentMode,
                            onClick = { silentMode = !silentMode },
                        )

                        CompactTogglePill(
                            label = if (isZh) {
                                if (lcdOn) "LCD：开" else "LCD：关"
                            } else {
                                if (lcdOn) "LCD: ON" else "LCD: OFF"
                            },
                            active = lcdOn,
                            onClick = { toggleLcd(!lcdOn) },
                        )

                        CompactTogglePill(
                            label = if (isZh) {
                                if (ledOn) "LED：开" else "LED：关"
                            } else {
                                if (ledOn) "LED: ON" else "LED: OFF"
                            },
                            active = ledOn,
                            onClick = { toggleLed(!ledOn) },
                        )
                    }
                }

                // Bulb Long-Exposure Timer Bar
                BulbTimerBar(
                    isZh = isZh,
                    bulbRunning = bulbRunning,
                    bulbStopping = bulbStopping,
                    elapsedMs = bulbElapsedMs,
                    autoSec = bulbAutoSec,
                    lcdOffDuringBulb = bulbLcdOff,
                    onSelectAutoSec = { if (!bulbRunning) bulbAutoSec = it },
                    onToggleLcdOff = { bulbLcdOff = !bulbLcdOff },
                    onStart = { startBulb() },
                    onStop = { stopBulb(autoTriggered = false) },
                )

                // Footer hint + feedback
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (isZh) {
                            "快捷键：空格=快门 · F=对焦(S1) · S=静音快门 · 方向键/回车/Esc=机身按键 · 点击取景框可注入触控"
                        } else {
                            "Shortcuts: Space=Shutter · F=AF(S1) · S=Silent · Arrows/Enter/Esc=Keys · Click viewport for touch"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (feedbackMsg.isNotBlank()) {
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            feedbackMsg,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Right: Collapsible Full 30-Key Camera Remote Pad
            if (showRemotePad) {
                RemoteKeyPad(
                    isZh = isZh,
                    profile = profile,
                    onTap = { keysym -> sendKeyAndBurst(keysym) },
                    onHold = { keysym, down -> sendKeyHold(keysym, down) },
                    modifier = Modifier
                        .width(308.dp)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun LiveViewViewport(
    state: DesktopAppState,
    profile: CameraProfile,
    osdController: DesktopOsdController,
    osdEnabled: Boolean,
    isZh: Boolean,
    ripple: TouchRipple?,
    onCameraClick: (camX: Int, camY: Int, uiX: Float, uiY: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val frameW = if (osdEnabled) osdController.frameWidth else profile.osdFrameW
    val frameH = if (osdEnabled) osdController.frameHeight else profile.osdFrameH
    val aspect = frameW.toFloat() / frameH.toFloat()

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0E0E10)),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val maxW = maxWidth
        val maxH = maxHeight
        val boxAspect = if (maxH.value > 0f) maxW.value / maxH.value else aspect
        val fitW = if (boxAspect > aspect) maxH * aspect else maxW
        val fitH = if (boxAspect > aspect) maxH else maxW / aspect
        val fitWPx = with(density) { fitW.toPx() }.coerceAtLeast(1f)
        val fitHPx = with(density) { fitH.toPx() }.coerceAtLeast(1f)

        val liveBmp = state.liveFrame
        val osdBmp = if (osdEnabled) osdController.frame else null

        // Aspect-locked stack so liveFrame and OSD overlay align 1:1
        Box(
            modifier = Modifier
                .size(width = fitW, height = fitH)
                .pointerInput(frameW, frameH, fitWPx, fitHPx) {
                    detectTapGestures { offset ->
                        val nx = (offset.x / fitWPx).coerceIn(0f, 1f)
                        val ny = (offset.y / fitHPx).coerceIn(0f, 1f)
                        val cx = (nx * (frameW - 1)).roundToInt().coerceIn(0, frameW - 1)
                        val cy = (ny * (frameH - 1)).roundToInt().coerceIn(0, frameH - 1)
                        onCameraClick(cx, cy, offset.x, offset.y)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (liveBmp != null) {
                Image(
                    bitmap = liveBmp,
                    contentDescription = "Live View",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
            } else if (osdBmp == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        when {
                            state.liveStatus.isNotBlank() -> state.liveStatus
                            osdEnabled && osdController.status.isNotBlank() -> osdController.status
                            isZh -> "点击下方“开启取景”或“OSD 叠层”开始"
                            else -> "Click Start Stream or OSD Overlay below"
                        },
                        color = Color(0xFFA1A1AA),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "${frameW}×${frameH}",
                        color = Color(0xFF5A5A60),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            // Seamlessly stacked transparent OSD mirror overlay
            if (osdBmp != null) {
                Image(
                    bitmap = osdBmp,
                    contentDescription = "OSD Mirror",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Touch injection visual ripple
            if (ripple != null) {
                val rSizePx = with(density) { 28.dp.toPx() }
                Canvas(
                    modifier = Modifier
                        .size(28.dp)
                        .align(Alignment.TopStart)
                        .offset {
                            IntOffset(
                                (ripple.x - rSizePx / 2f).roundToInt(),
                                (ripple.y - rSizePx / 2f).roundToInt(),
                            )
                        },
                ) {
                    drawCircle(
                        color = Color(0xFFE88D5A),
                        style = Stroke(width = 2.5f),
                    )
                    drawCircle(
                        color = Color(0x44E88D5A),
                    )
                }
            }
        }

        // Top-left live status & FPS overlay badge
        if (state.liveStreaming || osdEnabled) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xC00E0E10))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.liveStreaming) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Canvas(modifier = Modifier.size(7.dp)) {
                            drawCircle(color = NxColors.ShutterRedDark)
                        }
                        Text(
                            "${state.liveStatus.ifBlank { "LIVE" }} · ${state.liveFps} fps",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (osdEnabled) {
                    Text(
                        "${osdController.status.ifBlank { "OSD" }} ${osdController.frameWidth}×${osdController.frameHeight} · ${osdController.fps} fps",
                        color = Color(0xFF6EC4BF),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        // Top-right aspect/touch indicator
        if (osdEnabled && osdController.lastChangedBlocks > 0) {
            Text(
                if (isZh) "脏块 ${osdController.lastChangedBlocks}" else "Δ ${osdController.lastChangedBlocks} tiles",
                color = Color(0xFFD4D4D8),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xA80E0E10))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun BulbTimerBar(
    isZh: Boolean,
    bulbRunning: Boolean,
    bulbStopping: Boolean,
    elapsedMs: Long,
    autoSec: Int,
    lcdOffDuringBulb: Boolean,
    onSelectAutoSec: (Int) -> Unit,
    onToggleLcdOff: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val activeBg = if (bulbRunning) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val borderCol = if (bulbRunning) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = activeBg,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderCol, RoundedCornerShape(12.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (isZh) "B 门" else "BULB",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = if (bulbRunning) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
            )

            // Live stopwatch readout MM:SS.t (plus countdown when preset selected)
            val remainingMs = if (bulbRunning && autoSec > 0) {
                (autoSec * 1_000L - elapsedMs).coerceAtLeast(0L)
            } else null

            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (bulbRunning) Color(0xFF2B0A0A) else MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    if (remainingMs != null) {
                        "${formatBulbDuration(elapsedMs)}  (−${formatBulbDuration(remainingMs)})"
                    } else {
                        formatBulbDuration(elapsedMs)
                    },
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (bulbRunning) Color(0xFFFF8A80) else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }

            // Preset auto-release selector
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf(0, 15, 30, 60).forEach { sec ->
                    val label = if (sec == 0) {
                        if (isZh) "手动" else "Manual"
                    } else {
                        "${sec}s"
                    }
                    SmallChip(
                        label = label,
                        selected = autoSec == sec,
                        enabled = !bulbRunning,
                        onClick = { onSelectAutoSec(sec) },
                    )
                }
            }

            SmallChip(
                label = if (isZh) {
                    if (lcdOffDuringBulb) "曝光关屏：开" else "曝光关屏"
                } else {
                    if (lcdOffDuringBulb) "LCD Off: ON" else "LCD Off"
                },
                selected = lcdOffDuringBulb,
                enabled = true,
                onClick = onToggleLcdOff,
            )

            Spacer(modifier = Modifier.weight(1f))

            if (!bulbRunning) {
                OutlinedButton(
                    onClick = onStart,
                    enabled = !bulbStopping,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp),
                ) {
                    Text(
                        if (bulbStopping) {
                            if (isZh) "释放中…" else "Releasing…"
                        } else {
                            if (isZh) "开始长曝光" else "Start Bulb"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            } else {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NxColors.ShutterRedLight,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp),
                ) {
                    Text(
                        if (isZh) "结束并释放 (S2→S1)" else "Stop (S2→S1)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteKeyPad(
    isZh: Boolean,
    profile: CameraProfile,
    onTap: (String) -> Unit,
    onHold: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val modeKeys = remember(profile, isZh) {
        buildList {
            add(RemoteKeyItem("P", KeyMap.MODE_P))
            add(RemoteKeyItem("A", KeyMap.MODE_A))
            add(RemoteKeyItem("S", KeyMap.MODE_S))
            add(RemoteKeyItem("M", KeyMap.MODE_M))
            add(RemoteKeyItem(if (isZh) "智能" else "Smart", KeyMap.MODE_SMART))
            add(RemoteKeyItem(if (isZh) "场景" else "Scene", KeyMap.MODE_SCENE))
            if (profile.hasCustomModes) {
                add(RemoteKeyItem("C1", KeyMap.MODE_CUSTOM1))
                add(RemoteKeyItem("C2", KeyMap.MODE_CUSTOM2))
            }
            if (profile.hasWifiMode) {
                add(RemoteKeyItem("Wi-Fi", KeyMap.MODE_WIFI))
            }
            add(RemoteKeyItem(if (isZh) "曝光 EV" else "EV Comp", profile.evKeysym, hold = true, accent = true))
            add(RemoteKeyItem("Dial −", KeyMap.JOG_CCW))
            add(RemoteKeyItem("Dial +", KeyMap.JOG_CW))
            add(RemoteKeyItem("Sub −", KeyMap.JOG1_CCW))
            add(RemoteKeyItem("Sub +", KeyMap.JOG1_CW))
            add(RemoteKeyItem("Whl −", KeyMap.WHEEL_CCW))
            add(RemoteKeyItem("Whl +", KeyMap.WHEEL_CW))
        }
    }

    val captureKeys = remember(isZh) {
        listOf(
            RemoteKeyItem("ISO", KeyMap.ISO),
            RemoteKeyItem("WB", KeyMap.WB),
            RemoteKeyItem(if (isZh) "测光" else "Meter", KeyMap.METER),
            RemoteKeyItem(if (isZh) "对焦模式" else "AF Mode", KeyMap.AF_MODE),
            RemoteKeyItem(if (isZh) "AF 锁定" else "AF On", KeyMap.AF_ON),
            RemoteKeyItem("Fn", KeyMap.FN, accent = true),
            RemoteKeyItem("AEL", KeyMap.AEL, hold = true, accent = true),
            RemoteKeyItem(if (isZh) "景深" else "DOF", KeyMap.DEPTH),
            RemoteKeyItem(if (isZh) "单张" else "Single", KeyMap.DRIVE_SINGLE),
            RemoteKeyItem(if (isZh) "连拍" else "Drive", KeyMap.DRIVE_CONTI_N),
            RemoteKeyItem(if (isZh) "高速" else "Cont H", KeyMap.DRIVE_CONTI_H),
            RemoteKeyItem(if (isZh) "定时" else "Timer", KeyMap.DRIVE_TIMER),
            RemoteKeyItem(if (isZh) "包围" else "Bracket", KeyMap.DRIVE_BRACKET),
            RemoteKeyItem(if (isZh) "录像" else "REC", KeyMap.REC),
        )
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                if (isZh) "机身全按键遥控" else "Camera Remote Pad",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            // 1. Navigation D-Pad + Core Menu/Back/Play/Del
            PadSectionHeader(if (isZh) "导航与回放" else "Navigation")
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    KeyButton(
                        item = RemoteKeyItem("▲", KeyMap.UP),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    KeyButton(
                        item = RemoteKeyItem("◀", KeyMap.LEFT),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem("OK", KeyMap.OK, accent = true),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem("▶", KeyMap.RIGHT),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    KeyButton(
                        item = RemoteKeyItem(if (isZh) "菜单" else "Menu", KeyMap.MENU),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem("▼", KeyMap.DOWN),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem(if (isZh) "返回" else "Back", "Escape"),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    KeyButton(
                        item = RemoteKeyItem(if (isZh) "回放" else "Play", KeyMap.PB),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem(if (isZh) "删除" else "Delete", KeyMap.DEL),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                    KeyButton(
                        item = RemoteKeyItem(if (isZh) "放大" else "Zoom", KeyMap.MF_ZOOM),
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // 2. Capture & Exposure Keys
            PadSectionHeader(if (isZh) "拍摄与驱动" else "Capture & Drive")
            KeyGrid(items = captureKeys, columns = 3, onTap = onTap, onHold = onHold)

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // 3. Mode & Dial Keys
            PadSectionHeader(if (isZh) "模式与拨盘" else "Mode & Dial")
            KeyGrid(items = modeKeys, columns = 4, onTap = onTap, onHold = onHold)

            Text(
                if (isZh) "提示：橙框键（EV / AEL）支持按住保持" else "Tip: Highlighted keys (EV / AEL) support press-and-hold",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun PadSectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun KeyGrid(
    items: List<RemoteKeyItem>,
    columns: Int,
    onTap: (String) -> Unit,
    onHold: (String, Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.chunked(columns).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                rowItems.forEach { item ->
                    KeyButton(
                        item = item,
                        onTap = onTap,
                        onHold = onHold,
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(columns - rowItems.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun KeyButton(
    item: RemoteKeyItem,
    onTap: (String) -> Unit,
    onHold: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var pressed by remember { mutableStateOf(false) }
    val bg = when {
        pressed && item.accent -> MaterialTheme.colorScheme.primary
        pressed -> MaterialTheme.colorScheme.surfaceContainerHighest
        item.accent -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        pressed && item.accent -> MaterialTheme.colorScheme.onPrimary
        item.accent -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = if (item.hold || item.accent) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .pointerInput(item.keysym, item.hold) {
                detectTapGestures(
                    onPress = {
                        pressed = true
                        if (item.hold) {
                            onHold(item.keysym, true)
                            try {
                                tryAwaitRelease()
                            } finally {
                                pressed = false
                                onHold(item.keysym, false)
                            }
                        } else {
                            try {
                                val released = tryAwaitRelease()
                                if (released) onTap(item.keysym)
                            } finally {
                                pressed = false
                            }
                        }
                    },
                )
            }
            .padding(horizontal = 4.dp),
    ) {
        Text(
            item.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (item.accent) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CompactTogglePill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val border = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (!enabled) {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    } else if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(
                1.dp,
                if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(6.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun FpsPill(
    isZh: Boolean,
    streaming: Boolean,
    liveFps: Int,
    liveLabel: String,
    osdEnabled: Boolean,
    osdFps: Int,
) {
    val active = streaming || osdEnabled
    val bg = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Canvas(modifier = Modifier.size(7.dp)) {
            drawCircle(color = if (streaming) NxColors.OkLight else Color(0xFF7A7A82))
        }
        val text = buildString {
            if (streaming) {
                append(if (liveLabel.isNotBlank()) "$liveLabel " else "")
                append("$liveFps fps")
            } else {
                append(if (isZh) "未推流" else "Idle")
            }
            if (osdEnabled) {
                append(" · OSD $osdFps")
            }
        }
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = fg,
            maxLines = 1,
        )
    }
}

private fun formatBulbDuration(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val tenths = (clamped / 100L) % 10L
    val totalSec = clamped / 1_000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return "%02d:%02d.%d".format(mins, secs, tenths)
}
