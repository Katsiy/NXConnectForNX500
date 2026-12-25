/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.desktop.stack.DesktopBurstPipeline
import com.nxwa.nxconnect.stack.GhostRejectionPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap as SkiaBitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.awt.image.BufferedImage
import java.io.File
import java.io.FilenameFilter
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.RootPaneContainer
import javax.swing.SwingUtilities
import kotlin.math.max
import kotlin.math.roundToInt

private class StackScreenController(
    private val scope: CoroutineScope,
    initialOutputDir: String,
) {
    val frames = mutableStateListOf<File>()
    var preset by mutableStateOf(GhostRejectionPreset.BALANCED)
    var autoAlign by mutableStateOf(true)
    var rejectBlurry by mutableStateOf(true)
    var outputDir by mutableStateOf(initialOutputDir)

    var isRunning by mutableStateOf(false)
    var phase by mutableStateOf<DesktopBurstPipeline.Phase?>(null)
    var stepDone by mutableIntStateOf(0)
    var stepTotal by mutableIntStateOf(0)
    var progress by mutableFloatStateOf(0f)

    var result by mutableStateOf<DesktopBurstPipeline.PipelineResult?>(null)
    var previewOutBitmap by mutableStateOf<ImageBitmap?>(null)
    var previewRefBitmap by mutableStateOf<ImageBitmap?>(null)
    var firstFramePreview by mutableStateOf<ImageBitmap?>(null)
    var showReference by mutableStateOf(false)
    var isHoldingCompare by mutableStateOf(false)

    var statusText by mutableStateOf("")
    var errorText by mutableStateOf("")
    var isDragOver by mutableStateOf(false)

    // Locked-zoom A/B comparison viewport state
    var zoom by mutableFloatStateOf(1f)
    var panX by mutableFloatStateOf(0f)
    var panY by mutableFloatStateOf(0f)

    private var job: Job? = null

    fun resetZoom() {
        zoom = 1f
        panX = 0f
        panY = 0f
    }

    fun addFiles(incoming: List<File>, isZh: Boolean, replaceExisting: Boolean = false) {
        val jpgs = incoming.filter { f ->
            f.isFile && f.name.lowercase(Locale.ROOT).let { it.endsWith(".jpg") || it.endsWith(".jpeg") }
        }.sortedBy { it.name.lowercase(Locale.ROOT) }

        if (jpgs.isEmpty()) {
            errorText = if (isZh) "请选择 JPG / JPEG 图像文件" else "Please choose JPG / JPEG image files"
            return
        }

        errorText = ""
        if (replaceExisting) {
            frames.clear()
        }
        val existingPaths = frames.map { it.absolutePath }.toMutableSet()
        var added = 0
        var truncated = false
        for (f in jpgs) {
            if (frames.size >= DesktopBurstPipeline.MAX_FRAMES) {
                truncated = true
                break
            }
            if (existingPaths.add(f.absolutePath)) {
                frames.add(f)
                added++
            }
        }
        if (truncated) {
            statusText = if (isZh) {
                "最多支持 ${DesktopBurstPipeline.MAX_FRAMES} 张连拍，已截断多余文件"
            } else {
                "Capped at ${DesktopBurstPipeline.MAX_FRAMES} burst frames"
            }
        } else if (added > 0) {
            statusText = if (isZh) {
                "已加载 ${frames.size} 张连拍帧"
            } else {
                "${frames.size} burst frame(s) queued"
            }
        }

        // Load quick thumbnail preview of first frame when no stacked result is shown
        if (result == null && frames.isNotEmpty()) {
            val first = frames[0]
            scope.launch(Dispatchers.IO) {
                val bmp = runCatching { loadQuickPreview(first, 1280) }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (result == null && frames.firstOrNull()?.absolutePath == first.absolutePath) {
                        firstFramePreview = bmp
                    }
                }
            }
        }
    }

    fun removeFrame(index: Int) {
        if (isRunning || index !in frames.indices) return
        frames.removeAt(index)
        if (frames.isEmpty()) {
            firstFramePreview = null
            result = null
            previewOutBitmap = null
            previewRefBitmap = null
        }
    }

    fun clearFrames() {
        if (isRunning) return
        frames.clear()
        firstFramePreview = null
        result = null
        previewOutBitmap = null
        previewRefBitmap = null
        errorText = ""
        statusText = ""
        resetZoom()
    }

    fun start(isZh: Boolean) {
        if (isRunning || frames.size < DesktopBurstPipeline.MIN_FRAMES) return
        val inputFiles = frames.toList()
        val outDirFile = File(outputDir.ifBlank { System.getProperty("user.home", ".") })
        val opts = DesktopBurstPipeline.Options(
            preset = preset,
            autoAlign = autoAlign,
            rejectBlurryFrames = rejectBlurry,
        )

        isRunning = true
        errorText = ""
        statusText = ""
        phase = DesktopBurstPipeline.Phase.ANALYZING
        stepDone = 0
        stepTotal = inputFiles.size
        progress = 0f

        job = scope.launch {
            try {
                val res = DesktopBurstPipeline.runAsync(
                    files = inputFiles,
                    outputDir = outDirFile,
                    options = opts,
                    onProgress = { ph, done, total, frac ->
                        scope.launch(Dispatchers.Main) {
                            phase = ph
                            stepDone = done
                            stepTotal = total
                            progress = frac
                        }
                    },
                )
                val outBmp = withContext(Dispatchers.Default) { res.previewOut?.toComposeBitmap() }
                val refBmp = withContext(Dispatchers.Default) { res.previewRef?.toComposeBitmap() }
                res.previewOut?.flush()
                res.previewRef?.flush()

                result = res
                previewOutBitmap = outBmp
                previewRefBitmap = refBmp
                showReference = false
                isHoldingCompare = false
                resetZoom()
                statusText = if (isZh) {
                    "已保存至 ${res.outputFile.name}"
                } else {
                    "Saved to ${res.outputFile.name}"
                }
            } catch (_: CancellationException) {
                statusText = if (isZh) "已取消合成" else "Stacking cancelled"
                phase = null
                progress = 0f
            } catch (e: Exception) {
                errorText = e.message ?: (if (isZh) "多帧合成失败" else "Burst stacking failed")
                phase = null
                progress = 0f
            } finally {
                isRunning = false
                job = null
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun openOutputFolder() {
        runCatching {
            val target = result?.outputFile?.parentFile ?: File(outputDir)
            if (!target.exists()) target.mkdirs()
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().open(target)
        }
    }

    fun dispose() {
        job?.cancel()
    }
}

@Composable
fun StackScreen(state: DesktopAppState) {
    val isZh = state.config.lang == AppLang.ZH
    val scope = rememberCoroutineScope()
    val controller = remember { StackScreenController(scope, state.config.downloadDir) }

    DisposableEffect(Unit) {
        onDispose { controller.dispose() }
    }

    // Attach Swing DropTarget on the active Compose Desktop window while this screen is shown
    DisposableEffect(Unit) {
        val window: Window? = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            ?: Window.getWindows().firstOrNull { it.isShowing }
        val targetComponent = (window as? RootPaneContainer)?.contentPane ?: window
        val prevDropTarget = targetComponent?.dropTarget

        if (targetComponent != null) {
            val listener = object : DropTargetAdapter() {
                override fun dragEnter(dtde: DropTargetDragEvent) {
                    if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        scope.launch(Dispatchers.Main) { controller.isDragOver = true }
                    } else {
                        dtde.rejectDrag()
                    }
                }

                override fun dragExit(dte: DropTargetEvent) {
                    scope.launch(Dispatchers.Main) { controller.isDragOver = false }
                }

                @Suppress("UNCHECKED_CAST")
                override fun drop(dtde: DropTargetDropEvent) {
                    var ok = false
                    try {
                        if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                            dtde.acceptDrop(DnDConstants.ACTION_COPY)
                            val dropped = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                            if (!dropped.isNullOrEmpty()) {
                                val expanded = ArrayList<File>()
                                for (f in dropped) {
                                    if (f.isDirectory) {
                                        f.listFiles()?.let { expanded.addAll(it) }
                                    } else {
                                        expanded.add(f)
                                    }
                                }
                                scope.launch(Dispatchers.Main) {
                                    controller.addFiles(expanded, isZh = state.config.lang == AppLang.ZH)
                                }
                                ok = true
                            }
                        } else {
                            dtde.rejectDrop()
                        }
                    } catch (_: Exception) {
                        ok = false
                    } finally {
                        scope.launch(Dispatchers.Main) { controller.isDragOver = false }
                        runCatching { dtde.dropComplete(ok) }
                    }
                }
            }
            targetComponent.dropTarget = DropTarget(targetComponent, DnDConstants.ACTION_COPY, listener, true)
        }

        onDispose {
            if (targetComponent != null) {
                runCatching { targetComponent.dropTarget = prevDropTarget }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ---- Left Control Rail ----
        Column(
            modifier = Modifier
                .width(340.dp)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (isZh) "多帧降噪合成" else "Burst Denoise Stacker",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (isZh) {
                        "离线流式 28MP 对齐融合，线性光域 YCbCr 抗鬼影，保留原始 EXIF"
                    } else {
                        "Offline 28MP strip alignment & linear YCbCr stacking with EXIF preserved"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Frame input & drop zone card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = if (controller.isDragOver) 2.dp else 1.dp,
                        color = if (controller.isDragOver) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                        shape = RoundedCornerShape(12.dp),
                    ),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (isZh) {
                                "连拍帧 (${controller.frames.size}/${DesktopBurstPipeline.MAX_FRAMES})"
                            } else {
                                "Frames (${controller.frames.size}/${DesktopBurstPipeline.MAX_FRAMES})"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = {
                                    pickBurstJpegs(isZh)?.let { picked ->
                                        controller.addFiles(picked, isZh = isZh)
                                    }
                                },
                                enabled = !controller.isRunning,
                            ) {
                                Text(if (isZh) "+ 添加" else "+ Add")
                            }
                            if (controller.frames.isNotEmpty()) {
                                TextButton(
                                    onClick = { controller.clearFrames() },
                                    enabled = !controller.isRunning,
                                ) {
                                    Text(if (isZh) "清空" else "Clear")
                                }
                            }
                        }
                    }

                    if (controller.frames.isEmpty()) {
                        Surface(
                            color = if (controller.isDragOver) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 20.dp, horizontal = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    if (isZh) "拖入 2–16 张 JPG 连拍照片" else "Drop 2–16 JPG burst frames here",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    if (isZh) "或点击上方「+ 添加」多选" else "Or click + Add to pick multiple files",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        val refIdx = controller.result?.stats?.referenceIndex
                        val rejectedSet = controller.result?.stats?.rejectedFrames?.toSet().orEmpty()
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height((controller.frames.size * 34).coerceIn(68, 170).dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(controller.frames, key = { _, f -> f.absolutePath }) { idx, file ->
                                val isRef = refIdx == idx
                                val isRej = idx in rejectedSet
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(
                                            when {
                                                isRef -> MaterialTheme.colorScheme.primaryContainer
                                                isRej -> MaterialTheme.colorScheme.errorContainer
                                                else -> MaterialTheme.colorScheme.surfaceContainerLow
                                            },
                                        )
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        "${idx + 1}.",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        file.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isRef) {
                                        BadgePill(
                                            if (isZh) "参考" else "REF",
                                            MaterialTheme.colorScheme.primary,
                                            MaterialTheme.colorScheme.onPrimary,
                                        )
                                    } else if (isRej) {
                                        BadgePill(
                                            if (isZh) "剔除" else "DROP",
                                            MaterialTheme.colorScheme.error,
                                            MaterialTheme.colorScheme.onError,
                                        )
                                    }
                                    Text(
                                        formatFileSize(file.length()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!controller.isRunning) {
                                        Text(
                                            text = "×",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .clickable { controller.removeFrame(idx) }
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Settings card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        if (isZh) "合成参数" else "Parameters",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (isZh) "自动对齐" else "Auto-align",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                if (isZh) "金字塔全局 + 局部 Tile 对齐" else "Pyramid global + local tile alignment",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = controller.autoAlign,
                            onCheckedChange = { controller.autoAlign = it },
                            enabled = !controller.isRunning,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (isZh) "自动剔除糊片" else "Reject blurry frames",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                if (isZh) "跳过锐度明显低于参考帧的抖动片" else "Skip frames far softer than reference",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = controller.rejectBlurry,
                            onCheckedChange = { controller.rejectBlurry = it },
                            enabled = !controller.isRunning,
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Text(
                        if (isZh) "抗鬼影 / 降噪强度" else "Ghost rejection / Denoise strength",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val presets = listOf(
                            GhostRejectionPreset.STATIC to (if (isZh) "静态强" else "Static"),
                            GhostRejectionPreset.BALANCED to (if (isZh) "均衡" else "Balanced"),
                            GhostRejectionPreset.MOVING to (if (isZh) "防鬼影" else "Moving"),
                        )
                        for ((preset, label) in presets) {
                            val selected = controller.preset == preset
                            if (selected) {
                                Button(
                                    onClick = { controller.preset = preset },
                                    enabled = !controller.isRunning,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { controller.preset = preset },
                                    enabled = !controller.isRunning,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(label, maxLines = 1, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    Text(
                        when (controller.preset) {
                            GhostRejectionPreset.STATIC -> if (isZh) {
                                "适合三脚架夜景、建筑、静物：降噪最强。"
                            } else {
                                "Best for tripod night scenes & still subjects: strongest denoise."
                            }
                            GhostRejectionPreset.BALANCED -> if (isZh) {
                                "兼顾高 ISO 降噪与轻微主体运动。"
                            } else {
                                "Balances high-ISO noise reduction with minor subject motion."
                            }
                            GhostRejectionPreset.MOVING -> if (isZh) {
                                "适合室内人像/走动主体：严格抑制拖影鬼影。"
                            } else {
                                "Strict motion rejection for portraits & moving subjects."
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (isZh) "输出目录" else "Save folder",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            controller.outputDir,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    pickDirectory(controller.outputDir, isZh)?.let {
                                        controller.outputDir = it.absolutePath
                                    }
                                },
                                enabled = !controller.isRunning,
                            ) {
                                Text(if (isZh) "选择目录…" else "Browse…")
                            }
                            OutlinedButton(onClick = { controller.openOutputFolder() }) {
                                Text(if (isZh) "打开" else "Open")
                            }
                        }
                    }
                }
            }

            // Start / Cancel + Progress
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (controller.isRunning) {
                    Button(
                        onClick = { controller.cancel() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isZh) "取消合成" else "Cancel")
                    }
                } else {
                    Button(
                        onClick = { controller.start(isZh) },
                        enabled = controller.frames.size >= DesktopBurstPipeline.MIN_FRAMES,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (isZh) {
                                "开始降噪合成 (${controller.frames.size} 张)"
                            } else {
                                "Start Stacking (${controller.frames.size} frames)"
                            },
                        )
                    }
                }
            }

            if (controller.isRunning || controller.phase != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { controller.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            phaseLabel(controller.phase, isZh),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val pct = (controller.progress * 100f).roundToInt().coerceIn(0, 100)
                        val stepInfo = if (controller.stepTotal > 0) {
                            "${controller.stepDone}/${controller.stepTotal} · $pct%"
                        } else {
                            "$pct%"
                        }
                        Text(
                            stepInfo,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (controller.errorText.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        controller.errorText,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            } else if (controller.statusText.isNotBlank()) {
                Text(
                    controller.statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Stats Card
            val res = controller.result
            if (res != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (isZh) "合成统计" else "Results",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        StatRow(
                            if (isZh) "最锐参考帧" else "Sharpest ref",
                            "#${res.stats.referenceIndex + 1} ${res.refFile.name}",
                        )
                        StatRow(
                            if (isZh) "分辨率" else "Resolution",
                            "${res.stats.width} × ${res.stats.height}" +
                                if (res.refIso > 0) " · ISO ${res.refIso}" else "",
                        )
                        StatRow(
                            if (isZh) "使用 / 剔除帧" else "Used / Rejected",
                            "${res.stats.usedFrames}/${res.stats.totalFrames}" +
                                if (res.stats.rejectedFrames.isNotEmpty()) {
                                    " (" + res.stats.rejectedFrames.joinToString { "#${it + 1}" } + ")"
                                } else {
                                    ""
                                },
                        )
                        StatRow(
                            if (isZh) "理论信噪比提升" else "Est. SNR gain",
                            String.format(Locale.US, "+%.1f dB", res.estimatedSnrGainDb),
                        )
                        StatRow(
                            if (isZh) "噪声 σ (参考 → 成片)" else "Noise σ (ref → out)",
                            String.format(Locale.US, "%.1f → %.1f", res.refNoiseSigma, res.outNoiseSigma),
                        )
                        StatRow(
                            if (isZh) "耗时" else "Elapsed",
                            String.format(Locale.US, "%.2f s", res.elapsedMs / 1000.0),
                        )
                        StatRow(
                            "EXIF APP1",
                            if (res.exifPreserved) {
                                if (isZh) "已保留 ✓" else "Preserved ✓"
                            } else {
                                if (isZh) "源无 EXIF" else "None on ref"
                            },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            res.outputFile.absolutePath,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        OutlinedButton(
                            onClick = { controller.openOutputFolder() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (isZh) "打开输出目录" else "Open Output Folder")
                        }
                    }
                }
            }
        }

        // ---- Right Locked-Zoom A/B Comparison Viewer ----
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF0E0E10),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .border(
                    width = if (controller.isDragOver) 2.dp else 1.dp,
                    color = if (controller.isDragOver) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                    shape = RoundedCornerShape(14.dp),
                ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                val hasResult = controller.previewOutBitmap != null && controller.previewRefBitmap != null
                val displayingRef = hasResult && (controller.showReference || controller.isHoldingCompare)

                // Top A/B toolbar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF18181B))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BadgePill(
                            text = when {
                                !hasResult -> if (isZh) "预览" else "PREVIEW"
                                displayingRef -> if (isZh) "参考原片" else "REFERENCE"
                                else -> if (isZh) "降噪成片" else "STACKED"
                            },
                            bg = when {
                                !hasResult -> Color(0xFF2E2E34)
                                displayingRef -> Color(0xFF925E12)
                                else -> Color(0xFF177549)
                            },
                            fg = Color.White,
                        )
                        if (hasResult) {
                            // Toggle A/B button
                            OutlinedButton(
                                onClick = { controller.showReference = !controller.showReference },
                            ) {
                                Text(
                                    if (controller.showReference) {
                                        if (isZh) "⇄ 切换成片" else "⇄ Show Stacked"
                                    } else {
                                        if (isZh) "⇄ 切换原片" else "⇄ Show Ref"
                                    },
                                    color = Color.White,
                                )
                            }
                            // Press-and-hold Original compare button
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = if (controller.isHoldingCompare) {
                                    Color(0xFFB34F22)
                                } else {
                                    Color(0xFF2C2C33)
                                },
                                modifier = Modifier.pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        controller.isHoldingCompare = true
                                        try {
                                            waitForUpOrCancellation()
                                        } finally {
                                            controller.isHoldingCompare = false
                                        }
                                    }
                                },
                            ) {
                                Text(
                                    if (isZh) "按住对比原片" else "Hold: Original",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${(controller.zoom * 100f).roundToInt()}%",
                            color = Color(0xFFD4D4D8),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        OutlinedButton(
                            onClick = {
                                controller.zoom = (controller.zoom / 1.25f).coerceIn(1f, 8f)
                                if (controller.zoom == 1f) {
                                    controller.panX = 0f
                                    controller.panY = 0f
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("−", color = Color.White)
                        }
                        OutlinedButton(
                            onClick = {
                                controller.zoom = (controller.zoom * 1.25f).coerceIn(1f, 8f)
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("+", color = Color.White)
                        }
                        OutlinedButton(
                            onClick = { controller.resetZoom() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(if (isZh) "重置" else "Reset", color = Color.White)
                        }
                    }
                }

                // Image viewport with locked mouse-wheel zoom & drag pan
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.type == PointerEventType.Scroll) {
                                        val delta = ev.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                        if (delta != 0f) {
                                            val factor = if (delta < 0f) 1.18f else (1f / 1.18f)
                                            val next = (controller.zoom * factor).coerceIn(1f, 8f)
                                            controller.zoom = next
                                            if (next <= 1.001f) {
                                                controller.zoom = 1f
                                                controller.panX = 0f
                                                controller.panY = 0f
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                if (controller.zoom > 1f) {
                                    change.consume()
                                    controller.panX += dragAmount.x
                                    controller.panY += dragAmount.y
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val activeBitmap: ImageBitmap? = when {
                        hasResult && displayingRef -> controller.previewRefBitmap
                        hasResult -> controller.previewOutBitmap
                        else -> controller.firstFramePreview
                    }

                    if (activeBitmap != null) {
                        Image(
                            bitmap = activeBitmap,
                            contentDescription = if (displayingRef) "Reference frame" else "Stacked result",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer(
                                    scaleX = controller.zoom,
                                    scaleY = controller.zoom,
                                    translationX = controller.panX,
                                    translationY = controller.panY,
                                ),
                        )

                        // Bottom corner overlay label
                        val res = controller.result
                        val hintText = when {
                            res != null && displayingRef -> {
                                if (isZh) {
                                    "参考原片 #${res.stats.referenceIndex + 1} · 滚轮缩放 / 拖动平移（视角锁定）"
                                } else {
                                    "Reference #${res.stats.referenceIndex + 1} · Wheel zoom / drag pan (locked)"
                                }
                            }
                            res != null -> {
                                if (isZh) {
                                    "降噪成片 (${res.stats.usedFrames} 帧) · 滚轮缩放 / 拖动平移（视角锁定）"
                                } else {
                                    "Stacked (${res.stats.usedFrames} frames) · Wheel zoom / drag pan (locked)"
                                }
                            }
                            else -> {
                                if (isZh) {
                                    "第 1 帧预览 · 点击「开始降噪合成」生成对比"
                                } else {
                                    "Frame #1 preview · Start stacking for A/B compare"
                                }
                            }
                        }
                        Surface(
                            color = Color(0xBB000000),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(12.dp),
                        ) {
                            Text(
                                hintText,
                                color = Color(0xFFE4E4E7),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (isZh) "锁定缩放 A/B 对比视图" else "Locked-Zoom A/B Comparison",
                                color = Color(0xFFE4E4E7),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                if (isZh) {
                                    "拖入或选择 2–16 张 JPG 连拍照片后开始合成"
                                } else {
                                    "Drop or add 2–16 JPG burst frames and click Start Stacking"
                                },
                                color = Color(0xFFA1A1AA),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, bg: Color, fg: Color) {
    Surface(color = bg, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            value,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun phaseLabel(phase: DesktopBurstPipeline.Phase?, isZh: Boolean): String = when (phase) {
    DesktopBurstPipeline.Phase.ANALYZING -> if (isZh) "正在评估锐度与噪点…" else "Analyzing sharpness & noise…"
    DesktopBurstPipeline.Phase.ALIGNING -> if (isZh) "正在对齐帧与局部块…" else "Aligning frames & tiles…"
    DesktopBurstPipeline.Phase.MERGING -> if (isZh) "正在线性光域分带融合…" else "Merging strips in linear YCbCr…"
    DesktopBurstPipeline.Phase.ENCODING -> if (isZh) "正在编码 JPEG 并写入 EXIF…" else "Encoding JPEG & splicing EXIF…"
    DesktopBurstPipeline.Phase.SAVING -> if (isZh) "正在原子写入文件…" else "Saving atomically…"
    DesktopBurstPipeline.Phase.DONE -> if (isZh) "合成完成" else "Complete"
    null -> ""
}

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> String.format(Locale.US, "%d KB", bytes / 1024L)
    else -> "$bytes B"
}

private fun pickBurstJpegs(isZh: Boolean): List<File>? {
    val parent = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow as? Frame
    val dialog = FileDialog(
        parent,
        if (isZh) "选择 2–16 张连拍 JPG" else "Select 2–16 Burst JPG Frames",
        FileDialog.LOAD,
    )
    dialog.isMultipleMode = true
    dialog.filenameFilter = FilenameFilter { _, name ->
        val low = name.lowercase(Locale.ROOT)
        low.endsWith(".jpg") || low.endsWith(".jpeg")
    }
    dialog.file = "*.jpg;*.jpeg"
    dialog.isVisible = true
    val files = dialog.files
    return files?.takeIf { it.isNotEmpty() }?.toList()
}

private fun pickDirectory(currentDir: String, isZh: Boolean): File? {
    var picked: File? = null
    val choose = {
        val chooser = JFileChooser(File(currentDir).takeIf { it.exists() }).apply {
            dialogTitle = if (isZh) "选择输出目录" else "Choose Output Folder"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        val res = chooser.showOpenDialog(KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow)
        if (res == JFileChooser.APPROVE_OPTION) {
            picked = chooser.selectedFile
        }
    }
    if (SwingUtilities.isEventDispatchThread()) {
        choose()
    } else {
        SwingUtilities.invokeAndWait(choose)
    }
    return picked
}

private fun loadQuickPreview(file: File, maxEdge: Int): ImageBitmap? {
    val iis = ImageIO.createImageInputStream(file) ?: return null
    iis.use { stream ->
        val readers = ImageIO.getImageReaders(stream)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(stream, true, true)
            val w = reader.getWidth(0)
            val h = reader.getHeight(0)
            var sub = 1
            var longest = max(w, h)
            while (longest / 2 >= maxEdge) {
                sub *= 2
                longest /= 2
            }
            val param = reader.defaultReadParam
            if (sub > 1) param.setSourceSubsampling(sub, sub, 0, 0)
            val img = reader.read(0, param)
            return try {
                img.toComposeBitmap()
            } finally {
                img.flush()
            }
        } finally {
            reader.dispose()
        }
    }
}

private fun BufferedImage.toComposeBitmap(): ImageBitmap {
    val w = width
    val h = height
    val argb = IntArray(w * h)
    getRGB(0, 0, w, h, argb, 0, w)
    val bytes = ByteArray(w * h * 4)
    var bi = 0
    for (i in argb.indices) {
        val p = argb[i]
        bytes[bi++] = (p and 0xFF).toByte()           // B
        bytes[bi++] = ((p ushr 8) and 0xFF).toByte()  // G
        bytes[bi++] = ((p ushr 16) and 0xFF).toByte() // R
        bytes[bi++] = 0xFF.toByte()                   // A
    }
    val skiaBmp = SkiaBitmap()
    skiaBmp.allocPixels(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE))
    skiaBmp.installPixels(skiaBmp.imageInfo, bytes, w * 4)
    return skiaBmp.asComposeImageBitmap()
}
