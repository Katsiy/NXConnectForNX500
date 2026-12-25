/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: MITNC-1.0
 */
package com.nxwa.nxconnect.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nxwa.nxconnect.desktop.lut.DesktopLutStudio
import com.nxwa.nxconnect.desktop.prefs.AppLang
import com.nxwa.nxconnect.lut.NxLutRepo
import com.nxwa.nxconnect.net.FirmwareProfile
import com.nxwa.nxconnect.net.NxCamera
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.io.File
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class LutStudioTab {
    STANDARD, FAVORITES, VLOG, TRASH
}

private data class PreviewSelection(
    val label: String,
    val sourceKind: String, // "camera" | "import"
    val domain: NxLutRepo.Domain,
    val slotBytes: ByteArray,
    val cameraItem: NxLutRepo.LutItem? = null,
)

private class LutStudioController(
    private val scope: CoroutineScope,
    private val isZhProvider: () -> Boolean,
) {
    val slotCache = DesktopLutStudio.LutSlotCache(maxEntries = 64)

    var previewSource by mutableStateOf(DesktopLutStudio.createSamplePhoto())
    var renderedBitmap by mutableStateOf<ImageBitmap?>(null)
    var previewSelection by mutableStateOf<PreviewSelection?>(null)

    var strengthPct by mutableIntStateOf(100)
    var holdingOriginal by mutableStateOf(false)
    var toggleOriginal by mutableStateOf(false)

    var cameraState by mutableStateOf<NxLutRepo.CameraLutState?>(null)
    var stockA17Bytes by mutableStateOf<ByteArray?>(null)
    var cacheVersion by mutableIntStateOf(0)
    var currentTab by mutableStateOf(LutStudioTab.STANDARD)
    var searchQuery by mutableStateOf("")

    var busy by mutableStateOf(false)
    var previewLoading by mutableStateOf(false)
    var statusMessage by mutableStateOf("")
    var statusIsError by mutableStateOf(false)

    // Staged local .cube / .bin import (allows instant live preview + editing name before upload)
    var pendingImport by mutableStateOf<DesktopLutStudio.ImportedLut?>(null)
    var importNameInput by mutableStateOf("")
    var importDomain by mutableStateOf(NxLutRepo.Domain.STANDARD)

    // Trash confirmation
    var pendingTrashItem by mutableStateOf<NxLutRepo.LutItem?>(null)

    private var activeCamera: NxCamera? = null
    private var renderJob: Job? = null
    private var fetchSlotJob: Job? = null
    private var loadStateJob: Job? = null

    private fun tr(en: String, zh: String): String = if (isZhProvider()) zh else en

    private fun setOk(msg: String) {
        statusMessage = msg
        statusIsError = false
    }

    private fun setErr(msg: String) {
        statusMessage = msg
        statusIsError = true
    }

    fun attachCamera(camera: NxCamera?) {
        if (activeCamera === camera) return
        activeCamera = camera
        loadStateJob?.cancel()
        fetchSlotJob?.cancel()
        cameraState = null
        stockA17Bytes = null
        if (camera != null) {
            stockA17Bytes = slotCache.getStock(camera.ip)
            refreshCameraState(camera, forceReloadStock = false)
        } else {
            if (previewSelection?.sourceKind == "camera") {
                previewSelection = null
                renderedBitmap = null
            }
        }
    }

    fun refreshCameraState(camera: NxCamera, forceReloadStock: Boolean = false) {
        loadStateJob?.cancel()
        busy = true
        loadStateJob = scope.launch {
            try {
                if (forceReloadStock) {
                    slotCache.clearForCamera(camera.ip)
                    cacheVersion++
                    stockA17Bytes = null
                }
                val loaded = NxLutRepo.loadState(camera.ip, camera = camera)
                if (activeCamera !== camera) return@launch
                cameraState = loaded
                val loadErr = loaded.error
                if (loadErr != null) {
                    setErr(loadErr)
                } else if (!loaded.supported) {
                    setOk(tr("Metol LUT engine not found on camera.", "当前相机未检测到 Metol LUT 引擎。"))
                } else {
                    setOk(
                        tr(
                            "Loaded ${loaded.standard.size} standard, ${loaded.vlog.size} V-Log, ${loaded.trashFiles.size} trash.",
                            "已加载：标准 ${loaded.standard.size} · V-Log ${loaded.vlog.size} · 回收站 ${loaded.trashFiles.size}",
                        ),
                    )
                    // Load factory _stock_A17.bin once for accurate strength anchor
                    if (loaded.stockPresent && stockA17Bytes == null) {
                        val cached = slotCache.getStock(camera.ip)
                        if (cached != null) {
                            stockA17Bytes = cached
                        } else {
                            val fetched = NxLutRepo.downloadStockA17(camera.ip, camera = camera)
                            if (fetched != null && activeCamera === camera) {
                                slotCache.putStock(camera.ip, fetched)
                                stockA17Bytes = fetched
                                triggerRender()
                            }
                        }
                    }
                    // Keep active preview synced if none selected yet
                    if (previewSelection == null && pendingImport == null) {
                        val activeName = loaded.activeBaseName
                        val initial = loaded.standard.firstOrNull { it.name == activeName }
                            ?: loaded.vlog.firstOrNull { it.name == activeName }
                        if (initial != null) {
                            previewCameraLut(camera, initial)
                        }
                    }
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Failed to load LUT list", "读取 LUT 列表失败"))
            } finally {
                busy = false
            }
        }
    }

    fun selectSamplePhoto() {
        previewSource = DesktopLutStudio.createSamplePhoto()
        triggerRender()
        setOk(tr("Loaded built-in sample chart.", "已切换至内置测试样图。"))
    }

    fun loadLocalPhoto(file: File) {
        previewLoading = true
        scope.launch {
            try {
                previewSource = DesktopLutStudio.loadLocalPhoto(file)
                triggerRender()
                setOk(tr("Preview photo: ${file.name}", "已加载预览图：${file.name}"))
            } catch (e: Exception) {
                setErr(e.message ?: tr("Failed to open image", "无法打开图片"))
            } finally {
                previewLoading = false
            }
        }
    }

    fun loadCameraThumbnail(camera: NxCamera) {
        previewLoading = true
        scope.launch {
            try {
                val src = DesktopLutStudio.fetchCameraThumbnail(camera)
                previewSource = src
                triggerRender()
                setOk(tr("Loaded camera thumbnail: ${src.label}", "已拉取相机缩略图：${src.label}"))
            } catch (e: Exception) {
                setErr(e.message ?: tr("Failed to fetch camera thumbnail", "拉取相机缩略图失败"))
            } finally {
                previewLoading = false
            }
        }
    }

    fun updateStrength(pct: Int) {
        val clamped = pct.coerceIn(0, 100)
        if (strengthPct == clamped) return
        strengthPct = clamped
        triggerRender()
    }

    fun previewCameraLut(camera: NxCamera, item: NxLutRepo.LutItem) {
        fetchSlotJob?.cancel()
        val cached = slotCache.getSlot(camera.ip, item.domain, item.name)
        if (cached != null) {
            pendingImport = null
            previewSelection = PreviewSelection(
                label = item.name,
                sourceKind = "camera",
                domain = item.domain,
                slotBytes = cached,
                cameraItem = item,
            )
            triggerRender()
            return
        }

        previewLoading = true
        fetchSlotJob = scope.launch {
            try {
                val bytes = NxLutRepo.downloadLutSlot(
                    ip = camera.ip,
                    name = item.name,
                    domain = item.domain,
                    camera = camera,
                )
                slotCache.putSlot(camera.ip, item.domain, item.name, bytes)
                cacheVersion++
                if (activeCamera !== camera) return@launch
                pendingImport = null
                previewSelection = PreviewSelection(
                    label = item.name,
                    sourceKind = "camera",
                    domain = item.domain,
                    slotBytes = bytes,
                    cameraItem = item,
                )
                triggerRender()
                setOk(tr("Previewing ${item.name} (cached)", "正在预览 ${item.name}（已缓存）"))
            } catch (e: Exception) {
                setErr(e.message ?: tr("Failed to download ${item.name}", "下载 ${item.name} 失败"))
            } finally {
                previewLoading = false
            }
        }
    }

    fun importLocalLutFile(file: File) {
        previewLoading = true
        scope.launch {
            try {
                val compiled = DesktopLutStudio.parseAndCompileFile(file)
                pendingImport = compiled
                importNameInput = compiled.suggestedName
                importDomain = if (currentTab == LutStudioTab.VLOG) {
                    NxLutRepo.Domain.VLOG
                } else {
                    NxLutRepo.Domain.STANDARD
                }
                previewSelection = PreviewSelection(
                    label = compiled.suggestedName,
                    sourceKind = "import",
                    domain = importDomain,
                    slotBytes = compiled.slotBytes,
                )
                toggleOriginal = false
                triggerRender()
                setOk(
                    tr(
                        "Compiled ${file.name} (${compiled.format}) — review name & upload.",
                        "已编译 ${file.name}（${compiled.format}）— 可预览效果并编辑名称后上传。",
                    ),
                )
            } catch (e: Exception) {
                setErr(e.message ?: tr("Failed to parse LUT file", "解析 LUT 文件失败"))
            } finally {
                previewLoading = false
            }
        }
    }

    fun discardPendingImport() {
        pendingImport = null
        if (previewSelection?.sourceKind == "import") {
            previewSelection = null
            renderedBitmap = null
        }
    }

    fun uploadPendingImport(camera: NxCamera, applyAfter: Boolean) {
        val imp = pendingImport ?: return
        val name = importNameInput.trim()
        if (!DesktopLutStudio.isValidImportName(name)) {
            setErr(
                tr(
                    "Invalid name: use 1–24 ASCII chars (A-Z, a-z, 0-9, _, -), not starting with _ or .",
                    "名称无效：需为 1–24 位 ASCII 字符（字母/数字/_/-），且不能以 _ 或 . 开头。",
                ),
            )
            return
        }
        val domain = importDomain
        busy = true
        scope.launch {
            try {
                val res = DesktopLutStudio.uploadImportedLut(camera, name, imp.slotBytes, domain)
                if (!res.ok) {
                    setErr(res.message)
                    return@launch
                }
                slotCache.putSlot(camera.ip, domain, name, imp.slotBytes)
                cacheVersion++
                pendingImport = null
                var finalMsg = tr("Uploaded $name to camera.", "已上传 $name 到相机。")
                if (applyAfter) {
                    val appRes = NxLutRepo.apply(camera.ip, name, strengthPct = strengthPct, camera = camera)
                    finalMsg = if (appRes.ok) {
                        tr("Uploaded & applied $name ($strengthPct%).", "已上传并应用 $name（$strengthPct%）。")
                    } else {
                        tr("Uploaded $name, but apply failed: ${appRes.message}", "已上传 $name，但应用失败：${appRes.message}")
                    }
                }
                val loaded = NxLutRepo.loadState(camera.ip, camera = camera)
                if (activeCamera === camera) {
                    cameraState = loaded
                    val item = (if (domain == NxLutRepo.Domain.VLOG) loaded.vlog else loaded.standard)
                        .firstOrNull { it.name == name }
                    previewSelection = PreviewSelection(
                        label = name,
                        sourceKind = "camera",
                        domain = domain,
                        slotBytes = imp.slotBytes,
                        cameraItem = item,
                    )
                    currentTab = if (domain == NxLutRepo.Domain.VLOG) LutStudioTab.VLOG else LutStudioTab.STANDARD
                }
                setOk(finalMsg)
            } catch (e: Exception) {
                setErr(e.message ?: tr("Upload failed", "上传失败"))
            } finally {
                busy = false
            }
        }
    }

    fun applyLut(camera: NxCamera, name: String) {
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.apply(camera.ip, name, strengthPct = strengthPct, camera = camera)
                if (res.ok) {
                    setOk(tr("Applied $name ($strengthPct%).", "已应用 $name（$strengthPct%）。"))
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Apply failed", "应用失败"))
            } finally {
                busy = false
            }
        }
    }

    fun resetToStock(camera: NxCamera) {
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.off(camera.ip, camera = camera)
                if (res.ok) {
                    setOk(tr("LUT disabled (restored to stock).", "已关闭 LUT（恢复原厂色彩）。"))
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Reset failed", "恢复失败"))
            } finally {
                busy = false
            }
        }
    }

    fun toggleFavorite(camera: NxCamera, item: NxLutRepo.LutItem) {
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.toggleFav(camera.ip, item.name, camera = camera)
                if (res.ok) {
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                    setOk(
                        if (item.favorite) tr("Removed ★ ${item.name}", "已取消收藏 ${item.name}")
                        else tr("Favorited ★ ${item.name}", "已收藏 ${item.name}"),
                    )
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Favorite toggle failed", "收藏操作失败"))
            } finally {
                busy = false
            }
        }
    }

    fun moveItem(camera: NxCamera, item: NxLutRepo.LutItem, direction: String) {
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.move(camera.ip, item.name, direction, camera = camera)
                if (res.ok) {
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Reorder failed", "排序失败"))
            } finally {
                busy = false
            }
        }
    }

    fun confirmTrash(camera: NxCamera, item: NxLutRepo.LutItem) {
        pendingTrashItem = null
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.trash(camera.ip, item.name, camera = camera)
                if (res.ok) {
                    slotCache.invalidateSlot(camera.ip, item.domain, item.name)
                    cacheVersion++
                    if (previewSelection?.label == item.name && previewSelection?.sourceKind == "camera") {
                        previewSelection = null
                        renderedBitmap = null
                    }
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                    setOk(tr("Moved ${item.name} to Trash.", "已将 ${item.name} 移至回收站。"))
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Delete failed", "删除失败"))
            } finally {
                busy = false
            }
        }
    }

    fun restoreFromTrash(camera: NxCamera, fileName: String) {
        busy = true
        scope.launch {
            try {
                val res = NxLutRepo.restoreFromTrash(camera.ip, fileName, camera = camera)
                if (res.ok) {
                    cameraState = NxLutRepo.loadState(camera.ip, camera = camera)
                    setOk(tr("Restored $fileName.", "已还原 $fileName。"))
                } else {
                    setErr(res.message)
                }
            } catch (e: Exception) {
                setErr(e.message ?: tr("Restore failed", "还原失败"))
            } finally {
                busy = false
            }
        }
    }

    private fun triggerRender() {
        val sel = previewSelection ?: run {
            renderedBitmap = null
            return
        }
        val src = previewSource
        val pct = strengthPct
        val stock = stockA17Bytes

        renderJob?.cancel()
        renderJob = scope.launch {
            val bmp = DesktopLutStudio.renderPreview(
                source = src,
                slotBytes = sel.slotBytes,
                strengthPercent = pct,
                stockBaseSlot = stock,
                dstBuffer = null,
            )
            ensureActive()
            renderedBitmap = bmp
        }
    }

    fun dispose() {
        renderJob?.cancel()
        fetchSlotJob?.cancel()
        loadStateJob?.cancel()
    }
}

