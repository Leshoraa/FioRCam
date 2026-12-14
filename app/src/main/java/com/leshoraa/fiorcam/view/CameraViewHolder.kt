/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.view

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.TextureView
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.leshoraa.fiorcam.R
import com.leshoraa.fiorcam.model.CameraMode
import com.leshoraa.fiorcam.model.DeviceOrientation
import com.leshoraa.fiorcam.model.EisMode
import com.leshoraa.fiorcam.model.FlashMode
import com.leshoraa.fiorcam.model.GuideMode
import com.leshoraa.fiorcam.model.VideoQuality
import java.util.Locale
import kotlin.math.abs

/**
 * CameraViewHolder - View layer owning activity_main bindings and animations.
 * @activity: Host Activity providing the inflated layout and resources.
 *
 * Isolates all View lookups, header popups, mode-switcher glides, recording
 * chrome transitions, zoom capsule visuals, and save progress shifts from
 * camera hardware and storage logic.
 */
class CameraViewHolder(private val activity: Activity) {

    data class PopupOption(
        val label: String,
        val isSelected: Boolean,
        val keepOpenOnSelect: Boolean = false,
        val onSelect: () -> Unit
    )

    data class SettingsRow(
        val title: String,
        val value: String,
        val isActive: Boolean,
        val keepOpenOnSelect: Boolean = false,
        val onClick: () -> Unit
    )

    val root: View = activity.findViewById(R.id.main)
    val viewfinderContainer: FrameLayout = activity.findViewById(R.id.viewfinder_container)
    val previewClipBox: FrameLayout = activity.findViewById(R.id.preview_clip_box)
    val textureView: TextureView = activity.findViewById(R.id.camera_preview)
    val overlayView: ViewfinderOverlayView = activity.findViewById(R.id.viewfinder_overlay)
    val shutterFlash: View = activity.findViewById(R.id.shutter_flash)
    val recTimerPill: LinearLayout = activity.findViewById(R.id.rec_timer_pill)
    val tvRecTimer: TextView = activity.findViewById(R.id.tv_rec_timer)
    val tvCountdown: TextView = activity.findViewById(R.id.tv_countdown)

    val topBar: View = activity.findViewById(R.id.top_bar)
    val headerButtonsGroup: LinearLayout = activity.findViewById(R.id.header_buttons_group)
    val btnFlash: ImageButton = activity.findViewById(R.id.btn_flash)
    val btnRatio: TextView = activity.findViewById(R.id.btn_ratio)
    val btnHdr: TextView = activity.findViewById(R.id.btn_hdr)
    val btnEis: ImageButton = activity.findViewById(R.id.btn_eis)
    val btnTimerWrap: FrameLayout = activity.findViewById(R.id.btn_timer_wrap)
    val iconTimer: ImageView = activity.findViewById(R.id.icon_timer)
    val tvTimerBadge: TextView = activity.findViewById(R.id.tv_timer_badge)
    val btnQuality: TextView = activity.findViewById(R.id.btn_quality)
    val btnSettings: ImageButton = activity.findViewById(R.id.btn_settings)
    val headerPopupCard: MorphPopupView = activity.findViewById(R.id.header_popup_card)
    val saveProgressView: SaveProgressView = activity.findViewById(R.id.save_progress_view)

    val tvZoomBadge: TextView = activity.findViewById(R.id.tv_zoom_badge)
    val zoomCapsule: FrameLayout = activity.findViewById(R.id.zoom_capsule)
    val zoomActivePill: View = activity.findViewById(R.id.zoom_active_pill)
    val btnZoom1x: TextView = activity.findViewById(R.id.btn_zoom_1x)
    val btnZoom2x: TextView = activity.findViewById(R.id.btn_zoom_2x)

    val bottomDeck: LinearLayout = activity.findViewById(R.id.bottom_deck)
    val proBar: LinearLayout = activity.findViewById(R.id.pro_bar)
    val btnProEv: TextView = activity.findViewById(R.id.btn_pro_ev)
    val btnProWb: TextView = activity.findViewById(R.id.btn_pro_wb)
    val btnProMono: TextView = activity.findViewById(R.id.btn_pro_mono)

