/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.net.FirmwareProfile

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectScreen(state: DesktopAppState) {
    val s = state.strings
    val isZh = state.config.lang == AppLang.ZH
    var nicMenuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(s.connectHeading, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(s.connectDesc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box {
                        OutlinedButton(onClick = { nicMenuOpen = true }) {
                            Text("${s.nicLabel}: ${state.selectedNic?.label ?: s.nicAuto}")
                        }
                        DropdownMenu(expanded = nicMenuOpen, onDismissRequest = { nicMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(s.nicAuto) },
                                onClick = {
                                    state.selectNic(null)
                                    nicMenuOpen = false
                                },
                            )
                            state.nics.forEach { nic ->
                                DropdownMenuItem(
                                    text = { Text(nic.label) },
                                    onClick = {
                                        state.selectNic(nic)
                                        nicMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    OutlinedButton(onClick = { state.refreshNics() }) {
                        Text(s.nicRefresh)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = state.ipInput,
                        onValueChange = { state.ipInput = it },
                        label = { Text(s.cameraIpLabel) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = state.daemonPortInput,
                        onValueChange = { state.daemonPortInput = it },
                        label = { Text(s.daemonPortLabel) },
                        singleLine = true,
                        modifier = Modifier.width(130.dp),
                    )
                    OutlinedTextField(
                        value = state.cgiPortInput,
                        onValueChange = { state.cgiPortInput = it },
                        label = { Text(s.cgiPortLabel) },
                        singleLine = true,
                        modifier = Modifier.width(130.dp),
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { state.autoDetect() }, enabled = !state.isDiscovering) {
                        Text(s.autoDetect)
                    }
                    OutlinedButton(onClick = { state.connectManual() }, enabled = !state.isDiscovering) {
                        Text(s.connect)
                    }
                    if (state.camera != null) {
                        OutlinedButton(onClick = { state.disconnect() }) {
                            Text(s.disconnect)
                        }
                    }
                    if (state.isDiscovering) {
                        CircularProgressIndicator(modifier = Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                    }
                }

                if (state.statusMessage.isNotBlank()) {
                    Text(
                        state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    s.firewallHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        val cam = state.camera
        if (cam != null) {
            val profileLabel = when (state.firmwareProfile) {
                FirmwareProfile.PURE_REFRAME -> s.profilePureReframe
                FirmwareProfile.REFRAME_COMPANION -> s.profileReframeCompanion
                FirmwareProfile.PURE_METOL -> s.profilePureMetol
                FirmwareProfile.REFRAME_METOL -> s.profileReframeMetol
                FirmwareProfile.UNKNOWN -> s.profileLegacy
            }

            if (state.firmwareProfile == FirmwareProfile.PURE_REFRAME) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        s.reframeOnlyHint,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            if (state.firmwareProfile.hasLutConflictWarning) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        s.lutConflictBanner,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }

            // Full Camera Overview Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(s.cameraOverview, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${state.cameraInfo?.model ?: "NX500"} · $profileLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { state.refreshOverview() }) {
                                Text(s.refresh)
                            }
                            if (!cam.isReframeOnly) {
                                Button(onClick = { state.syncTime() }) {
                                    Text(s.syncTime)
                                }
                            }
                        }
                    }

                    val ov = state.overview
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        InfoPill(s.firmwareLabel, state.cameraInfo?.firmware ?: ov?.firmware ?: "—")
                        InfoPill(s.macLabel, state.cameraInfo?.mac ?: ov?.mac ?: "—")
                        InfoPill(
                            s.batteryLabel,
                            when {
                                ov?.batteryPercent != null && ov.batteryPercent!! >= 0 -> "${ov.batteryPercent}%"
                                ov?.batteryLevel != null -> "L${ov.batteryLevel}/4"
                                else -> "—"
                            },
                        )
                        InfoPill(
                            s.sdLabel,
                            when {
                                ov?.sdFreeText != null && ov.sdTotalText != null -> "${ov.sdFreeText} / ${ov.sdTotalText}"
                                ov?.sdFreeText != null -> ov.sdFreeText!!
                                else -> "—"
                            },
                        )
                        InfoPill(if (isZh) "运行时间" else "Uptime", ov?.uptime ?: "—")
                        InfoPill(if (isZh) "机身时间" else "Camera Clock", ov?.cameraTime ?: "—")
                        InfoPill(
                            if (isZh) "时钟偏差" else "Clock Drift",
                            ov?.timeDriftSeconds?.let { formatDrift(it, isZh) } ?: "—",
                        )
                        ov?.shellTransportText?.let { tr ->
                            InfoPill(if (isZh) "控制通道" else "Shell", tr)
                        }
                    }

                    val snap = state.capdtmSnapshot
                    if (snap != null && !snap.isEmpty) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (isZh) "拍摄参数 (capdtm)" else "Capture Parameters (capdtm)",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    snap.iso?.let { InfoPill("ISO", it.removePrefix("ISO_")) }
                                    snap.whiteBalance?.let { InfoPill(if (isZh) "白平衡" else "WB", it) }
                                    snap.metering?.let { InfoPill(if (isZh) "测光" else "Meter", it) }
                                    snap.driveMode?.let { InfoPill(if (isZh) "驱动" else "Drive", it) }
                                    snap.afMode?.let { InfoPill("AF", it) }
                                    snap.imageQuality?.let { InfoPill(if (isZh) "画质" else "Quality", it) }
                                }
                            }
                        }
                    }

                    val feats = cam.daemonCaps.shortFeatureList()
                    if (feats.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "v${cam.daemonCaps.version} (${cam.daemonCaps.daemon}): ${feats.joinToString(" · ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Camera Daemon v2 Management Card (hidden on Pure Reframe 8181)
            if (!cam.isReframeOnly) {
                val insp = state.daemonInspection
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    if (isZh) "守护进程 v2 管理" else "Camera Daemon v2 Management",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "v${cam.daemonCaps.version} · ${cam.daemonCaps.daemon} · env=${cam.daemonCaps.env}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            OutlinedButton(
                                onClick = { state.refreshDaemonInspection() },
                                enabled = !state.daemonBusy,
                            ) {
                                Text(if (isZh) "检测 SSH" else "Inspect SSH")
                            }
                        }

                        if (insp != null) {
                            Text(
                                buildString {
                                    append(if (isZh) "架构: " else "Arch: ")
                                    append(insp.arch ?: "—")
                                    append(" · ")
                                    append(if (isZh) "路径: " else "Path: ")
                                    append(insp.daemonPath ?: "—")
                                    append(" · ")
                                    append(if (isZh) "v1 备份: " else "v1 backup: ")
                                    append(if (insp.hasBackup) (if (isZh) "有" else "present") else (if (isZh) "无" else "none"))
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                onClick = { state.upgradeDaemonToV2() },
                                enabled = !state.daemonBusy && (insp == null || insp.canUpgrade),
                            ) {
                                Text(if (isZh) "一键升级至 v2" else "Upgrade to v2")
                            }
                            OutlinedButton(
                                onClick = { state.rollbackDaemonToV1() },
                                enabled = !state.daemonBusy && (insp?.canRestore == true),
                            ) {
                                Text(if (isZh) "回滚至 v1" else "Rollback to v1")
                            }
                            if (state.daemonBusy) {
                                CircularProgressIndicator(modifier = Modifier.height(18.dp).width(18.dp), strokeWidth = 2.dp)
                            }
                        }

                        if (state.daemonStatus.isNotBlank()) {
                            Text(
                                state.daemonStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatDrift(seconds: Long, isZh: Boolean): String {
    val abs = kotlin.math.abs(seconds)
    val sign = if (seconds > 0) "+" else if (seconds < 0) "-" else ""
    return when {
        abs < 5 -> if (isZh) "已同步" else "Synced"
        abs < 60 -> if (isZh) "${sign}${abs} 秒" else "${sign}${abs}s"
        abs < 3600 -> if (isZh) "${sign}${abs / 60} 分钟" else "${sign}${abs / 60}m"
        else -> if (isZh) "${sign}${abs / 3600} 小时" else "${sign}${abs / 3600}h"
    }
}

@Composable
private fun InfoPill(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}