@Composable
fun LutScreen(state: DesktopAppState) {
    val isZh = state.config.lang == AppLang.ZH
    val scope = rememberCoroutineScope()
    val controller = remember { LutStudioController(scope) { state.config.lang == AppLang.ZH } }
    var isDraggingOver by remember { mutableStateOf(false) }

    LaunchedEffect(state.camera) {
        controller.attachCamera(state.camera)
    }

    DisposableEffect(Unit) {
        onDispose { controller.dispose() }
    }

    // Attach Swing DropTarget on the active ComposeWindow so dragging .cube/.bin/.jpg/.png works cleanly
    DisposableEffect(Unit) {
        val targetWindow: Window? = Window.getWindows().firstOrNull { it.isShowing && it.isActive }
            ?: Window.getWindows().firstOrNull { it.isShowing }
        val dropComponent = (targetWindow as? JFrame)?.contentPane ?: targetWindow
        val previousDropTarget = dropComponent?.dropTarget

        if (dropComponent != null) {
            val listener = object : DropTargetAdapter() {
                private fun hasFileList(dtde: DropTargetDragEvent): Boolean =
                    dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)

                override fun dragEnter(dtde: DropTargetDragEvent) {
                    if (hasFileList(dtde)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        SwingUtilities.invokeLater { isDraggingOver = true }
                    } else {
                        dtde.rejectDrag()
                    }
                }

                override fun dragOver(dtde: DropTargetDragEvent) {
                    if (hasFileList(dtde)) {
                        dtde.acceptDrag(DnDConstants.ACTION_COPY)
                        if (!isDraggingOver) SwingUtilities.invokeLater { isDraggingOver = true }
                    } else {
                        dtde.rejectDrag()
                    }
                }

                override fun dragExit(dte: DropTargetEvent) {
                    SwingUtilities.invokeLater { isDraggingOver = false }
                }

                override fun drop(dtde: DropTargetDropEvent) {
                    var accepted = false
                    var completed = false
                    try {
                        if (!dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                            dtde.rejectDrop()
                            return
                        }
                        dtde.acceptDrop(DnDConstants.ACTION_COPY)
                        accepted = true
                        @Suppress("UNCHECKED_CAST")
                        val files = dtde.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                        val lutFile = files?.firstOrNull {
                            it.extension.lowercase() in setOf("cube", "bin")
                        }
                        val imgFile = files?.firstOrNull {
                            it.extension.lowercase() in setOf("jpg", "jpeg", "png")
                        }
                        when {
                            lutFile != null -> {
                                scope.launch { controller.importLocalLutFile(lutFile) }
                                completed = true
                            }
                            imgFile != null -> {
                                scope.launch { controller.loadLocalPhoto(imgFile) }
                                completed = true
                            }
                        }
                    } catch (_: Exception) {
                        completed = false
                    } finally {
                        SwingUtilities.invokeLater { isDraggingOver = false }
                        if (accepted) {
                            dtde.dropComplete(completed)
                        }
                    }
                }
            }
            dropComponent.dropTarget = DropTarget(dropComponent, DnDConstants.ACTION_COPY, listener, true)
        }

        onDispose {
            if (dropComponent != null) {
                dropComponent.dropTarget = previousDropTarget
            }
        }
    }

    val camera = state.camera

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Heading
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isZh) "LUT 工坊" else "LUT Studio",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (isZh) {
                        "实时预览 17³ CrCbY 效果，导入并编译 .cube / .bin，管理相机 Standard / V-Log / 回收站。"
                    } else {
                        "Real-time 17³ CrCbY preview, .cube / .bin compiler & upload, and full Standard / V-Log / Trash management."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Reframe + Metol LUT conflict banner
        if (state.firmwareProfile == FirmwareProfile.REFRAME_METOL) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (isZh) {
                        "⚠ 检测到 Reframe 与 Metol 同时存在：请勿同时开启 Reframe Picture Wizard LUT 与 Metol LUT，避免色彩叠加异常。"
                    } else {
                        "⚠ Reframe & Metol both detected: avoid stacking Reframe Picture Wizard LUT and Metol LUT at the same time."
                    },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }

        // Main Split Layout
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // LEFT: Real-time LUT preview canvas + controls
            PreviewPane(
                modifier = Modifier.weight(1.18f).fillMaxHeight(),
                controller = controller,
                camera = camera,
                isZh = isZh,
                isDraggingOver = isDraggingOver,
            )

            // RIGHT: Library tabs, search, actions, import card
            LibraryPane(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                controller = controller,
                camera = camera,
                isZh = isZh,
            )
        }
    }

    // Trash confirmation dialog
    val toTrash = controller.pendingTrashItem
    if (toTrash != null && camera != null) {
        AlertDialog(
            onDismissRequest = { controller.pendingTrashItem = null },
            title = { Text(if (isZh) "移至回收站？" else "Move to Trash?") },
            text = {
                Text(
                    if (isZh) {
                        "将「${toTrash.name}」移至相机回收站（_trash/），之后可随时还原。"
                    } else {
                        "Move \"${toTrash.name}\" to camera Trash (_trash/)? You can restore it anytime."
                    },
                )
            },
            confirmButton = {
                Button(
                    onClick = { controller.confirmTrash(camera, toTrash) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(if (isZh) "移至回收站" else "Move to Trash")
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.pendingTrashItem = null }) {
                    Text(if (isZh) "取消" else "Cancel")
                }
            },
        )
    }
}

