/*
 * NXConnectForNX500 — Samsung NX500 photo transfer & remote control app
 * Copyright (C) 2026 Katsiy and contributors
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.nxwa.nxconnect.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.nxwa.nxconnect.R
import com.nxwa.nxconnect.net.AutoTransferMode
import com.nxwa.nxconnect.transfer.AutoTransferService
import com.nxwa.nxconnect.transfer.DownloadService
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * App-wide floating transfer orb + expandable progress card.
 *
 * Attached automatically to every resumed Activity's `android.R.id.content` via
 * [Application.ActivityLifecycleCallbacks] (no `SYSTEM_ALERT_WINDOW` permission required).
 * Defaults to a circular draggable orb with an outer circular progress ring and `x/x` label;
 * tapping expands it into a detailed progress card showing both manual downloads and auto-transfer.
 */
object TransferOverlay {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessions = WeakHashMap<Activity, Session>()

    private var installed = false
    private var expanded = false
    private var dockRight = true
    private var verticalFraction = 0.72f

    private class Session(
        val root: FrameLayout,
        val orb: CircularProgressOrbView,
        val card: LinearLayout,
        val cardViews: CardViews,
        var job: Job? = null,
    )

    private class CardViews(
        val dlSection: LinearLayout,
        val dlTitle: TextView,
        val dlProgress: ProgressBar,
        val dlStats: TextView,
        val atSection: LinearLayout,
        val atTitle: TextView,
        val atStatus: TextView,
        val atProgress: ProgressBar,
    )

    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = attach(activity)
            override fun onActivityPaused(activity: Activity) = detach(activity)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                sessions.remove(activity)
            }
        })
    }

    private fun attach(activity: Activity) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        detach(activity)

        val dp = activity.resources.displayMetrics.density
        fun dpPx(v: Float): Int = (v * dp).toInt()

        val root = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
        }

        val orbSize = dpPx(58f)
        val orb = CircularProgressOrbView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(orbSize, orbSize)
            elevation = dp * 8f
        }

        val (card, cardViews) = buildCard(activity, dp) {
            expanded = false
            applyVisibilityAndPosition(root, orb, card = null)
            renderCurrent(activity)
        }
        card.elevation = dp * 10f

        root.addView(orb)
        root.addView(card)
        content.addView(root)

        setupOrbTouch(activity, root, orb, card, dp)

        val session = Session(root, orb, card, cardViews)
        sessions[activity] = session

        root.post { positionViews(root, orb, card, dp) }

        session.job = scope.launch {
            combine(DownloadService.state, AutoTransferService.state) { dl, at -> dl to at }
                .collect { (dl, at) ->
                    render(activity, session, dl, at, dp)
                }
        }
    }

    private fun detach(activity: Activity) {
        val s = sessions.remove(activity) ?: return
        s.job?.cancel()
        (s.root.parent as? ViewGroup)?.removeView(s.root)
    }

    private fun renderCurrent(activity: Activity) {
        val s = sessions[activity] ?: return
        val dp = activity.resources.displayMetrics.density
        render(activity, s, DownloadService.state.value, AutoTransferService.state.value, dp)
    }

    private fun buildCard(
        ctx: Context,
        dp: Float,
        onCollapse: () -> Unit,
    ): Pair<LinearLayout, CardViews> {
        fun dpPx(v: Float): Int = (v * dp).toInt()

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp * 16f
            setColor(ContextCompat.getColor(ctx, R.color.nx_surface_container_high))
            setStroke(dpPx(1f), ContextCompat.getColor(ctx, R.color.nx_outline_variant))
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            setPadding(dpPx(14f), dpPx(12f), dpPx(14f), dpPx(12f))
            layoutParams = FrameLayout.LayoutParams(dpPx(272f), ViewGroup.LayoutParams.WRAP_CONTENT)
            visibility = View.GONE
            isClickable = true
        }

        // Header row
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(ctx).apply {
            text = ctx.getString(R.string.transfer_overlay_title)
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_on_surface))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnCollapse = TextView(ctx).apply {
            text = ctx.getString(R.string.transfer_overlay_collapse)
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_primary))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dpPx(8f), dpPx(4f), dpPx(4f), dpPx(4f))
            setOnClickListener { onCollapse() }
        }
        header.addView(title)
        header.addView(btnCollapse)
        card.addView(header)

        // Manual download section
        val dlSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(8f)
            layoutParams = lp
            visibility = View.GONE
        }
        val dlTitle = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_on_surface))
            textSize = 12.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val dlProgress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(4f)
            layoutParams = lp
        }
        val dlStats = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_primary))
            textSize = 11.5f
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(2f)
            layoutParams = lp
        }
        dlSection.addView(dlTitle)
        dlSection.addView(dlProgress)
        dlSection.addView(dlStats)
        card.addView(dlSection)

        // Auto-transfer section
        val atSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(10f)
            layoutParams = lp
            visibility = View.GONE
        }
        val atHeader = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val atTitle = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_on_surface))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnStopAt = TextView(ctx).apply {
            text = ctx.getString(R.string.auto_transfer_stop)
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_error))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(dpPx(8f), dpPx(2f), dpPx(4f), dpPx(2f))
            setOnClickListener { AutoTransferService.stop(ctx) }
        }
        atHeader.addView(atTitle)
        atHeader.addView(btnStopAt)

        val atStatus = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.nx_on_surface_variant))
            textSize = 11.5f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(3f)
            layoutParams = lp
        }
        val atProgress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = dpPx(4f)
            layoutParams = lp
            visibility = View.GONE
        }
        atSection.addView(atHeader)
        atSection.addView(atStatus)
        atSection.addView(atProgress)
        card.addView(atSection)

        return card to CardViews(dlSection, dlTitle, dlProgress, dlStats, atSection, atTitle, atStatus, atProgress)
    }

    private fun setupOrbTouch(
        activity: Activity,
        root: FrameLayout,
        orb: CircularProgressOrbView,
        card: LinearLayout,
        dp: Float,
    ) {
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        orb.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx.toDouble(), dy.toDouble()) > slop) {
                        dragging = true
                    }
                    if (dragging) {
                        val margin = dp * 8f
                        val topLimit = dp * 48f
                        val bottomLimit = (root.height - v.height - dp * 56f).coerceAtLeast(topLimit)
                        val maxX = (root.width - v.width - margin).coerceAtLeast(margin)
                        v.x = (startX + dx).coerceIn(margin, maxX)
                        v.y = (startY + dy).coerceIn(topLimit, bottomLimit)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val centerX = v.x + v.width / 2f
                        dockRight = centerX >= root.width / 2f
                        val usableH = (root.height - v.height).coerceAtLeast(1)
                        verticalFraction = (v.y / usableH).coerceIn(0.08f, 0.88f)
                        val edgeMargin = dp * 12f
                        val targetX = if (dockRight) {
                            (root.width - v.width - edgeMargin).coerceAtLeast(edgeMargin)
                        } else {
                            edgeMargin
                        }
                        v.animate().x(targetX).setDuration(150L).start()
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        expanded = true
                        positionViews(root, orb, card, dp)
                        renderCurrent(activity)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun positionViews(root: FrameLayout, orb: View, card: View, dp: Float) {
        if (root.width <= 0 || root.height <= 0) return
        val edgeMargin = dp * 12f
        val topLimit = dp * 48f
        val orbH = orb.height.takeIf { it > 0 } ?: (dp * 58f).toInt()
        val orbW = orb.width.takeIf { it > 0 } ?: (dp * 58f).toInt()
        val bottomLimit = (root.height - orbH - dp * 56f).coerceAtLeast(topLimit)

        orb.x = if (dockRight) (root.width - orbW - edgeMargin).coerceAtLeast(edgeMargin) else edgeMargin
        orb.y = (verticalFraction * (root.height - orbH)).coerceIn(topLimit, bottomLimit)

        val cardW = card.width.takeIf { it > 0 } ?: (dp * 272f).toInt()
        val cardH = card.height.takeIf { it > 0 } ?: (dp * 140f).toInt()
        val cardMaxX = (root.width - cardW - edgeMargin).coerceAtLeast(edgeMargin)
        val cardBottomLimit = (root.height - cardH - dp * 56f).coerceAtLeast(topLimit)
        card.x = if (dockRight) cardMaxX else edgeMargin
        card.y = (orb.y - dp * 20f).coerceIn(topLimit, cardBottomLimit)
    }

    private fun applyVisibilityAndPosition(root: FrameLayout, orb: View, card: View?) {
        orb.visibility = if (expanded) View.GONE else View.VISIBLE
        card?.visibility = if (expanded) View.VISIBLE else View.GONE
    }

    private fun render(
        ctx: Context,
        s: Session,
        dl: DownloadService.State,
        at: AutoTransferService.State,
        dp: Float,
    ) {
        val visible = dl.running || at.running
        if (!visible) {
            s.root.visibility = View.GONE
            expanded = false
            return
        }
        s.root.visibility = View.VISIBLE
        s.orb.visibility = if (expanded) View.GONE else View.VISIBLE
        s.card.visibility = if (expanded) View.VISIBLE else View.GONE

        // Update circular orb (prioritize active byte transfer: manual download or auto-transfer)
        if (dl.running) {
            val pct = dl.progressPercent
            s.orb.update(
                primaryText = "${dl.currentIndex}/${dl.totalCount}",
                secondaryText = if (pct >= 0) "$pct%" else "...",
                progress = if (pct >= 0) pct / 100f else -1f,
                idleConnected = false,
            )
        } else if (at.running) {
            if (at.activeFileName != null) {
                val donePlusCurrent = at.transferredCount + 1
                val totalKnown = donePlusCurrent + at.queuedCount
                val pct = at.progressPercent
                s.orb.update(
                    primaryText = "$donePlusCurrent/$totalKnown",
                    secondaryText = if (pct >= 0) "$pct%" else "...",
                    progress = if (pct >= 0) pct / 100f else -1f,
                    idleConnected = false,
                )
            } else {
                s.orb.update(
                    primaryText = "${at.transferredCount}",
                    secondaryText = if (at.connected) "SSE" else "...",
                    progress = 0f,
                    idleConnected = at.connected,
                )
            }
        }

        // Update expanded card
        val cv = s.cardViews
        if (dl.running && dl.currentFileName != null) {
            cv.dlSection.visibility = View.VISIBLE
            cv.dlTitle.text = ctx.getString(
                R.string.gallery_dl_progress_fmt,
                dl.currentIndex,
                dl.totalCount,
                dl.currentFileName,
            )
            val pct = dl.progressPercent
            cv.dlProgress.isIndeterminate = pct < 0
            if (pct >= 0) cv.dlProgress.progress = pct
            val spd = formatSpeed(dl.speedBytesPerSec)
            cv.dlStats.text = if (pct >= 0) ctx.getString(R.string.gallery_dl_stats_fmt, pct, spd) else spd
        } else {
            cv.dlSection.visibility = View.GONE
        }

        if (at.running) {
            cv.atSection.visibility = View.VISIBLE
            cv.atTitle.text = "${ctx.getString(R.string.auto_transfer_title)} · ${modeLabel(ctx, at.mode)}"
            val active = at.activeFileName
            if (active != null) {
                val pct = at.progressPercent
                cv.atProgress.visibility = View.VISIBLE
                cv.atProgress.isIndeterminate = pct < 0
                if (pct >= 0) cv.atProgress.progress = pct
                val base = if (pct >= 0) {
                    ctx.getString(R.string.auto_transfer_sub_receiving_fmt, active, pct, formatSpeed(at.speedBytesPerSec))
                } else {
                    ctx.getString(R.string.auto_transfer_sub_receiving_indet_fmt, active)
                }
                val q = if (at.queuedCount > 0) ctx.getString(R.string.auto_transfer_queue_suffix_fmt, at.queuedCount) else ""
                cv.atStatus.text = base + q
            } else {
                cv.atProgress.visibility = View.GONE
                cv.atStatus.text = when {
                    !at.connected -> ctx.getString(R.string.auto_transfer_notif_reconnecting)
                    at.transferredCount > 0 && at.lastPhotoName != null -> ctx.getString(
                        R.string.auto_transfer_notif_synced_fmt,
                        at.transferredCount,
                        at.lastPhotoName,
                    )
                    else -> ctx.getString(R.string.auto_transfer_notif_listening_fmt, modeLabel(ctx, at.mode))
                }
            }
        } else {
            cv.atSection.visibility = View.GONE
        }

        if (expanded) {
            s.card.post { positionViews(s.root, s.orb, s.card, dp) }
        }
    }

    private fun modeLabel(ctx: Context, mode: AutoTransferMode): String = when (mode) {
        AutoTransferMode.JPG_ONLY -> ctx.getString(R.string.auto_transfer_mode_jpg)
        AutoTransferMode.JPG_AND_RAW -> ctx.getString(R.string.auto_transfer_mode_jpg_raw)
        AutoTransferMode.PREVIEW_ONLY -> ctx.getString(R.string.auto_transfer_mode_preview)
    }

    private fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> "%.1f MB/s".format(bytesPerSec / 1024.0 / 1024.0)
        bytesPerSec >= 1024L -> "%d KB/s".format(bytesPerSec / 1024L)
        else -> "%d B/s".format(bytesPerSec.coerceAtLeast(0L))
    }

    /** Custom circular progress orb showing an outer ring + `x/x` + percentage. */
    private class CircularProgressOrbView(ctx: Context) : View(ctx) {
        private val dp = resources.displayMetrics.density

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(ctx, R.color.nx_surface_container_high)
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp * 3.5f
            color = ContextCompat.getColor(ctx, R.color.nx_outline_variant)
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp * 3.5f
            strokeCap = Paint.Cap.ROUND
            color = ContextCompat.getColor(ctx, R.color.nx_primary)
        }
        private val okDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(ctx, R.color.nx_ok)
        }
        private val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(ctx, R.color.nx_on_surface)
            textSize = dp * 12.5f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(ctx, R.color.nx_primary)
            textSize = dp * 9.5f
            textAlign = Paint.Align.CENTER
        }

        private val ringRect = RectF()
        private var primaryText = ""
        private var secondaryText = ""
        private var progress = 0f
        private var idleConnected = false
        private var spinAngle = -90f

        fun update(primaryText: String, secondaryText: String, progress: Float, idleConnected: Boolean) {
            val changed = this.primaryText != primaryText ||
                this.secondaryText != secondaryText ||
                abs(this.progress - progress) > 0.005f ||
                this.idleConnected != idleConnected
            if (!changed) return
            this.primaryText = primaryText
            this.secondaryText = secondaryText
            this.progress = progress
            this.idleConnected = idleConnected
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy) - dp * 2f
            if (r <= 0f) return

            canvas.drawCircle(cx, cy, r, bgPaint)

            val pad = dp * 3.5f
            ringRect.set(cx - r + pad, cy - r + pad, cx + r - pad, cy + r - pad)
            canvas.drawOval(ringRect, trackPaint)

            if (progress < 0f) {
                spinAngle = (spinAngle + 12f) % 360f
                canvas.drawArc(ringRect, spinAngle, 100f, false, arcPaint)
                postInvalidateOnAnimation()
            } else if (progress > 0f) {
                canvas.drawArc(ringRect, -90f, 360f * progress.coerceIn(0f, 1f), false, arcPaint)
            } else if (idleConnected) {
                canvas.drawCircle(cx, cy - r + dp * 10f, dp * 3f, okDotPaint)
            }

            canvas.drawText(primaryText, cx, cy + dp * 2f, primaryTextPaint)
            canvas.drawText(secondaryText, cx, cy + dp * 13f, secondaryTextPaint)
        }
    }
}
