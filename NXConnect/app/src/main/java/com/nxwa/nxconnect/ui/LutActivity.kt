/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.nxwa.nxconnect.NxApp
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.databinding.ActivityLutBinding
import com.nxwa.nxconnect.lut.NxLutCodec
import com.nxwa.nxconnect.lut.NxLutRepo
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * LUMIX Lab-inspired Metol 3D LUT manager and live preview studio.
 *
 * Features:
 *  - Real-time software preview of camera `.bin` LUTs & local `.cube` files on built-in or gallery photos
 *  - Hold-to-compare Original vs LUT, smooth 0–100% strength slider
 *  - Standard / Favorites / V-Log filtering, live search, star favorite, reorder, safe trash & restore
 *  - One-tap apply / strength / restore factory on the connected camera via SSH
 *  - Import local `.cube` or `.bin` files: live preview -> compile to 19,712 B CrCbY slot -> upload to camera
 */
class LutActivity : AppCompatActivity() {

    private lateinit var b: ActivityLutBinding
    private lateinit var adapter: LutAdapter

    private enum class FilterTab { STANDARD, FAVORITES, VLOG }

    private var currentTab = FilterTab.STANDARD
    private var searchQuery = ""
    private var state: NxLutRepo.CameraLutState? = null

    private var selectedItem: NxLutRepo.LutItem? = null
    private var selectedSlotBytes: ByteArray? = null
    private var stockA17Bytes: ByteArray? = null
    private var strengthPct: Int = 100
    private var holdingCompare = false

    // Preview photo buffers (source ARGB + reusable output Bitmap)
    private lateinit var sourceBitmap: Bitmap
    private lateinit var sourcePixels: IntArray
    private var renderedBitmap: Bitmap? = null
    private var renderedPixels: IntArray? = null

    private var previewRenderJob: Job? = null
    private var fetchSlotJob: Job? = null