@Composable
private fun PreviewPane(
    modifier: Modifier,
    controller: LutStudioController,
    camera: NxCamera?,
    isZh: Boolean,
    isDraggingOver: Boolean,
) {
    val showingOriginal = controller.holdingOriginal || controller.toggleOriginal
    val activeBitmap = if (showingOriginal) {
        controller.previewSource.imageBitmap
    } else {
        controller.renderedBitmap ?: controller.previewSource.imageBitmap
    }
    val selection = controller.previewSelection

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Source selector bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = controller.previewSource.label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { controller.selectSamplePhoto() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(if (isZh) "样图" else "Sample", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(
                        onClick = {
                            pickFileDialog(
                                title = if (isZh) "选择预览照片 (.jpg / .png)" else "Select Preview Photo (.jpg / .png)",
                                filter = "*.jpg;*.jpeg;*.png",
                            )?.let { controller.loadLocalPhoto(it) }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(if (isZh) "本地图…" else "Photo…", style = MaterialTheme.typography.labelSmall)
                    }
                    OutlinedButton(
                        onClick = { if (camera != null) controller.loadCameraThumbnail(camera) },
                        enabled = camera != null && !controller.previewLoading,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(if (isZh) "相机缩略图" else "Cam Thumb", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Canvas area
            val borderColor = if (isDraggingOver) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF141416))
                    .border(
                        width = if (isDraggingOver) 2.dp else 1.dp,
                        color = borderColor,
                        shape = RoundedCornerShape(10.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = activeBitmap,
                    contentDescription = selection?.label ?: "LUT Preview",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(4.dp),
                )

                // Top-left status pill
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xCC18181A),
                    modifier = Modifier.align(Alignment.TopStart).padding(10.dp),
                ) {
                    val badgeText = when {
                        selection == null -> if (isZh) "原图（未选 LUT）" else "Original (no LUT selected)"
                        showingOriginal -> if (isZh) "原图对比" else "ORIGINAL"
                        else -> {
                            val srcTag = if (selection.sourceKind == "import") {
                                if (isZh) "待上传" else "IMPORT"
                            } else {
                                if (selection.domain == NxLutRepo.Domain.VLOG) "V-LOG" else "STD"
                            }
                            "$srcTag · ${selection.label} · ${controller.strengthPct}%"
                        }
                    }
                    Text(
                        text = badgeText,
                        color = Color(0xFFF2F2F4),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    )
                }

                // Loading spinner
                if (controller.previewLoading) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xCC18181A),
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = if (isZh) "处理中…" else "Loading…",
                                color = Color(0xFFF2F2F4),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }

                // Bottom drop hint strip
                if (!isDraggingOver) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0x9918181A),
                        modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
                    ) {
                        Text(
                            text = if (isZh) {
                                "拖拽 .cube / .bin 到窗口即可预览并导入（也支持拖入 .jpg / .png 照片）"
                            } else {
                                "Drag & drop .cube / .bin anywhere in window to preview & import (or .jpg / .png photo)"
                            },
                            color = Color(0xFFD4D4D8),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                // Drag-over highlight scrim
                if (isDraggingOver) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                        ) {
                            Text(
                                text = if (isZh) {
                                    "松开鼠标以导入 .cube / .bin（或替换预览图）"
                                } else {
                                    "Drop .cube / .bin to compile & preview (or image to load)"
                                },
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            // Strength slider + Compare controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "${if (isZh) "强度" else "Strength"} ${controller.strengthPct}%",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.width(92.dp),
                )
                Slider(
                    value = controller.strengthPct.toFloat(),
                    onValueChange = { controller.updateStrength(it.toInt()) },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f),
                )
                val anchorHint = if (controller.stockA17Bytes != null) {
                    if (isZh) "A17基准" else "A17 base"
                } else {
                    if (isZh) "RGB混合" else "RGB mix"
                }
                Text(
                    text = anchorHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    // Press-and-hold Original compare button
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (controller.holdingOriginal) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        border = BorderStroke(
                            1.dp,
                            if (controller.holdingOriginal) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                        ),
                        modifier = Modifier
                            .height(34.dp)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    controller.holdingOriginal = true
                                    try {
                                        waitForUpOrCancellation()
                                    } finally {
                                        controller.holdingOriginal = false
                                    }
                                }
                            },
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (isZh) "按住对比原图" else "Hold: Original",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (controller.holdingOriginal) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }

                    // Persistent toggle for hands-free compare
                    OutlinedButton(
                        onClick = { controller.toggleOriginal = !controller.toggleOriginal },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp),
                        colors = if (controller.toggleOriginal) {
                            ButtonDefaults.outlinedButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        } else {
                            ButtonDefaults.outlinedButtonColors()
                        },
                    ) {
                        Text(
                            text = if (controller.toggleOriginal) {
                                if (isZh) "✓ 原图" else "✓ Orig"
                            } else {
                                if (isZh) "切换原图" else "Toggle Orig"
                            },
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }

                // Quick Apply for currently previewed camera LUT
                val selItem = selection?.cameraItem
                if (camera != null && selItem != null) {
                    Button(
                        onClick = { controller.applyLut(camera, selItem.name) },
                        enabled = !controller.busy,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        Text(
                            text = if (isZh) "应用 ${controller.strengthPct}%" else "Apply ${controller.strengthPct}%",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryPane(
    modifier: Modifier,
    controller: LutStudioController,
    camera: NxCamera?,
    isZh: Boolean,
) {
    val st = controller.cameraState

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top actions: Import / Refresh / Reset to Stock
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = {
                        pickFileDialog(
                            title = if (isZh) "导入 .cube 或 .bin LUT" else "Import .cube or .bin LUT",
                            filter = "*.cube;*.bin",
                        )?.let { controller.importLocalLutFile(it) }
                    },
                    enabled = !controller.busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(
                        if (isZh) "+ 导入 .cube/.bin" else "+ Import .cube/.bin",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                OutlinedButton(
                    onClick = { if (camera != null) controller.refreshCameraState(camera, forceReloadStock = false) },
                    enabled = camera != null && !controller.busy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(if (isZh) "↻ 刷新" else "↻ Refresh", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = { if (camera != null) controller.resetToStock(camera) },
                    enabled = camera != null && !controller.busy && st?.supported == true,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(if (isZh) "↺ 恢复原厂" else "↺ Stock", style = MaterialTheme.typography.labelMedium)
                }
            }

            // Staged local import panel (non-blocking so user can tweak strength / compare while naming)
            val pending = controller.pendingImport
            if (pending != null) {
                ImportStagingCard(
                    imported = pending,
                    nameInput = controller.importNameInput,
                    onNameChange = { controller.importNameInput = it },
                    domain = controller.importDomain,
                    onDomainChange = { controller.importDomain = it },
                    canUpload = camera != null && st?.supported != false && !controller.busy,
                    busy = controller.busy,
                    isZh = isZh,
                    onSanitize = {
                        controller.importNameInput = DesktopLutStudio.sanitizeName(controller.importNameInput.ifBlank { pending.sourceFile.name })
                    },
                    onUpload = { applyAfter ->
                        if (camera != null) controller.uploadPendingImport(camera, applyAfter)
                    },
                    onDiscard = { controller.discardPendingImport() },
                )
            }

            // Camera active readout
            val activeText = when {
                camera == null -> if (isZh) "未连接相机 — 仍可离线导入预览 .cube / .bin" else "Camera disconnected — offline .cube / .bin preview works"
                st == null -> if (isZh) "正在读取相机 LUT…" else "Loading camera LUTs…"
                !st.supported -> if (isZh) "当前相机未检测到 Metol LUT 引擎" else "Metol LUT engine not available on this camera"
                else -> {
                    val active = st.activeLabel ?: if (isZh) "原厂（关闭）" else "Off (Stock)"
                    val stockTag = if (st.stockPresent) (if (isZh) " · A17 基准已就绪" else " · A17 stock ok") else ""
                    (if (isZh) "相机当前：$active$stockTag" else "Active: $active$stockTag")
                }
            }
            Text(
                text = activeText,
                style = MaterialTheme.typography.labelMedium,
                color = if (st?.activeLabel != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // Domain tabs
            val stdCount = st?.standard?.size ?: 0
            val favCount = st?.standard?.count { it.favorite } ?: 0
            val vlogCount = st?.vlog?.size ?: 0
            val trashCount = st?.trashFiles?.size ?: 0

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DomainTabChip(
                    label = if (isZh) "标准 ($stdCount)" else "Standard ($stdCount)",
                    selected = controller.currentTab == LutStudioTab.STANDARD,
                    onClick = { controller.currentTab = LutStudioTab.STANDARD },
                    modifier = Modifier.weight(1f),
                )
                DomainTabChip(
                    label = if (isZh) "★ 收藏 ($favCount)" else "★ Fav ($favCount)",
                    selected = controller.currentTab == LutStudioTab.FAVORITES,
                    onClick = { controller.currentTab = LutStudioTab.FAVORITES },
                    modifier = Modifier.weight(1f),
                )
                DomainTabChip(
                    label = "V-Log ($vlogCount)",
                    selected = controller.currentTab == LutStudioTab.VLOG,
                    onClick = { controller.currentTab = LutStudioTab.VLOG },
                    modifier = Modifier.weight(1f),
                )
                DomainTabChip(
                    label = if (isZh) "回收站 ($trashCount)" else "Trash ($trashCount)",
                    selected = controller.currentTab == LutStudioTab.TRASH,
                    onClick = { controller.currentTab = LutStudioTab.TRASH },
                    modifier = Modifier.weight(1f),
                )
            }

            // Search box
            OutlinedTextField(
                value = controller.searchQuery,
                onValueChange = { controller.searchQuery = it },
                placeholder = {
                    Text(
                        if (isZh) "搜索 LUT 名称…" else "Filter LUTs…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                singleLine = true,
                trailingIcon = if (controller.searchQuery.isNotEmpty()) {
                    {
                        TextButton(
                            onClick = { controller.searchQuery = "" },
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.size(28.dp),
                        ) {
                            Text("✕", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } else null,
                modifier = Modifier.fillMaxWidth(),
            )

            // List body
            val query = controller.searchQuery.trim().lowercase()
            when {
                camera == null -> {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (isZh) {
                                "连接相机后可浏览、应用、收藏、排序与上传机身 LUT。"
                            } else {
                                "Connect a camera to browse, apply, favorite, reorder, and upload LUTs."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                st == null && controller.busy -> {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                st != null && !st.supported -> {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (isZh) "该相机固件未包含 Metol lut.sh。" else "Metol lut.sh is not installed on this camera.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                controller.currentTab == LutStudioTab.TRASH -> {
                    val files = st?.trashFiles.orEmpty().filter { query.isEmpty() || it.lowercase().contains(query) }
                    if (files.isEmpty()) {
                        EmptyListHint(if (isZh) "回收站为空。" else "Trash is empty.", Modifier.weight(1f))
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            itemsIndexed(files, key = { _, f -> "trash:$f" }) { _, fileName ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = fileName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                                        )
                                        OutlinedButton(
                                            onClick = { controller.restoreFromTrash(camera, fileName) },
                                            enabled = !controller.busy,
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                            modifier = Modifier.height(30.dp),
                                        ) {
                                            Text(if (isZh) "↺ 还原" else "↺ Restore", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {
                    val baseList = when (controller.currentTab) {
                        LutStudioTab.STANDARD -> st?.standard.orEmpty()
                        LutStudioTab.FAVORITES -> st?.standard.orEmpty().filter { it.favorite }
                        LutStudioTab.VLOG -> st?.vlog.orEmpty()
                        LutStudioTab.TRASH -> emptyList()
                    }
                    val filtered = baseList.filter { query.isEmpty() || it.name.lowercase().contains(query) }
                    val canReorder = controller.currentTab == LutStudioTab.STANDARD && query.isEmpty()

                    if (filtered.isEmpty()) {
                        EmptyListHint(
                            if (isZh) "没有匹配的 LUT。" else "No matching LUTs.",
                            Modifier.weight(1f),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            itemsIndexed(filtered, key = { _, item -> "${item.domain}:${item.name}" }) { idx, item ->
                                val isPreviewed = controller.previewSelection?.sourceKind == "camera" &&
                                    controller.previewSelection?.label == item.name &&
                                    controller.previewSelection?.domain == item.domain
                                val isCached = controller.cacheVersion >= 0 &&
                                    controller.slotCache.hasSlot(camera.ip, item.domain, item.name)

                                LutItemRow(
                                    item = item,
                                    isPreviewed = isPreviewed,
                                    isCached = isCached,
                                    showFav = item.domain == NxLutRepo.Domain.STANDARD,
                                    showReorder = canReorder,
                                    showTrash = item.domain == NxLutRepo.Domain.STANDARD,
                                    canMoveUp = idx > 0,
                                    canMoveDown = idx < filtered.lastIndex,
                                    busy = controller.busy,
                                    isZh = isZh,
                                    onPreview = { controller.previewCameraLut(camera, item) },
                                    onApply = { controller.applyLut(camera, item.name) },
                                    onToggleFav = { controller.toggleFavorite(camera, item) },
                                    onMoveUp = { controller.moveItem(camera, item, "up") },
                                    onMoveDown = { controller.moveItem(camera, item, "down") },
                                    onTrash = { controller.pendingTrashItem = item },
                                )
                            }
                        }
                    }
                }
            }

            // Status footer
            if (controller.statusMessage.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (controller.statusIsError) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = controller.statusMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (controller.statusIsError) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportStagingCard(
    imported: DesktopLutStudio.ImportedLut,
    nameInput: String,
    onNameChange: (String) -> Unit,
    domain: NxLutRepo.Domain,
    onDomainChange: (NxLutRepo.Domain) -> Unit,
    canUpload: Boolean,
    busy: Boolean,
    isZh: Boolean,
    onSanitize: () -> Unit,
    onUpload: (applyAfter: Boolean) -> Unit,
    onDiscard: () -> Unit,
) {
    val validName = DesktopLutStudio.isValidImportName(nameInput.trim())
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${imported.sourceFile.name} · ${imported.format}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!imported.title.isNullOrBlank()) {
                        Text(
                            text = "TITLE: ${imported.title}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                TextButton(
                    onClick = onDiscard,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                ) {
                    Text("✕", style = MaterialTheme.typography.labelSmall)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = onNameChange,
                    label = {
                        Text(
                            if (isZh) "目标名称 (1–24 ASCII)" else "Target name (1–24 ASCII)",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    },
                    isError = !validName,
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onSanitize,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Text(if (isZh) "规范化" else "Clean", style = MaterialTheme.typography.labelSmall)
                }
            }

            if (!validName) {
                Text(
                    text = if (isZh) {
                        "仅允许 A-Z / a-z / 0-9 / _ / -，长度 1–24，不能以 _ 或 . 开头。"
                    } else {
                        "Use 1–24 chars: A-Z, a-z, 0-9, _, - (cannot start with _ or .)."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DomainTabChip(
                        label = if (isZh) "标准" else "Std",
                        selected = domain == NxLutRepo.Domain.STANDARD,
                        onClick = { onDomainChange(NxLutRepo.Domain.STANDARD) },
                    )
                    DomainTabChip(
                        label = "V-Log",
                        selected = domain == NxLutRepo.Domain.VLOG,
                        onClick = { onDomainChange(NxLutRepo.Domain.VLOG) },
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { onUpload(false) },
                        enabled = canUpload && validName && !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(if (isZh) "仅上传" else "Upload", style = MaterialTheme.typography.labelSmall)
                    }
                    Button(
                        onClick = { onUpload(true) },
                        enabled = canUpload && validName && !busy,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(if (isZh) "上传并应用" else "Upload & Apply", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun DomainTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = modifier.height(30.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LutItemRow(
    item: NxLutRepo.LutItem,
    isPreviewed: Boolean,
    isCached: Boolean,
    showFav: Boolean,
    showReorder: Boolean,
    showTrash: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    busy: Boolean,
    isZh: Boolean,
    onPreview: () -> Unit,
    onApply: () -> Unit,
    onToggleFav: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onTrash: () -> Unit,
) {
    val bg = when {
        item.active -> MaterialTheme.colorScheme.primaryContainer
        isPreviewed -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val border = if (isPreviewed) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
    } else null

    Surface(
        onClick = onPreview,
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = border,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (item.favorite) {
                        Text(
                            text = "★",
                            color = MaterialTheme.colorScheme.tertiary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (item.active || isPreviewed) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.active) {
                        MiniBadge(
                            text = if (isZh) "当前" else "ACTIVE",
                            container = MaterialTheme.colorScheme.primary,
                            content = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                    if (isCached) {
                        MiniBadge(
                            text = if (isZh) "已缓存" else "CACHED",
                            container = MaterialTheme.colorScheme.surfaceContainerHighest,
                            content = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompactActionBtn(
                        text = if (isZh) "预览" else "Preview",
                        enabled = true,
                        onClick = onPreview,
                    )
                    CompactActionBtn(
                        text = if (isZh) "应用" else "Apply",
                        enabled = !busy,
                        emphasize = true,
                        onClick = onApply,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (showFav) {
                        CompactActionBtn(
                            text = if (item.favorite) "★" else "☆",
                            enabled = !busy,
                            onClick = onToggleFav,
                        )
                    }
                    if (showReorder) {
                        CompactActionBtn(text = "↑", enabled = !busy && canMoveUp, onClick = onMoveUp)
                        CompactActionBtn(text = "↓", enabled = !busy && canMoveDown, onClick = onMoveDown)
                    }
                    if (showTrash) {
                        CompactActionBtn(
                            text = if (isZh) "删" else "Trash",
                            enabled = !busy,
                            danger = true,
                            onClick = onTrash,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniBadge(text: String, container: Color, content: Color) {
    Surface(shape = RoundedCornerShape(5.dp), color = container) {
        Text(
            text = text,
            color = content,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun CompactActionBtn(
    text: String,
    enabled: Boolean,
    emphasize: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.4f)
        emphasize -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        danger -> MaterialTheme.colorScheme.error.copy(alpha = 0.10f)
        else -> MaterialTheme.colorScheme.surface
    }
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        emphasize -> MaterialTheme.colorScheme.primary
        danger -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(6.dp),
        color = bg,
        modifier = Modifier.height(26.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(text = text, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1)
        }
    }
}

@Composable
private fun EmptyListHint(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun pickFileDialog(title: String, filter: String): File? {
    val dlg = FileDialog(null as Frame?, title, FileDialog.LOAD)
    dlg.file = filter
    dlg.isVisible = true
    val dir = dlg.directory ?: return null
    val name = dlg.file ?: return null
    return File(dir, name)
}
