/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

private val PRESET_IDS = listOf(
    "slr_classic",
    "rangefinder",
    "mirrorless_crisp",
    "street_soft",
    "film_retro",
)

@Composable
fun SoundScreen(state: DesktopAppState) {
    val s = state.strings

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s.soundHeading, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(s.soundDesc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val st = state.soundState
                val summary = when {
                    st == null -> s.soundStateUnknown
                    st.customFormat != null -> s.soundCustomFmt.format(
                        st.customFormat!!.ext.uppercase(),
                        (st.customBytes / 1024L).coerceAtLeast(1L),
                    )
                    else -> s.soundStock
                }
                Text(summary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { state.loadSoundState() }, enabled = state.camera != null && !state.soundBusy) {
                        Text(s.soundLoadState)
                    }
                    OutlinedButton(onClick = { state.testSoundOnCamera() }, enabled = state.camera != null && !state.soundBusy) {
                        Text(s.soundTestCamera)
                    }
                    OutlinedButton(onClick = { state.resetSoundToStock() }, enabled = state.camera != null && !state.soundBusy) {
                        Text(s.soundResetStock)
                    }
                    OutlinedButton(
                        onClick = {
                            val dlg = FileDialog(null as Frame?, "Select .wav or .ogg", FileDialog.LOAD)
                            dlg.file = "*.wav;*.ogg"
                            dlg.isVisible = true
                            val dir = dlg.directory
                            val file = dlg.file
                            if (dir != null && file != null) {
                                state.importSoundFile(File(dir, file))
                            }
                        },
                        enabled = !state.soundBusy,
                    ) {
                        Text(s.soundPickFile)
                    }
                }

                if (st != null && st.binaryInstalled) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(s.soundEshutter, style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = st.running,
                            onCheckedChange = { state.setEshutterEnabled(it) },
                            enabled = !state.soundBusy,
                        )
                    }
                }

                if (state.soundStatus.isNotBlank()) {
                    Text(state.soundStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(s.soundOggNotice, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
        }

        Text(s.soundPresetsTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(PRESET_IDS) { id ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(s.presetName(id), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { state.previewPreset(id) }) { Text(s.soundPreviewLocal) }
                            Button(
                                onClick = { state.pushPreset(id) },
                                enabled = state.camera != null && !state.soundBusy,
                            ) {
                                Text(s.soundPushCamera)
                            }
                        }
                    }
                }
            }
        }
    }
}
