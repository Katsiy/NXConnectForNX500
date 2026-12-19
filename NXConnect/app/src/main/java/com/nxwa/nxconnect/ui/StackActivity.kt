/*
 * NXConnectForNX500 — 三星 NX500 相机的照片传输与遥控 App
 * Copyright (C) 2026 Katsiy and contributors
 *
 * 本程序是自由软件：你可以依据 GNU Affero 通用公共许可证第 3 版
 * （或任何更新版本）的条款重新分发和/或修改它。
 * 本程序按"有用"的目的分发，但不提供任何担保。
 * 详见随附的 LICENSE 文件，或 https://www.gnu.org/licenses/。
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.databinding.ActivityStackBinding
import com.nxwa.nxconnect.stack.AndroidBurstPipeline
import com.nxwa.nxconnect.stack.GhostRejectionPreset
import com.nxwa.nxconnect.stack.StackProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 手机端离线多帧高 ISO 降噪合成页面。
 *
 * 支持从本地相册多选 2–16 张连拍照片，按三档防鬼影预设执行流式低内存对齐融合，
 * 并在保持缩放位置的前提下按住/切换对比单帧原图与多帧降噪成片。
 */
class StackActivity : AppCompatActivity() {

    private lateinit var b: ActivityStackBinding

    private var stagedFiles: List<File> = emptyList()
    private var result: AndroidBurstPipeline.PipelineResult? = null
    private var showingOriginal = false
    private var stackJob: Job? = null