    val modeContainer: View = activity.findViewById(R.id.mode_container)
    val modeRow: LinearLayout = activity.findViewById(R.id.mode_row)
    val modeVideo: TextView = activity.findViewById(R.id.mode_video)
    val modePhoto: TextView = activity.findViewById(R.id.mode_photo)
    val modePro: TextView = activity.findViewById(R.id.mode_pro)
    val modeDot: View = activity.findViewById(R.id.mode_dot)

    val btnGallery: ImageView = activity.findViewById(R.id.btn_gallery)
    val btnShutter: FrameLayout = activity.findViewById(R.id.btn_shutter)
    val shutterInner: View = activity.findViewById(R.id.shutter_inner)
    val btnFlip: ImageButton = activity.findViewById(R.id.btn_flip)

    val density: Float = activity.resources.displayMetrics.density
    val screenWidthPx: Int = activity.resources.displayMetrics.widthPixels

    private var openPopupId: String? = null
    private var lastAnimatedZoomPill2x = false
    private var headerWidthAnim: ValueAnimator? = null

    val isPopupOpen: Boolean
        get() = openPopupId != null

    fun isTouchInsideBottomDeck(rawY: Float): Boolean {
        val loc = IntArray(2)
        bottomDeck.getLocationInWindow(loc)
        return rawY >= loc[1]
    }

