/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.desktop.transfer.TetherState
import com.nxwa.nxconnect.net.AutoTransferMode
import java.awt.Desktop
import java.io.File
import javax.swing.JFileChooser

@Composable
fun TetherScreen(state: DesktopAppState) {
    val s = state.strings
    val isZh = state.config.lang == AppLang.ZH
    val watching = state.tetherState != TetherState.IDLE

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(s.tetherHeading, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(s.tetherDesc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = state.config.downloadDir,
                        onValueChange = { state.setDownloadDir(it) },
                        label = { Text(s.hotFolderLabel) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            val chooser = JFileChooser(File(state.config.downloadDir)).apply {
                                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                            }
                            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                                state.setDownloadDir(chooser.selectedFile.absolutePath)
                            }
                        },
                    ) {
                        Text(s.chooseFolder)
                    }
                    OutlinedButton(onClick = { state.openDownloadFolder() }) {
                        Text(s.openFolder)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.tetherModeLabel, style = MaterialTheme.typography.labelLarge)
                    FilterChip(
                        selected = state.config.tetherMode == AutoTransferMode.JPG_ONLY,
                        onClick = { state.setTetherMode(AutoTransferMode.JPG_ONLY) },
                        label = { Text(s.modeJpgOnly) },
                    )
                    FilterChip(
                        selected = state.config.tetherMode == AutoTransferMode.JPG_AND_RAW,
                        onClick = { state.setTetherMode(AutoTransferMode.JPG_AND_RAW) },
                        label = { Text(s.modeJpgAndRaw) },
                    )
                    FilterChip(
                        selected = state.config.tetherMode == AutoTransferMode.PREVIEW_ONLY,
                        onClick = { state.setTetherMode(AutoTransferMode.PREVIEW_ONLY) },
                        label = { Text(s.modePreviewOnly) },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!watching) {
                        Button(
                            onClick = { state.startTether() },
                            enabled = state.camera != null,
                        ) {
                            Text(s.startTether)
                        }
                    } else {
                        OutlinedButton(onClick = { state.stopTether() }) {
                            Text(s.stopTether)
                        }
                    }
                    val stateLabel = when (state.tetherState) {
                        TetherState.IDLE -> s.tetherStateIdle
                        TetherState.CONNECTING -> s.tetherStateConnecting
                        TetherState.WATCHING_SSE -> s.tetherStateWatching
                        TetherState.WATCHING_POLLING -> s.tetherStatePolling
                    }
                    Text(
                        stateLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (watching) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Split bottom area: Latest Shot Live Preview (left) + Transfer Log (right)
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1.1f).fillMaxHeight(),
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (isZh) "最新传回预览" else "Latest Shot Preview",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val latest = state.latestTetherFile
                        if (latest != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            if (Desktop.isDesktopSupported() && latest.exists()) {
                                                Desktop.getDesktop().open(latest)
                                            }
                                        }
                                    },
                                ) {
                                    Text(if (isZh) "打开文件" else "Open File", style = MaterialTheme.typography.labelSmall)
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            if (latest.exists()) {
                                                val os = System.getProperty("os.name", "").lowercase()
                                                when {
                                                    os.contains("win") -> ProcessBuilder("explorer.exe", "/select,\"${latest.absolutePath}\"").start()
                                                    os.contains("mac") -> ProcessBuilder("open", "-R", latest.absolutePath).start()
                                                    else -> {
                                                        val parent = latest.parentFile
                                                        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN) && parent != null) {
                                                            Desktop.getDesktop().open(parent)
                                                        } else if (parent != null) {
                                                            ProcessBuilder("xdg-open", parent.absolutePath).start()
                                                        }
                                                    }
                                                }
                                            } else {
                                                state.openDownloadFolder()
                                            }
                                        }
                                    },
                                ) {
                                    val os = System.getProperty("os.name", "").lowercase()
                                    val revealLabel = when {
                                        isZh -> "定位文件"
                                        os.contains("win") -> "Open in Explorer"
                                        os.contains("mac") -> "Show in Finder"
                                        else -> "Open Folder"
                                    }
                                    Text(revealLabel, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerLow),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = state.latestTetherBitmap
                        val latest = state.latestTetherFile
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = latest?.name ?: "Latest shot",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                if (latest != null) latest.name else (if (isZh) "尚无新照片落盘" else "No shot received yet"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    val latest = state.latestTetherFile
                    if (latest != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                latest.name,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.height(0.dp))
                            Text(
                                state.latestTetherTime.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.weight(0.9f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(s.tetherLogTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(12.dp),
                ) {
                    if (state.tetherLog.isEmpty()) {
                        Text(s.tetherEmptyLog, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(state.tetherLog) { line ->
                                Text(line, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
