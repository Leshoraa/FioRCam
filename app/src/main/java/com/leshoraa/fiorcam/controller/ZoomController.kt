/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.controller

import android.animation.ValueAnimator
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.PathInterpolator
import com.leshoraa.fiorcam.model.CameraState
import com.leshoraa.fiorcam.view.CameraViewHolder
import kotlin.math.abs

/**
 * ZoomController - 60 fps digital zoom controller for tap, drag, and pinch.
 * @context:       Context for ScaleGestureDetector.
 * @state:         Shared CameraState for recording-duration awareness.
 * @views:         CameraViewHolder for zoom capsule and readout badge updates.
 * @onZoomChanged: Callback delivering clamped zoom factor [1.0, 6.0] to GPU.
 *
 * Drives tap toggles with an S-curve ValueAnimator and continuous drag/pinch
 * gestures with a 60 fps Choreographer damped follower to suppress finger jitter.
 */
class ZoomController(
    context: Context,
    private val state: CameraState,
    private val views: CameraViewHolder,
    private val onZoomChanged: (Float) -> Unit
) {
    companion object {
        const val MAX_DIGITAL_ZOOM = 6.0f
    }

    var currentZoom: Float = 1.0f
        private set

    var isPinching: Boolean = false
        private set

    private var isZoom2x = false
    private var targetDragZoom = 1.0f
    private var isFollowingDrag = false
    private var zoomAnimator: ValueAnimator? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val hideBadgeRunnable = Runnable { views.hideZoomBadge() }

    private val followCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isFollowingDrag) return
            val diff = targetDragZoom - currentZoom
            if (abs(diff) < 0.004f) {
                currentZoom = targetDragZoom
                applyZoom()
                isZoom2x = currentZoom >= 1.95f
                views.renderZoomCapsule(isZoom2x, currentZoom, activeTapDurationMs(), animated = true, fastPill = true)
                views.updateZoomBadgeIfVisible(currentZoom)
                isFollowingDrag = false
                return
            }
            /* Damped inertia eliminates raw touch-sample jitter on 60 fps frames. */
            currentZoom += diff * state.zoomSpeed.dragFollowFactor
            applyZoom()
            isZoom2x = currentZoom >= 1.95f
            views.renderZoomCapsule(isZoom2x, currentZoom, activeTapDurationMs(), animated = true, fastPill = true)
            views.updateZoomBadgeIfVisible(currentZoom)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isPinching = true
                zoomAnimator?.cancel()
                targetDragZoom = currentZoom
                showBadge()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val nextTarget = (targetDragZoom * detector.scaleFactor).coerceIn(1.0f, MAX_DIGITAL_ZOOM)
                showBadge()
                startSmoothFollow(nextTarget)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinching = false
                scheduleHideBadge()
            }
        }
    )

    fun bindCapsuleGesture() {
        var dragStartX = 0f
        var dragStartFactor = 1.0f
        var isDraggingPill = false

        views.zoomCapsule.setOnTouchListener { v, event ->
            val density = views.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartFactor = currentZoom
                    isDraggingPill = false
                    zoomAnimator?.cancel()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragStartX
                    if (!isDraggingPill && abs(dx) > 8f * density) {
                        isDraggingPill = true
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                    if (isDraggingPill) {
                        val halfSpan = (views.screenWidthPx * 0.5f - 24f * density)
                            .coerceAtLeast(120f * density)
                        val nextTarget = if (dx >= 0f) {
                            val p = (dx / halfSpan).coerceIn(0f, 1f)
                            dragStartFactor + (MAX_DIGITAL_ZOOM - dragStartFactor) * p
                        } else {
                            val p = (-dx / halfSpan).coerceIn(0f, 1f)
                            dragStartFactor - (dragStartFactor - 1.0f) * p
                        }.coerceIn(1.0f, MAX_DIGITAL_ZOOM)
                        showBadge()
                        startSmoothFollow(nextTarget)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDraggingPill) {
                        isDraggingPill = false
                        scheduleHideBadge()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val tappedLeft = event.x < (v.width * 0.5f)
                        val goTo2x = if (tappedLeft) {
                            currentZoom < 1.25f
                        } else {
                            !(currentZoom >= 1.85f && currentZoom <= 2.15f)
                        }
                        togglePreset(goTo2x)
                    }
                    true
                }
                else -> false
            }
        }
    }

    fun onPinchTouchEvent(event: MotionEvent) {
        scaleDetector.onTouchEvent(event)
    }

    fun reset(animated: Boolean = false) {
        stopSmoothFollow()
        zoomAnimator?.cancel()
        isZoom2x = false
        currentZoom = 1.0f
        targetDragZoom = 1.0f
        applyZoom()
        views.renderZoomCapsule(isZoom2x, currentZoom, activeTapDurationMs(), animated = animated)
    }

    fun cancelAnimations() {
        stopSmoothFollow()
        zoomAnimator?.cancel()
        mainHandler.removeCallbacks(hideBadgeRunnable)
    }

    private fun activeTapDurationMs(): Long = state.zoomSpeed.durationMs(state.isRecordingVideo)

    private fun togglePreset(zoom2x: Boolean) {
        val targetZoom = if (zoom2x) 2.0f else 1.0f
        if (abs(currentZoom - targetZoom) < 0.02f && zoomAnimator?.isRunning != true) return
        isZoom2x = zoom2x
        views.zoomActivePill.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        views.renderZoomCapsule(isZoom2x, targetZoom, activeTapDurationMs(), animated = true)
        animateZoomTo(targetZoom)
    }

    private fun animateZoomTo(targetZoom: Float) {
        stopSmoothFollow()
        zoomAnimator?.cancel()
        val startZoom = currentZoom
        val clampedTarget = targetZoom.coerceIn(1.0f, MAX_DIGITAL_ZOOM)
        if (abs(startZoom - clampedTarget) < 0.01f) {
            currentZoom = clampedTarget
            applyZoom()
            return
        }
        val anim = ValueAnimator.ofFloat(startZoom, clampedTarget).apply {
            duration = activeTapDurationMs()
            interpolator = PathInterpolator(0.22f, 0.08f, 0.20f, 1f)
            addUpdateListener { va ->
                currentZoom = va.animatedValue as Float
                applyZoom()
            }
        }
        zoomAnimator = anim
        anim.start()
    }

    private fun startSmoothFollow(target: Float) {
        zoomAnimator?.cancel()
        targetDragZoom = target.coerceIn(1.0f, MAX_DIGITAL_ZOOM)
        if (!isFollowingDrag) {
            isFollowingDrag = true
            Choreographer.getInstance().postFrameCallback(followCallback)
        }
    }

    private fun stopSmoothFollow() {
        if (isFollowingDrag) {
            isFollowingDrag = false
            Choreographer.getInstance().removeFrameCallback(followCallback)
        }
    }

    private fun applyZoom() {
        onZoomChanged(currentZoom.coerceIn(1.0f, MAX_DIGITAL_ZOOM))
    }

    private fun showBadge() {
        mainHandler.removeCallbacks(hideBadgeRunnable)
        views.showZoomBadge(currentZoom)
    }

    private fun scheduleHideBadge() {
        mainHandler.removeCallbacks(hideBadgeRunnable)
        mainHandler.postDelayed(hideBadgeRunnable, 850L)
    }
}