    fun toggleHeaderPopup(
        id: String,
        anchor: View,
        options: List<PopupOption>,
        maxPerRow: Int = 4
    ) {
        if (openPopupId == id && headerPopupCard.isShowing()) {
            dismissHeaderPopup()
            return
        }
        openPopupId = id
        anchor.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

        val black = ContextCompat.getColor(activity, R.color.fiored_black)
        val muted = ContextCompat.getColor(activity, R.color.fiored_muted)

        val row = headerPopupCard.getContentRow()
        row.removeAllViews()

        val isCompactSingleRow = (options.size <= maxPerRow && options.size >= 5)

        fun buildOptionView(opt: PopupOption): TextView = TextView(activity).apply {
            text = opt.label
            textSize = if (isCompactSingleRow) 11.5f else 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            val ph = ((if (isCompactSingleRow) 10 else 14) * density).toInt()
            val pv = (7 * density).toInt()
            setPadding(ph, pv, ph, pv)
            minWidth = ((if (isCompactSingleRow) 44 else 54) * density).toInt()
            if (opt.isSelected) {
                setBackgroundResource(R.drawable.bg_pill_white)
                setTextColor(black)
            } else {
                background = null
                setTextColor(muted)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                opt.onSelect()
                if (!opt.keepOpenOnSelect) {
                    dismissHeaderPopup()
                }
            }
        }

        if (options.size <= maxPerRow) {
            row.orientation = LinearLayout.HORIZONTAL
            val gap = ((if (isCompactSingleRow) 3 else 4) * density).toInt()
            options.forEachIndexed { idx, opt ->
                val tv = buildOptionView(opt)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt()
                ).apply {
                    if (idx > 0) marginStart = gap
                }
                row.addView(tv, lp)
            }
        } else {
            row.orientation = LinearLayout.VERTICAL
            row.gravity = Gravity.CENTER_HORIZONTAL
            options.chunked(maxPerRow).forEachIndexed { rIdx, chunk ->
                val subRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                chunk.forEachIndexed { cIdx, opt ->
                    val tv = buildOptionView(opt)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (34 * density).toInt()
                    ).apply {
                        if (cIdx > 0) marginStart = (4 * density).toInt()
                    }
                    subRow.addView(tv, lp)
                }
                val rlp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rIdx > 0) topMargin = (5 * density).toInt()
                }
                row.addView(subRow, rlp)
            }
        }

        headerPopupCard.openFrom(topBar)
    }

    fun toggleSettingsPopup(anchor: View, rows: List<SettingsRow>) {
        if (openPopupId == "settings" && headerPopupCard.isShowing()) {
            dismissHeaderPopup()
            return
        }
        openPopupId = "settings"
        anchor.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

        val white = ContextCompat.getColor(activity, R.color.fiored_white)
        val black = ContextCompat.getColor(activity, R.color.fiored_black)
        val muted = ContextCompat.getColor(activity, R.color.fiored_muted)

        val container = headerPopupCard.getContentRow()
        container.removeAllViews()
        container.orientation = LinearLayout.VERTICAL
        container.gravity = Gravity.CENTER_HORIZONTAL

        val rowW = (232 * density).toInt()
        val rowH = (38 * density).toInt()
        val rowPadH = (12 * density).toInt()

        rows.forEachIndexed { idx, item ->
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(rowPadH, 0, (6 * density).toInt(), 0)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    item.onClick()
                    if (!item.keepOpenOnSelect) {
                        dismissHeaderPopup()
                    }
                }
            }

            val titleTv = TextView(activity).apply {
                text = item.title
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(white)
                maxLines = 1
            }

            val badgeTv = TextView(activity).apply {
                text = item.value
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                val ph = (11 * density).toInt()
                setPadding(ph, 0, ph, 0)
                minWidth = (56 * density).toInt()
                if (item.isActive) {
                    setBackgroundResource(R.drawable.bg_pill_white)
                    setTextColor(black)
                } else {
                    setBackgroundResource(R.drawable.bg_pill_active)
                    setTextColor(muted)
                }
            }

            line.addView(
                titleTv,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            line.addView(
                badgeTv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (28 * density).toInt()
                )
            )

            val rlp = LinearLayout.LayoutParams(rowW, rowH).apply {
                if (idx > 0) topMargin = (3 * density).toInt()
            }
            container.addView(line, rlp)
        }

        headerPopupCard.openFrom(topBar)
    }

    fun dismissHeaderPopup() {
        if (!headerPopupCard.isShowing()) {
            openPopupId = null
            return
        }
        openPopupId = null
        headerPopupCard.close()
    }

    fun renderMode(mode: CameraMode, isRecording: Boolean, animated: Boolean) {
        val white = ContextCompat.getColor(activity, R.color.fiored_white)
        val muted = ContextCompat.getColor(activity, R.color.fiored_muted)

        listOf(
            CameraMode.VIDEO to modeVideo,
            CameraMode.PHOTO to modePhoto,
            CameraMode.PRO to modePro
        ).forEach { (m, tv) ->
            tv.setTextColor(if (m == mode) white else muted)
        }

        val slotPx = 84f * density
        val targetTx = when (mode) {
            CameraMode.VIDEO -> slotPx
            CameraMode.PHOTO -> 0f
            CameraMode.PRO -> -slotPx
        }
        if (animated) {
            modeRow.animate()
                .translationX(targetTx)
                .setDuration(260L)
                .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
                .withLayer()
                .start()
        } else {
            modeRow.translationX = targetTx
        }

        if (mode == CameraMode.PRO) {
            if (proBar.visibility != View.VISIBLE) {
                proBar.alpha = 0f
                proBar.visibility = View.VISIBLE
                proBar.animate().alpha(1f).setDuration(180L).start()
            }
        } else {
            proBar.visibility = View.GONE
        }
        renderShutter(mode, isRecording)
    }

    fun renderShutter(mode: CameraMode, isRecording: Boolean) {
        val lp = shutterInner.layoutParams as FrameLayout.LayoutParams
        if (mode == CameraMode.VIDEO && isRecording) {
            val size = (28 * density).toInt()
            lp.width = size
            lp.height = size
            shutterInner.setBackgroundResource(R.drawable.bg_shutter_video_rec)
        } else {
            val size = (64 * density).toInt()
            lp.width = size
            lp.height = size
            shutterInner.setBackgroundResource(R.drawable.bg_shutter_photo)
        }
        shutterInner.layoutParams = lp
    }

    fun animateShutterPress() {
        btnShutter.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).withEndAction {
            btnShutter.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }.start()
    }

    fun animateShutterFlash() {
        shutterFlash.alpha = 0.7f
        shutterFlash.animate().alpha(0f).setDuration(180).start()
    }

    fun animateFlipButton() {
        btnFlip.animate().rotationBy(180f).setDuration(260L).withLayer().start()
    }

    fun renderHdrEis(isHdrEnabled: Boolean, eisMode: EisMode, isVideoMode: Boolean) {
        val white = ContextCompat.getColor(activity, R.color.fiored_white)
        val muted = ContextCompat.getColor(activity, R.color.fiored_muted)
        btnHdr.background = null
        btnHdr.setTextColor(if (isHdrEnabled) white else muted)
        val eisIcon = when {
            !isVideoMode || eisMode == EisMode.OFF -> R.drawable.ic_eis_off
            eisMode == EisMode.GYRO -> R.drawable.ic_eis_gyro
            else -> R.drawable.ic_eis_on
        }
        btnEis.setImageResource(eisIcon)
    }

    fun renderOrientation(orientation: DeviceOrientation, animated: Boolean = true) {
        val targetDeg = orientation.uiRotationDeg
        val ease = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        val targets = listOf<View>(
            btnFlash,
            btnEis,
            btnTimerWrap,
            btnSettings,
            btnFlip,
            btnGallery,
            btnZoom1x,
            btnZoom2x
        )
        targets.forEach { v ->
            if (animated) {
                v.animate()
                    .rotation(targetDeg)
                    .setDuration(220L)
                    .setInterpolator(ease)
                    .withLayer()
                    .start()
            } else {
                v.rotation = targetDeg
            }
        }
    }

    fun renderFlash(flashMode: FlashMode) {
        val res = when (flashMode) {
            FlashMode.OFF -> R.drawable.ic_flash_off
            FlashMode.AUTO -> R.drawable.ic_flash_auto
            FlashMode.ON -> R.drawable.ic_flash_on
        }
        btnFlash.setImageResource(res)
    }

    fun renderTimerBadge(timerSeconds: Int) {
        if (timerSeconds == 0) {
            iconTimer.visibility = View.VISIBLE
            tvTimerBadge.visibility = View.GONE
        } else {
            iconTimer.visibility = View.GONE
            tvTimerBadge.visibility = View.VISIBLE
            tvTimerBadge.text = "${timerSeconds}s"
        }
    }

    fun renderRatio(isRatio16x9: Boolean, orientation: DeviceOrientation = DeviceOrientation.PORTRAIT) {
        btnRatio.text = when {
            isRatio16x9 && orientation.isLandscape -> "16:9"
            isRatio16x9 -> "9:16"
            orientation.isLandscape -> "4:3"
            else -> "3:4"
        }
    }

    fun renderQuality(label: String) {
        btnQuality.text = label
    }

    fun renderGuide(mode: GuideMode) {
        overlayView.guideMode = mode
    }

    fun renderProEv(ev: Int) {
        val sign = if (ev > 0) "+" else ""
        btnProEv.text = "EV $sign$ev"
    }

    fun renderProWb(label: String) {
        btnProWb.text = label
    }

    fun renderProMono(isMono: Boolean) {
        btnProMono.text = if (isMono) "B&W" else "COLOR"
    }

    fun renderThumbnail(bitmap: Bitmap?) {
        if (bitmap != null) {
            btnGallery.setImageBitmap(bitmap)
        }
    }

    fun renderZoomCapsule(
        isZoom2x: Boolean,
        shownZoom: Float,
        tapDurationMs: Long,
        animated: Boolean = false,
        fastPill: Boolean = false
    ) {
        val black = ContextCompat.getColor(activity, R.color.fiored_black)
        val muted = ContextCompat.getColor(activity, R.color.fiored_muted)
        val slidePx = 40f * density
        val targetTx = if (isZoom2x) slidePx else 0f

        if (!isZoom2x) {
            btnZoom1x.text = if (shownZoom > 1.05f) formatZoomLabel(shownZoom) else "1x"
            btnZoom2x.text = "2x"
            btnZoom1x.setTextColor(black)
            btnZoom2x.setTextColor(muted)
        } else {
            btnZoom1x.text = "1x"
            btnZoom2x.text = formatZoomLabel(shownZoom)
            btnZoom2x.setTextColor(black)
            btnZoom1x.setTextColor(muted)
        }

        if (!animated) {
            zoomActivePill.animate().cancel()
            zoomActivePill.translationX = targetTx
            lastAnimatedZoomPill2x = isZoom2x
        } else if (isZoom2x != lastAnimatedZoomPill2x) {
            /* Trigger slide only on side crossing so continuous drags stay smooth. */
            lastAnimatedZoomPill2x = isZoom2x
            zoomActivePill.animate().cancel()
            zoomActivePill.animate()
                .translationX(targetTx)
                .setDuration(if (fastPill) 260L else tapDurationMs)
                .setInterpolator(
                    if (fastPill) PathInterpolator(0.25f, 0.1f, 0.25f, 1f)
                    else PathInterpolator(0.22f, 0.08f, 0.20f, 1f)
                )
                .withLayer()
                .start()
        }
    }

    fun showZoomBadge(zoom: Float) {
        tvZoomBadge.text = String.format(Locale.US, "%.1fx", zoom)
        if (tvZoomBadge.visibility != View.VISIBLE) {
            tvZoomBadge.alpha = 0f
            tvZoomBadge.visibility = View.VISIBLE
            tvZoomBadge.animate().alpha(1f).setDuration(140L).start()
        }
    }

    fun updateZoomBadgeIfVisible(zoom: Float) {
        if (tvZoomBadge.visibility == View.VISIBLE) {
            tvZoomBadge.text = String.format(Locale.US, "%.1fx", zoom)
        }
    }

    fun hideZoomBadge() {
        tvZoomBadge.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { tvZoomBadge.visibility = View.GONE }
            .start()
    }

    fun showCountdownTick(secondsRemaining: Int) {
        tvCountdown.elevation = 12f * density
        tvCountdown.visibility = View.VISIBLE
        tvCountdown.bringToFront()
        tvCountdown.text = secondsRemaining.toString()
        tvCountdown.scaleX = 1.35f
        tvCountdown.scaleY = 1.35f
        tvCountdown.alpha = 0.25f
        tvCountdown.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
            .start()
        tvCountdown.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun hideCountdown() {
        tvCountdown.visibility = View.GONE
    }

    fun renderRecordingElapsed(elapsedSeconds: Long) {
        val min = elapsedSeconds / 60
        val sec = elapsedSeconds % 60
        tvRecTimer.text = String.format(Locale.US, "%02d:%02d", min, sec)
    }

    fun adjustPreviewAspectRatio(camW: Int, camH: Int, isFull16x9: Boolean) {
        val barBg = if (isFull16x9) {
            Color.TRANSPARENT
        } else {
            ContextCompat.getColor(activity, R.color.fiored_obsidian)
        }
        topBar.setBackgroundColor(barBg)
        bottomDeck.setBackgroundColor(barBg)

        viewfinderContainer.post {
            val cw = viewfinderContainer.width
            val ch = viewfinderContainer.height
            if (cw <= 0 || ch <= 0 || camW <= 0 || camH <= 0) return@post
            val aspect = camH.toFloat() / camW.toFloat()
            val fitW = cw
            val fitH = (cw / aspect).toInt()
            if (isFull16x9) {
                previewClipBox.layoutParams = FrameLayout.LayoutParams(fitW, fitH, Gravity.CENTER)
                overlayView.layoutParams = FrameLayout.LayoutParams(fitW, ch, Gravity.CENTER)
            } else {
                val topOffset = topBar.height
                val lp = FrameLayout.LayoutParams(
                    fitW,
                    fitH,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = topOffset
                }
                previewClipBox.layoutParams = lp
                overlayView.layoutParams = FrameLayout.LayoutParams(
                    fitW,
                    fitH,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = topOffset
                }
            }
        }
    }

    fun animateRecordingChrome(isRecording: Boolean) {
        val ease = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        if (isRecording) {
            dismissHeaderPopup()
            topBar.animate().cancel()
            topBar.animate()
                .translationY(-48f * density)
                .alpha(0f)
                .setDuration(260L)
                .setInterpolator(ease)
                .withLayer()
                .withEndAction { topBar.visibility = View.INVISIBLE }
                .start()

            modeContainer.animate().cancel()
            modeContainer.animate()
                .translationY(16f * density)
                .alpha(0f)
                .setDuration(240L)
                .setInterpolator(ease)
                .withLayer()
                .withEndAction { modeContainer.visibility = View.INVISIBLE }
                .start()

            modeDot.animate().cancel()
            modeDot.animate()
                .translationY(16f * density)
                .alpha(0f)
                .setDuration(220L)
                .setInterpolator(ease)
                .withLayer()
                .withEndAction { modeDot.visibility = View.INVISIBLE }
                .start()

            recTimerPill.animate().cancel()
            recTimerPill.alpha = 0f
            recTimerPill.translationY = -14f * density
            recTimerPill.visibility = View.VISIBLE
            recTimerPill.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(260L)
                .setInterpolator(ease)
                .withLayer()
                .start()
        } else {
            topBar.animate().cancel()
            topBar.visibility = View.VISIBLE
            topBar.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(280L)
                .setInterpolator(ease)
                .withLayer()
                .start()

            modeContainer.animate().cancel()
            modeContainer.visibility = View.VISIBLE
            modeContainer.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(280L)
                .setInterpolator(ease)
                .withLayer()
                .start()

            modeDot.animate().cancel()
            modeDot.visibility = View.VISIBLE
            modeDot.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(280L)
                .setInterpolator(ease)
                .withLayer()
                .start()

            recTimerPill.animate().cancel()
            recTimerPill.animate()
                .translationY(-14f * density)
                .alpha(0f)
                .setDuration(200L)
                .setInterpolator(ease)
                .withLayer()
                .withEndAction { recTimerPill.visibility = View.GONE }
                .start()
        }
    }

    fun shiftHeaderForSaveProgress(showProgress: Boolean, quality: VideoQuality) {
        val ease = PathInterpolator(0.42f, 0f, 0.20f, 1f)
        val innerW = (topBar.width - topBar.paddingLeft - topBar.paddingRight).coerceAtLeast(0)
        if (innerW <= 0) return

        val gapPx = (6f * density).toInt()
        val barW = (84f * density).toInt()
        if (showProgress) {
            saveProgressView.setBarWidthPx(barW)
            btnQuality.text = quality.resolutionOnly()
        }

        val startW = if (headerButtonsGroup.width > 0) headerButtonsGroup.width else innerW
        val targetW = if (showProgress) {
            (innerW - barW - gapPx).coerceAtLeast((160f * density).toInt())
        } else {
            innerW
        }

        headerWidthAnim?.cancel()
        headerWidthAnim = ValueAnimator.ofInt(startW, targetW).apply {
            duration = 360L
            interpolator = ease
            addUpdateListener { va ->
                val lp = headerButtonsGroup.layoutParams
                lp.width = va.animatedValue as Int
                headerButtonsGroup.layoutParams = lp
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!showProgress) {
                        val lp = headerButtonsGroup.layoutParams
                        lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                        headerButtonsGroup.layoutParams = lp
                        btnQuality.text = quality.label
                    }
                }
            })
            start()
        }
    }

    private fun formatZoomLabel(z: Float): String {
        val rounded = Math.round(z * 10f) / 10f
        return if (abs(rounded - Math.round(rounded)) < 0.05f) {
            "${Math.round(rounded)}x"
        } else {
            String.format(Locale.US, "%.1fx", rounded)
        }
    }
}