    private val pickPhotos = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(16),
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        if (uris.size < 2) {
            Toast.makeText(this, R.string.stack_need_two, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        clearResult()
        stageAndProbeSelection(uris.take(16))
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        EdgeToEdge.setup(this)
        super.onCreate(savedInstanceState)
        b = ActivityStackBinding.inflate(layoutInflater)
        setContentView(b.root)

        EdgeToEdge.marginTop(b.topBar)
        val baseBottomPad = b.controlsCard.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.controlsCard) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = baseBottomPad + nav.bottom)
            insets
        }

        b.btnBack.setOnClickListener { finish() }
        b.btnPickPhotos.setOnClickListener {
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        b.btnRunStack.setOnClickListener {
            if (stackJob?.isActive == true) {
                stackJob?.cancel()
            } else {
                startStacking()
            }
        }

        b.btnSaveResult.setOnClickListener { saveResult() }

        // 按住对比原图，松手恢复降噪成片（保持当前放大视角与坐标不跳动）
        b.btnCompare.setOnTouchListener { _, event ->
            val res = result ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    showingOriginal = true
                    renderPreview(res, keepMatrix = true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    showingOriginal = false
                    renderPreview(res, keepMatrix = true)
                    true
                }
                else -> false
            }
        }
    }

    private fun selectedPreset(): GhostRejectionPreset = when (b.presetGroup.checkedButtonId) {
        R.id.btnPresetStatic -> GhostRejectionPreset.STATIC
        R.id.btnPresetMoving -> GhostRejectionPreset.MOVING
        else -> GhostRejectionPreset.BALANCED
    }

    private fun stageAndProbeSelection(uris: List<Uri>) {
        stagedFiles = emptyList()
        b.btnPickPhotos.isEnabled = false
        b.btnRunStack.isEnabled = false
        lifecycleScope.launch {
            try {
                val (files, meta) = withContext(Dispatchers.IO) {
                    val fList = AndroidBurstPipeline.stageUrisToCache(this@StackActivity, uris)
                    val m = AndroidBurstPipeline.probeFirstFrame(fList[0])
                    fList to m
                }
                stagedFiles = files
                val (w, h, iso) = meta
                b.selectedInfo.text = if (iso > 0) {
                    getString(R.string.stack_selected_iso_fmt, files.size, w, h, iso)
                } else {
                    getString(R.string.stack_selected_fmt, files.size, w, h)
                }
                b.btnRunStack.isEnabled = files.size >= 2
            } catch (e: Exception) {
                val msg = getString(R.string.stack_failed_fmt, e.message ?: "read error")
                Toast.makeText(this@StackActivity, msg, Toast.LENGTH_LONG).show()
                b.selectedInfo.setText(R.string.stack_selected_none)
            } finally {
                b.btnPickPhotos.isEnabled = true
            }
        }
    }

    private fun startStacking() {
        val files = stagedFiles
        if (files.size < 2) {
            Toast.makeText(this, R.string.stack_need_two, Toast.LENGTH_SHORT).show()
            return
        }
        val preset = selectedPreset()
        clearResult()

        b.btnPickPhotos.isEnabled = false
        b.btnSaveResult.isEnabled = false
        b.presetGroup.isEnabled = false
        b.btnRunStack.setText(R.string.stack_cancel)
        b.stackProgress.visibility = View.VISIBLE
        b.stackProgress.progress = 0
        b.statusText.visibility = View.VISIBLE
        b.statusText.text = getString(R.string.stack_stage_analyzing_fmt, 1, files.size)

        stackJob = lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.Default) {
                    AndroidBurstPipeline.run(
                        ctx = this@StackActivity,
                        files = files,
                        preset = preset,
                        onProgress = { p ->
                            coroutineContext.ensureActive()
                            runOnUiThread { renderProgress(p) }
                        },
                    )
                }
                result = res
                showingOriginal = false
                b.emptyState.visibility = View.GONE
                b.previewBadge.visibility = View.VISIBLE
                b.btnCompare.visibility = View.VISIBLE
                renderPreview(res, keepMatrix = false)

                val sec = res.elapsedMs / 1000.0
                b.stackProgress.progress = 100
                b.statusText.text = if (res.stats.rejectedFrames.isNotEmpty()) {
                    getString(
                        R.string.stack_done_rejected_fmt,
                        res.stats.usedFrames,
                        res.stats.totalFrames,
                        res.stats.rejectedFrames.size,
                        res.stats.estimatedNoiseSigma,
                        sec,
                    )
                } else {
                    getString(
                        R.string.stack_done_fmt,
                        res.stats.usedFrames,
                        res.stats.totalFrames,
                        res.stats.estimatedNoiseSigma,
                        sec,
                    )
                }
                b.btnSaveResult.isEnabled = true
            } catch (_: CancellationException) {
                b.stackProgress.visibility = View.GONE
                b.statusText.visibility = View.GONE
            } catch (e: Exception) {
                b.stackProgress.visibility = View.GONE
                val msg = getString(R.string.stack_failed_fmt, e.message ?: "unknown")
                b.statusText.text = msg
                Toast.makeText(this@StackActivity, msg, Toast.LENGTH_LONG).show()
            } finally {
                b.btnPickPhotos.isEnabled = true
                b.presetGroup.isEnabled = true
                b.btnRunStack.setText(R.string.stack_start)
                b.btnRunStack.isEnabled = stagedFiles.size >= 2
            }
        }
    }

    private fun renderProgress(p: StackProgress) {
        b.stackProgress.progress = (p.fraction * 100f).toInt().coerceIn(0, 100)
        b.statusText.text = when (p.stage) {
            StackProgress.Stage.ANALYZING ->
                getString(R.string.stack_stage_analyzing_fmt, p.currentStep, p.totalSteps)
            StackProgress.Stage.ALIGNING ->
                getString(R.string.stack_stage_aligning_fmt, p.currentStep, p.totalSteps)
            StackProgress.Stage.MERGING ->
                getString(R.string.stack_stage_merging_fmt, (p.fraction * 100f).toInt())
            StackProgress.Stage.DONE -> b.statusText.text
        }
    }

    private fun renderPreview(res: AndroidBurstPipeline.PipelineResult, keepMatrix: Boolean) {
        val bmp = if (showingOriginal) res.previewRef else res.previewOut
        if (keepMatrix) {
            b.previewImage.setImageBitmapKeepingMatrix(bmp)
        } else {
            b.previewImage.setImageBitmap(bmp)
        }
        b.previewBadge.text = if (showingOriginal) {
            getString(R.string.stack_badge_original)
        } else {
            getString(R.string.stack_badge_denoised_fmt, res.stats.usedFrames)
        }
    }

    private fun saveResult() {
        val res = result ?: return
        b.btnSaveResult.isEnabled = false
        lifecycleScope.launch {
            try {
                val path = withContext(Dispatchers.IO) {
                    AndroidBurstPipeline.saveToGallery(this@StackActivity, res.tempOutputFile)
                }
                Toast.makeText(
                    this@StackActivity,
                    getString(R.string.stack_saved_fmt, path),
                    Toast.LENGTH_LONG,
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@StackActivity,
                    getString(R.string.stack_failed_fmt, e.message ?: "save error"),
                    Toast.LENGTH_LONG,
                ).show()
                b.btnSaveResult.isEnabled = true
            }
        }
    }

    private fun clearResult() {
        result?.let {
            it.previewRef.recycle()
            it.previewOut.recycle()
        }
        result = null
        showingOriginal = false
        b.previewImage.setImageDrawable(null)
        b.emptyState.visibility = View.VISIBLE
        b.previewBadge.visibility = View.GONE
        b.btnCompare.visibility = View.GONE
        b.btnSaveResult.isEnabled = false
    }

    override fun onDestroy() {
        stackJob?.cancel()
        clearResult()
        AndroidBurstPipeline.clearStagedCache(this)
        super.onDestroy()
    }
}
