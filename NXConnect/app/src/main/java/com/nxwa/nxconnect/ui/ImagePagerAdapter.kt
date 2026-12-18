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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.data.MediaEntry
import com.nxwa.nxconnect.net.NxHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原图/高清预览查看翻页器（ViewPager2 用），实现零黑屏渐进加载 + 邻页预取：
 *
 *  1. **0 ms 首屏**：先从 [ThumbLoader] 内存缓存取出网格已加载的 320×216 缩略图立即显示
 *     （绝不出现黑屏白转圈）；若未命中缓存且相机支持 v2，则先拉 ~11 KB 小图（~35 ms）秒出画面。
 *  2. **高清升级**：后台拉取 1616×1080 内嵌高清预览（或旧固件原图降采样）无缝替换，右上角仅显示轻巧小菊花。
 *  3. **邻页预取**：当前页清晰图到位后，串行预热 `position + 1` 与 `position - 1` 进 6 张 LRU 内存缓存，
 *     左右滑动切图 0 ms 瞬开清晰大图。
 */
class ImagePagerAdapter(
    private val folder: String,
    private val names: List<String>,
) : RecyclerView.Adapter<ImagePagerAdapter.VH>() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<Int, Job>()
    private var prefetchJob: Job? = null
    private var focusedPosition: Int = 0

    private val cache = object : LruCache<Int, Bitmap>(6) {
        override fun sizeOf(key: Int, value: Bitmap): Int = 1
    }

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val image: ZoomImageView = v.findViewById(R.id.image)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        val error: TextView = v.findViewById(R.id.error)
    }

    override fun getItemCount(): Int = names.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_pager_image, parent, false))

    fun onPageFocused(position: Int) {
        focusedPosition = position
        if (cache.get(position) != null) {
            schedulePrefetch(position)
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val cached = cache.get(position)
        if (cached != null && !cached.isRecycled) {
            holder.image.setImageBitmap(cached)
            holder.progress.visibility = View.GONE
            holder.error.visibility = View.GONE
            if (position == focusedPosition) schedulePrefetch(position)
            return
        }

        val entry = MediaEntry(folder, names[position])
        // 1) 0ms 秒出已缓存缩略图，彻底告别黑屏
        val instantThumb = ThumbLoader.peekAny(entry.relPath)?.takeIf { !it.isRecycled }
        if (instantThumb != null) {
            holder.image.setImageBitmap(instantThumb)
        } else {
            holder.image.setImageDrawable(null)
        }
        holder.progress.visibility = View.VISIBLE
        holder.error.visibility = View.GONE

        jobs[position]?.cancel()
        // 切换页面时立刻中止旧的邻页预取，把 Wi-Fi 带宽完全留给当前页
        if (position == focusedPosition) prefetchJob?.cancel()

        jobs[position] = scope.launch {
            try {
                // 若连网格缩略图都没有，先花 ~35ms 拉一张 11KB 小图立刻垫底显示
                var shownPreview = instantThumb != null
                if (!shownPreview) {
                    val quick = loadSmallPreview(entry)
                    if (quick != null && holder.bindingAdapterPosition == position) {
                        holder.image.setImageBitmap(quick)
                        shownPreview = true
                    }
                }

                val bmp = loadHighRes(entry)
                if (holder.bindingAdapterPosition != position) return@launch
                if (bmp != null) {
                    cache.put(position, bmp)
                    holder.image.setImageBitmap(bmp)
                    holder.progress.visibility = View.GONE
                    if (position == focusedPosition) schedulePrefetch(position)
                } else {
                    holder.progress.visibility = View.GONE
                    if (!shownPreview) {
                        holder.error.text = holder.itemView.context.getString(R.string.viewer_load_failed)
                        holder.error.visibility = View.VISIBLE
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        jobs.remove(holder.bindingAdapterPosition)?.cancel()
        super.onViewRecycled(holder)
    }

    fun dispose() {
        prefetchJob?.cancel()
        prefetchJob = null
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        scope.cancel()
        cache.evictAll()
    }

    private fun schedulePrefetch(center: Int) {
        prefetchJob?.cancel()
        val targets = listOf(center + 1, center - 1)
            .filter { it in names.indices && cache.get(it) == null }
        if (targets.isEmpty()) return
        prefetchJob = scope.launch {
            for (idx in targets) {
                if (cache.get(idx) != null) continue
                val bmp = loadHighRes(MediaEntry(folder, names[idx]))
                if (bmp != null) cache.put(idx, bmp)
            }
        }
    }

    private suspend fun loadSmallPreview(entry: MediaEntry): Bitmap? {
        val cam = NxApp.camera ?: return null
        if (!cam.daemonCaps.fsApi) return null
        return runCatching {
            withContext(Dispatchers.IO) {
                val bytes = cam.fetchThumb(entry.relPath, width = 320, quality = 75)
                ThumbLoader.decodeWithOrientation(bytes)
            }
        }.getOrNull()
    }

    private suspend fun loadHighRes(entry: MediaEntry): Bitmap? {
        val cam = NxApp.camera ?: return null
        return try {
            // v2 守护进程：直接提取 1616×1080 内嵌高清预览（同时支持 .JPG 与 .SRW RAW）
            if (cam.daemonCaps.fsApi && (entry.isPlainImage || (entry.isRaw && cam.daemonCaps.rawThumb))) {
                val previewBytes = runCatching {
                    withContext(Dispatchers.IO) { cam.fetchLargePreview(entry.relPath) }
                }.getOrNull()
                if (previewBytes != null && previewBytes.size >= 100) {
                    val bmp = withContext(Dispatchers.IO) { ThumbLoader.decodeWithOrientation(previewBytes) }
                    if (bmp != null) return bmp
                }
                if (entry.isRaw) return null
            }

            val bin = withContext(Dispatchers.IO) { NxHttp.getBytes(cam.fileUrl(entry.relPath), 90_000) }
            if (bin.bytes.size < 100) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bin.bytes, 0, bin.bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            withContext(Dispatchers.IO) {
                ThumbLoader.decodeWithOrientation(bin.bytes, opts)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NxApp.log("原图加载失败 ${entry.name}：${e.message?.take(60)}")
            null
        }
    }
}