    private val pickPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri: Uri? ->
        if (uri != null) loadPreviewPhoto(uri)
    }

    private val importLutLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) handleImportedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLutBinding.inflate(layoutInflater)
        setContentView(b.root)

        EdgeToEdge.setup(this)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val top = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            ).top
            val bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(v.paddingLeft, top, v.paddingRight, bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(b.root)

        if (!NxApp.isConnected) {
            toast(getString(R.string.not_connected_camera))
            finish()
            return
        }

        initSamplePhoto(LutSamplePhoto.createBuiltInSample())
        setupUi()
        loadCameraLuts()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupUi() {
        b.toolbar.setNavigationOnClickListener { finish() }
        b.btnImport.setOnClickListener {
            importLutLauncher.launch(arrayOf("*/*"))
        }
        b.btnTrash.setOnClickListener { showTrashDialog() }
        b.btnPickPhoto.setOnClickListener {
            pickPhotoLauncher.launch("image/*")
        }

        // Hold anywhere on preview image to compare Original vs LUT
        b.previewImage.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (selectedSlotBytes != null) {
                        holdingCompare = true
                        b.previewImage.setImageBitmap(sourceBitmap)
                        updatePreviewBadge()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (holdingCompare) {
                        holdingCompare = false
                        b.previewImage.setImageBitmap(renderedBitmap ?: sourceBitmap)
                        updatePreviewBadge()
                    }
                    true
                }
                else -> false
            }
        }

        b.strengthSlider.addOnChangeListener { _, value, _ ->
            strengthPct = value.toInt().coerceIn(0, 100)
            b.strengthValue.text = "$strengthPct%"
            updatePreviewBadge()
            renderCurrentPreview()
        }

        b.btnApply.setOnClickListener { applySelectedToCamera() }
        b.btnResetFactory.setOnClickListener { resetCameraToFactory() }

        b.filterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            currentTab = when (checkedIds.firstOrNull()) {
                R.id.chipFavorites -> FilterTab.FAVORITES
                R.id.chipVlog -> FilterTab.VLOG
                else -> FilterTab.STANDARD
            }
            b.domainNotice.visibility = if (currentTab == FilterTab.VLOG) View.VISIBLE else View.GONE
            refreshFilteredList()
        }

        b.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshFilteredList()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        adapter = LutAdapter(
            onSelect = { item -> selectLut(item) },
            onToggleFav = { item -> toggleFavorite(item) },
            onMore = { item, anchor -> showItemMenu(item, anchor) },
        )
        b.lutList.layoutManager = LinearLayoutManager(this)
        b.lutList.adapter = adapter
        b.swipe.setOnRefreshListener { loadCameraLuts() }
    }

    private fun initSamplePhoto(bmp: Bitmap) {
        sourceBitmap = bmp
        val count = bmp.width * bmp.height
        sourcePixels = IntArray(count)
        bmp.getPixels(sourcePixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        renderedBitmap = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        renderedPixels = IntArray(count)
        b.previewImage.setImageBitmap(sourceBitmap)
    }

    private fun loadPreviewPhoto(uri: Uri) {
        lifecycleScope.launch {
            b.previewProgress.visibility = View.VISIBLE
            val decoded = withContext(Dispatchers.IO) {
                runCatching { LutSamplePhoto.decodeFromUri(this@LutActivity, uri) }.getOrNull()
            }
            b.previewProgress.visibility = View.GONE
            if (decoded == null) {
                toast(getString(R.string.lut_photo_load_failed))
                return@launch
            }
            initSamplePhoto(decoded)
            renderCurrentPreview()
        }
    }

    private fun loadCameraLuts(silentRefresh: Boolean = false) {
        val ip = NxApp.cameraIp ?: return
        if (!silentRefresh) {
            b.listLoading.visibility = View.VISIBLE
            b.emptyText.visibility = View.GONE
        }
        lifecycleScope.launch {
            val loaded = NxLutRepo.loadState(ip, camera = NxApp.camera)
            state = loaded
            b.swipe.isRefreshing = false
            b.listLoading.visibility = View.GONE

            if (!loaded.supported) {
                b.emptyText.visibility = View.VISIBLE
                b.emptyText.text = loaded.error?.let { getString(R.string.lut_load_failed_fmt, it) }
                    ?: getString(R.string.lut_not_supported)
                b.btnImport.isEnabled = false
                b.btnTrash.isEnabled = false
                b.btnResetFactory.isEnabled = false
                b.btnApply.isEnabled = false
                adapter.submit(emptyList(), null)
                return@launch
            }

            b.btnImport.isEnabled = true
            b.btnTrash.isEnabled = true
            b.btnResetFactory.isEnabled = true
            b.toolbar.subtitle = loaded.activeLabel?.let {
                getString(R.string.lut_active_subtitle_fmt, it)
            } ?: getString(R.string.lut_factory_active)

            // Fetch factory A17 once in background for accurate 0–100% strength blending
            if (stockA17Bytes == null && loaded.stockPresent) {
                launch {
                    stockA17Bytes = loadOrFetchStockA17(ip)
                    if (selectedSlotBytes != null && strengthPct < 100) renderCurrentPreview()
                }
            }

            // Re-sync selected item if it still exists, otherwise pre-select active look
            val all = loaded.standard + loaded.vlog
            val keep = selectedItem?.let { cur -> all.firstOrNull { it.name == cur.name && it.domain == cur.domain } }
            val active = all.firstOrNull { it.active }
            if (keep != null) {
                selectedItem = keep
            } else if (selectedItem == null && active != null) {
                selectLut(active)
            }

            refreshFilteredList()
        }
    }

    private fun refreshFilteredList() {
        val st = state ?: return
        if (!st.supported) return
        val base = when (currentTab) {
            FilterTab.STANDARD -> st.standard
            FilterTab.FAVORITES -> st.standard.filter { it.favorite }
            FilterTab.VLOG -> st.vlog
        }
        val q = searchQuery
        val filtered = if (q.isEmpty()) base else base.filter { it.name.contains(q, ignoreCase = true) }
        adapter.submit(filtered, selectedItem)
        b.emptyText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        if (filtered.isEmpty()) {
            b.emptyText.text = getString(R.string.lut_empty_list)
        }
    }

    private fun selectLut(item: NxLutRepo.LutItem) {
        val ip = NxApp.cameraIp ?: return
        selectedItem = item
        b.btnApply.isEnabled = true
        refreshFilteredList()
        updatePreviewBadge()

        fetchSlotJob?.cancel()
        fetchSlotJob = lifecycleScope.launch {
            val cached = readCachedSlot(item)
            if (cached != null) {
                selectedSlotBytes = cached
                renderCurrentPreview()
                return@launch
            }
            b.previewProgress.visibility = View.VISIBLE
            val downloaded = runCatching {
                NxLutRepo.downloadLutSlot(ip, item.name, item.domain, camera = NxApp.camera)
            }.getOrElse { e ->
                b.previewProgress.visibility = View.GONE
                toast(getString(R.string.lut_preview_load_failed_fmt, e.message ?: ""))
                return@launch
            }
            writeCachedSlot(item, downloaded)
            b.previewProgress.visibility = View.GONE
            if (selectedItem?.name == item.name && selectedItem?.domain == item.domain) {
                selectedSlotBytes = downloaded
                renderCurrentPreview()
            }
        }
    }

    private fun renderCurrentPreview() {
        val slot = selectedSlotBytes ?: run {
            b.previewImage.setImageBitmap(sourceBitmap)
            return
        }
        val pct = strengthPct
        val stock = stockA17Bytes
        val src = sourcePixels
        val dst = renderedPixels ?: return
        val bmp = renderedBitmap ?: return

        previewRenderJob?.cancel()
        previewRenderJob = lifecycleScope.launch {
            withContext(Dispatchers.Default) {
                NxLutCodec.applySlotToArgb(
                    srcArgb = src,
                    dstArgb = dst,
                    slotBytes = slot,
                    strengthPercent = pct,
                    stockBaseSlot = stock,
                )
            }
            bmp.setPixels(dst, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            if (!holdingCompare) {
                b.previewImage.setImageBitmap(bmp)
                b.previewImage.invalidate()
            }
        }
    }

    private fun updatePreviewBadge() {
        val item = selectedItem
        b.previewBadge.text = when {
            holdingCompare || item == null -> getString(R.string.lut_original)
            else -> "${item.name} · $strengthPct%"
        }
    }

    private fun applySelectedToCamera() {
        val ip = NxApp.cameraIp ?: return
        val item = selectedItem ?: return
        b.btnApply.isEnabled = false
        b.previewProgress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val res = NxLutRepo.apply(ip, item.name, strengthPct, camera = NxApp.camera)
            b.previewProgress.visibility = View.GONE
            b.btnApply.isEnabled = true
            if (res.ok) {
                toast(getString(R.string.lut_applied_fmt, item.name, strengthPct))
                loadCameraLuts(silentRefresh = true)
            } else {
                toast(getString(R.string.lut_op_failed_fmt, res.message))
            }
        }
    }

    private fun resetCameraToFactory() {
        val ip = NxApp.cameraIp ?: return
        b.btnResetFactory.isEnabled = false
        lifecycleScope.launch {
            val res = NxLutRepo.off(ip, camera = NxApp.camera)
            b.btnResetFactory.isEnabled = true
            if (res.ok) {
                toast(getString(R.string.lut_restored_factory))
                loadCameraLuts(silentRefresh = true)
            } else {
                toast(getString(R.string.lut_op_failed_fmt, res.message))
            }
        }
    }

    private fun toggleFavorite(item: NxLutRepo.LutItem) {
        if (item.domain != NxLutRepo.Domain.STANDARD) return
        val ip = NxApp.cameraIp ?: return
        lifecycleScope.launch {
            val res = NxLutRepo.toggleFav(ip, item.name, camera = NxApp.camera)
            if (res.ok) {
                loadCameraLuts(silentRefresh = true)
            } else {
                toast(getString(R.string.lut_op_failed_fmt, res.message))
            }
        }
    }

    private fun showItemMenu(item: NxLutRepo.LutItem, anchor: View) {
        val menu = PopupMenu(this, anchor)
        if (item.domain == NxLutRepo.Domain.STANDARD) {
            menu.menu.add(0, 1, 0, R.string.lut_move_top)
            menu.menu.add(0, 2, 1, R.string.lut_move_up)
            menu.menu.add(0, 3, 2, R.string.lut_move_down)
            menu.menu.add(0, 4, 3, R.string.lut_move_trash)
        }
        menu.setOnMenuItemClickListener { mi ->
            val ip = NxApp.cameraIp ?: return@setOnMenuItemClickListener true
            when (mi.itemId) {
                1 -> runOp { NxLutRepo.move(ip, item.name, "top", camera = NxApp.camera) }
                2 -> runOp { NxLutRepo.move(ip, item.name, "up", camera = NxApp.camera) }
                3 -> runOp { NxLutRepo.move(ip, item.name, "down", camera = NxApp.camera) }
                4 -> confirmTrash(item)
            }
            true
        }
        menu.show()
    }

    private fun confirmTrash(item: NxLutRepo.LutItem) {
        val ip = NxApp.cameraIp ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lut_move_trash)
            .setMessage(getString(R.string.lut_trash_confirm_fmt, item.name))
            .setPositiveButton(R.string.lut_move_trash) { _, _ ->
                runOp { NxLutRepo.trash(ip, item.name, camera = NxApp.camera) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showTrashDialog() {
        val ip = NxApp.cameraIp ?: return
        val files = state?.trashFiles.orEmpty()
        if (files.isEmpty()) {
            toast(getString(R.string.lut_trash_empty))
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.lut_trash)
            .setItems(files.toTypedArray()) { _, which ->
                val f = files[which]
                runOp { NxLutRepo.restoreFromTrash(ip, f, camera = NxApp.camera) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runOp(block: suspend () -> NxLutRepo.OpResult) {
        lifecycleScope.launch {
            val res = block()
            if (res.ok) {
                loadCameraLuts(silentRefresh = true)
            } else {
                toast(getString(R.string.lut_op_failed_fmt, res.message))
            }
        }
    }

    // ---- Import local .cube / .bin ----

    private fun handleImportedFile(uri: Uri) {
        val rawName = queryDisplayName(uri) ?: "custom.cube"
        b.previewProgress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val compiled = withContext(Dispatchers.Default) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Cannot read file")
                    if (rawName.endsWith(".bin", ignoreCase = true) && NxLutCodec.isValidNativeSlot(bytes)) {
                        bytes
                    } else {
                        val cube = NxLutCodec.parseCube(bytes.toString(Charsets.UTF_8))
                        NxLutCodec.compileCubeToNativeSlot(cube)
                    }
                }
            }
            b.previewProgress.visibility = View.GONE
            val slot = compiled.getOrElse { e ->
                toast(getString(R.string.lut_import_parse_failed_fmt, e.message ?: ""))
                return@launch
            }

            // Immediately preview the imported LUT on the stage!
            selectedSlotBytes = slot
            selectedItem = null
            renderCurrentPreview()
            b.previewBadge.text = getString(R.string.lut_preview_imported_fmt, rawName)
            showImportUploadDialog(NxLutCodec.sanitizeLutName(rawName), slot)
        }
    }

    private fun showImportUploadDialog(suggestedName: String, slotBytes: ByteArray) {
        val ip = NxApp.cameraIp ?: return
        val inputLayout = TextInputLayout(this).apply {
            hint = getString(R.string.lut_name_hint)
            helperText = getString(R.string.lut_name_rule)
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        val edit = TextInputEditText(this).apply {
            setText(suggestedName)
            setSingleLine(true)
        }
        inputLayout.addView(edit)

        val targetDomain = if (currentTab == FilterTab.VLOG) {
            NxLutRepo.Domain.VLOG
        } else {
            NxLutRepo.Domain.STANDARD
        }
        val domainLabel = getString(
            if (targetDomain == NxLutRepo.Domain.VLOG) R.string.lut_tab_vlog else R.string.lut_tab_standard,
        )

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.lut_import_dialog_title_fmt, domainLabel))
            .setView(inputLayout)
            .setPositiveButton(R.string.lut_upload_to_camera) { _, _ ->
                val name = edit.text?.toString()?.trim().orEmpty()
                if (!NxLutCodec.isValidImportName(name)) {
                    toast(getString(R.string.lut_name_rule))
                    return@setPositiveButton
                }
                b.previewProgress.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = NxLutRepo.uploadLutSlot(ip, name, slotBytes, targetDomain, camera = NxApp.camera)
                    b.previewProgress.visibility = View.GONE
                    if (res.ok) {
                        val item = NxLutRepo.LutItem(name, targetDomain)
                        writeCachedSlot(item, slotBytes)
                        selectedItem = item
                        toast(getString(R.string.lut_upload_success_fmt, name))
                        loadCameraLuts(silentRefresh = true)
                    } else {
                        toast(getString(R.string.lut_op_failed_fmt, res.message))
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    // ---- Disk cache for 19.7 KB LUT slots ----

    private fun lutCacheFile(item: NxLutRepo.LutItem): File {
        val dir = File(cacheDir, "luts/${item.domain.name.lowercase()}")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "${item.name}.bin")
    }

    private fun readCachedSlot(item: NxLutRepo.LutItem): ByteArray? {
        val f = lutCacheFile(item)
        if (!f.isFile || f.length() < NxLutCodec.TABLE_BYTES) return null
        return runCatching { f.readBytes() }.getOrNull()?.takeIf { NxLutCodec.isValidNativeSlot(it) }
    }

    private fun writeCachedSlot(item: NxLutRepo.LutItem, bytes: ByteArray) {
        runCatching { lutCacheFile(item).writeBytes(bytes) }
    }

    private suspend fun loadOrFetchStockA17(ip: String): ByteArray? {
        val f = File(cacheDir, "luts/_stock_A17.bin")
        if (f.isFile && f.length() >= NxLutCodec.TABLE_BYTES) {
            return runCatching { f.readBytes() }.getOrNull()
        }
        val bytes = NxLutRepo.downloadStockA17(ip, camera = NxApp.camera) ?: return null
        runCatching {
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
        }
        return bytes
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---- Adapter ----

    private class LutAdapter(
        private val onSelect: (NxLutRepo.LutItem) -> Unit,
        private val onToggleFav: (NxLutRepo.LutItem) -> Unit,
        private val onMore: (NxLutRepo.LutItem, View) -> Unit,
    ) : RecyclerView.Adapter<LutAdapter.VH>() {

        private var items: List<NxLutRepo.LutItem> = emptyList()
        private var selected: NxLutRepo.LutItem? = null

        fun submit(list: List<NxLutRepo.LutItem>, sel: NxLutRepo.LutItem?) {
            items = list
            selected = sel
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val card: MaterialCardView = v.findViewById(R.id.card)
            val name: TextView = v.findViewById(R.id.lutName)
            val activeBadge: TextView = v.findViewById(R.id.activeBadge)
            val btnFav: ImageButton = v.findViewById(R.id.btnFav)
            val btnMore: ImageButton = v.findViewById(R.id.btnMore)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_lut, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val item = items[position]
            val ctx = h.itemView.context
            val isSelected = selected?.name == item.name && selected?.domain == item.domain

            h.name.text = item.name
            h.activeBadge.visibility = if (item.active) View.VISIBLE else View.GONE

            val strokeColor = ContextCompat.getColor(
                ctx,
                if (isSelected) R.color.nx_primary else R.color.nx_outline_variant,
            )
            val bgColor = ContextCompat.getColor(
                ctx,
                if (isSelected) R.color.nx_surface_container_high else R.color.nx_surface_container,
            )
            h.card.strokeColor = strokeColor
            h.card.strokeWidth = if (isSelected) (ctx.resources.displayMetrics.density * 1.5f).toInt() else 1
            h.card.setCardBackgroundColor(bgColor)

            val isStd = item.domain == NxLutRepo.Domain.STANDARD
            h.btnFav.visibility = if (isStd) View.VISIBLE else View.GONE
            h.btnMore.visibility = if (isStd) View.VISIBLE else View.GONE
            if (isStd) {
                h.btnFav.setImageResource(if (item.favorite) R.drawable.ic_star else R.drawable.ic_star_outline)
                h.btnFav.setColorFilter(
                    ContextCompat.getColor(
                        ctx,
                        if (item.favorite) R.color.nx_tertiary else R.color.nx_text_note,
                    ),
                )
                h.btnFav.setOnClickListener { onToggleFav(item) }
                h.btnMore.setOnClickListener { onMore(item, it) }
            }

            h.card.setOnClickListener { onSelect(item) }
        }
    }
}
