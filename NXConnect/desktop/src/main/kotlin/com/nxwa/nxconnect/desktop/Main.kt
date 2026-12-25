/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.desktop.prefs.ThemeMode
import com.nxwa.nxconnect.desktop.ui.ConnectScreen
import com.nxwa.nxconnect.desktop.ui.DesktopAppState
import com.nxwa.nxconnect.desktop.ui.GalleryScreen
import com.nxwa.nxconnect.desktop.ui.LiveViewScreen
import com.nxwa.nxconnect.desktop.ui.LutScreen
import com.nxwa.nxconnect.desktop.ui.NavTab
import com.nxwa.nxconnect.desktop.ui.NxColors
import com.nxwa.nxconnect.desktop.ui.NxConnectTheme
import com.nxwa.nxconnect.desktop.ui.SoundScreen
import com.nxwa.nxconnect.desktop.ui.StackScreen
import com.nxwa.nxconnect.desktop.ui.TetherScreen
import com.nxwa.nxconnect.remote.KeyMap
import org.jetbrains.skia.Image as SkiaImage

fun main() = application {
    val scope = rememberCoroutineScope()
    val state = remember { DesktopAppState(scope) }
    val appIcon = remember {
        runCatching {
            val bytes = DesktopAppState::class.java.getResourceAsStream("/app_icon.png")?.use { it.readBytes() }
                ?: return@runCatching null
            val img = SkiaImage.makeFromEncoded(bytes)
            try {
                BitmapPainter(img.toComposeImageBitmap())
            } finally {
                img.close()
            }
        }.getOrNull()
    }

    DisposableEffect(Unit) {
        onDispose { state.shutdown() }
    }

    Window(
        onCloseRequest = {
            state.shutdown()
            exitApplication()
        },
        icon = appIcon,
        title = "${state.strings.appTitle} — ${state.strings.appSubtitle}",
        state = rememberWindowState(width = 1280.dp, height = 820.dp),
        onPreviewKeyEvent = { ev ->
            if (state.selectedTab == NavTab.LIVE_VIEW && state.camera != null && ev.type == KeyEventType.KeyDown) {
                when (ev.key) {
                    Key.Spacebar -> { state.fireShutter(false); true }
                    Key.F -> { state.pressKey(KeyMap.S1); true }
                    Key.S -> { state.fireShutter(true); true }
                    Key.DirectionUp -> { state.pressKey(KeyMap.UP); true }
                    Key.DirectionDown -> { state.pressKey(KeyMap.DOWN); true }
                    Key.DirectionLeft -> { state.pressKey(KeyMap.LEFT); true }
                    Key.DirectionRight -> { state.pressKey(KeyMap.RIGHT); true }
                    Key.Enter -> { state.pressKey(KeyMap.OK); true }
                    Key.Escape -> { state.pressKey(KeyMap.MENU); true }
                    else -> false
                }
            } else {
                false
            }
        },
    ) {
        NxConnectTheme(mode = state.config.themeMode, systemDark = state.systemDark) {
            val s = state.strings
            val isZh = state.config.lang == AppLang.ZH
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                Row(modifier = Modifier.fillMaxSize()) {
                    // Left sidebar
                    Column(
                        modifier = Modifier
                            .width(224.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(14.dp),
                    ) {
                        Text(
                            s.appTitle,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            s.appSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(14.dp))

                        val connected = state.camera != null
                        val dotColor = if (connected) {
                            if (state.config.themeMode == ThemeMode.DARK || (state.config.themeMode == ThemeMode.SYSTEM && state.systemDark)) {
                                NxColors.OkDark
                            } else NxColors.OkLight
                        } else MaterialTheme.colorScheme.outline

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (connected) "${state.cameraInfo?.model ?: "NX500"} · ${state.camera?.ip}" else s.statusDisconnected,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }

                        Spacer(Modifier.height(16.dp))

                        SidebarButton(s.navConnect, NavTab.CONNECT, state.selectedTab == NavTab.CONNECT) {
                            state.selectedTab = NavTab.CONNECT
                        }
                        SidebarButton(s.navGallery, NavTab.GALLERY, state.selectedTab == NavTab.GALLERY) {
                            state.selectedTab = NavTab.GALLERY
                        }
                        SidebarButton(s.navLiveView, NavTab.LIVE_VIEW, state.selectedTab == NavTab.LIVE_VIEW) {
                            state.selectedTab = NavTab.LIVE_VIEW
                        }
                        SidebarButton(s.navTether, NavTab.TETHER, state.selectedTab == NavTab.TETHER) {
                            state.selectedTab = NavTab.TETHER
                        }
                        SidebarButton(if (isZh) "高感降噪" else "Denoise", NavTab.STACK, state.selectedTab == NavTab.STACK) {
                            state.selectedTab = NavTab.STACK
                        }
                        SidebarButton(s.navLut, NavTab.LUT, state.selectedTab == NavTab.LUT) {
                            state.selectedTab = NavTab.LUT
                        }
                        SidebarButton(s.navSound, NavTab.SOUND, state.selectedTab == NavTab.SOUND) {
                            state.selectedTab = NavTab.SOUND
                        }

                        Spacer(Modifier.weight(1f))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Spacer(Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            val nextTheme = when (state.config.themeMode) {
                                ThemeMode.SYSTEM -> ThemeMode.LIGHT
                                ThemeMode.LIGHT -> ThemeMode.DARK
                                ThemeMode.DARK -> ThemeMode.SYSTEM
                            }
                            val themeLabel = when (state.config.themeMode) {
                                ThemeMode.SYSTEM -> s.themeSystem
                                ThemeMode.LIGHT -> s.themeLight
                                ThemeMode.DARK -> s.themeDark
                            }
                            TextButton(onClick = { state.setTheme(nextTheme) }) {
                                Text(themeLabel, style = MaterialTheme.typography.labelMedium)
                            }
                            TextButton(
                                onClick = {
                                    state.setLang(if (state.config.lang == AppLang.EN) AppLang.ZH else AppLang.EN)
                                },
                            ) {
                                Text(
                                    if (state.config.lang == AppLang.EN) "中文" else "EN",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }

                    // Main content area
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(24.dp),
                    ) {
                        when (state.selectedTab) {
                            NavTab.CONNECT -> ConnectScreen(state)
                            NavTab.GALLERY -> GalleryScreen(state)
                            NavTab.LIVE_VIEW -> LiveViewScreen(state)
                            NavTab.TETHER -> TetherScreen(state)
                            NavTab.STACK -> StackScreen(state)
                            NavTab.LUT -> LutScreen(state)
                            NavTab.SOUND -> SoundScreen(state)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarButton(
    label: String,
    tab: NavTab,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val contentColor = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NavGlyph(tab = tab, tint = contentColor, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Zero-dependency minimal vector glyphs replacing the 37.8 MB material-icons-extended JAR. */
@Composable
private fun NavGlyph(tab: NavTab, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round)
        when (tab) {
            NavTab.CONNECT -> {
                drawArc(tint, startAngle = 215f, sweepAngle = 110f, useCenter = false, topLeft = Offset(w * 0.06f, h * 0.14f), size = Size(w * 0.88f, h * 0.88f), style = stroke)
                drawArc(tint, startAngle = 215f, sweepAngle = 110f, useCenter = false, topLeft = Offset(w * 0.24f, h * 0.34f), size = Size(w * 0.52f, h * 0.52f), style = stroke)
                drawCircle(tint, radius = w * 0.10f, center = Offset(w * 0.5f, h * 0.74f))
            }
            NavTab.GALLERY -> {
                val cell = w * 0.35f
                val r = CornerRadius(w * 0.07f, w * 0.07f)
                drawRoundRect(tint, Offset(w * 0.10f, h * 0.10f), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.55f, h * 0.10f), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.10f, h * 0.55f), Size(cell, cell), r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.55f, h * 0.55f), Size(cell, cell), r, style = stroke)
            }
            NavTab.LIVE_VIEW -> {
                drawRoundRect(tint, Offset(w * 0.10f, h * 0.20f), Size(w * 0.80f, h * 0.60f), CornerRadius(w * 0.10f, w * 0.10f), style = stroke)
                drawCircle(tint, radius = w * 0.16f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
            }
            NavTab.TETHER -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.14f), Offset(w * 0.5f, h * 0.64f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.32f, h * 0.46f), Offset(w * 0.5f, h * 0.65f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.68f, h * 0.46f), Offset(w * 0.5f, h * 0.65f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.16f, h * 0.82f), Offset(w * 0.84f, h * 0.82f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            NavTab.STACK -> {
                val p1 = Path().apply {
                    moveTo(w * 0.5f, h * 0.14f); lineTo(w * 0.88f, h * 0.34f)
                    lineTo(w * 0.5f, h * 0.54f); lineTo(w * 0.12f, h * 0.34f); close()
                }
                drawPath(p1, tint, style = stroke)
                val p2 = Path().apply {
                    moveTo(w * 0.12f, h * 0.54f); lineTo(w * 0.5f, h * 0.74f); lineTo(w * 0.88f, h * 0.54f)
                }
                drawPath(p2, tint, style = stroke)
                val p3 = Path().apply {
                    moveTo(w * 0.12f, h * 0.71f); lineTo(w * 0.5f, h * 0.90f); lineTo(w * 0.88f, h * 0.71f)
                }
                drawPath(p3, tint, style = stroke)
            }
            NavTab.LUT -> {
                drawCircle(tint, radius = w * 0.37f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawArc(tint, startAngle = -90f, sweepAngle = 180f, useCenter = true, topLeft = Offset(w * 0.13f, h * 0.13f), size = Size(w * 0.74f, h * 0.74f))
            }
            NavTab.SOUND -> {
                drawLine(tint, Offset(w * 0.22f, h * 0.36f), Offset(w * 0.22f, h * 0.64f), strokeWidth = stroke.width * 1.15f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.16f), Offset(w * 0.50f, h * 0.84f), strokeWidth = stroke.width * 1.15f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.78f, h * 0.32f), Offset(w * 0.78f, h * 0.68f), strokeWidth = stroke.width * 1.15f, cap = StrokeCap.Round)
            }
        }
    }
}
