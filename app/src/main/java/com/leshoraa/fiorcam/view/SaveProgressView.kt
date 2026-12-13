/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator

/**
 * SaveProgressView - Inline 38dp header save progress bar and checkmark badge.
 *
 * Displays live compression progress beside the Settings button, then shrinks
 * horizontally while revealing a 38dp obsidian circle with an animated white
 * checkmark before fading out.
 */
class SaveProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private var totalW = 94f * density
    private val pillH = 38f * density
    private val circleD = 38f * density
    private val gapPx = 5f * density
    private var shrunkBarW = totalW - circleD - gapPx

    private val obsidianPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF18181B.toInt()
        style = Paint.Style.FILL
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2E2E34.toInt()
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val rect = RectF()
    private val checkFullPath = Path()
    private val checkDrawPath = Path()
    private val checkMeasure = PathMeasure()

    private var displayedProgress = 0f
    private var shrinkT = 0f
    private var circleScale = 0f
    private var circleAlpha = 0f
    private var checkProgress = 0f
    private var overallAlpha = 1f

    private var progressAnim: ValueAnimator? = null
    private var finishAnim: ValueAnimator? = null
    private var dismissAnim: ValueAnimator? = null

    private val easeInOut = PathInterpolator(0.42f, 0f, 0.20f, 1f)
    private val easeOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    init {
        visibility = GONE
    }

    fun setBarWidthPx(widthPx: Int) {
        val clamped = widthPx.toFloat().coerceAtLeast(64f * density)
        if (clamped != totalW) {
            totalW = clamped
            shrunkBarW = (totalW - circleD - gapPx).coerceAtLeast(18f * density)
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(totalW.toInt(), pillH.toInt())
    }

    fun startSaving() {
        cancelAll()
        displayedProgress = 0.12f
        shrinkT = 0f
        circleScale = 0f
        circleAlpha = 0f
        checkProgress = 0f
        overallAlpha = 1f

        visibility = VISIBLE
        alpha = 0f
        scaleX = 0.85f
        scaleY = 0.85f
        animate().cancel()
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(320L)
            .setInterpolator(easeInOut)
            .start()
        invalidate()
    }

    fun updateProgress(target: Float) {
        val clamped = target.coerceIn(0.12f, 0.96f)
        if (clamped <= displayedProgress + 0.02f) return
        progressAnim?.cancel()
        progressAnim = ValueAnimator.ofFloat(displayedProgress, clamped).apply {
            duration = 200L
            interpolator = easeOut
            addUpdateListener {
                displayedProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun completeAndDismiss(onDismissStart: () -> Unit) {
        progressAnim?.cancel()
        finishAnim?.cancel()
        dismissAnim?.cancel()

        val startProg = displayedProgress
        finishAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 780L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float

                val fillFrac = (t / 0.22f).coerceIn(0f, 1f)
                displayedProgress = startProg + (1f - startProg) * easeOut.getInterpolation(fillFrac)

                val sFrac = ((t - 0.16f) / 0.52f).coerceIn(0f, 1f)
                shrinkT = easeInOut.getInterpolation(sFrac)

                val cFrac = ((t - 0.20f) / 0.48f).coerceIn(0f, 1f)
                circleScale = easeInOut.getInterpolation(cFrac)
                circleAlpha = ((t - 0.20f) / 0.28f).coerceIn(0f, 1f)

                val ckFrac = ((t - 0.52f) / 0.44f).coerceIn(0f, 1f)
                checkProgress = easeOut.getInterpolation(ckFrac)

                invalidate()

                if (t >= 1f) {
                    postDelayed({ fadeOutAndHide(onDismissStart) }, 950L)
                }
            }
            start()
        }
    }

    fun hideImmediate() {
        cancelAll()
        visibility = GONE
    }

    private fun fadeOutAndHide(onDismissStart: () -> Unit) {
        onDismissStart()
        dismissAnim?.cancel()
        dismissAnim = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 300L
            interpolator = easeInOut
            addUpdateListener { va ->
                val v = va.animatedValue as Float
                overallAlpha = v
                alpha = v
                scaleX = 0.85f + 0.15f * v
                scaleY = 0.85f + 0.15f * v
                invalidate()
                if (v <= 0f) {
                    visibility = GONE
                    alpha = 1f
                    scaleX = 1f
                    scaleY = 1f
                }
            }
            start()
        }
    }

    private fun cancelAll() {
        progressAnim?.cancel()
        finishAnim?.cancel()
        dismissAnim?.cancel()
        animate().cancel()
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height * 0.5f
        val a = (overallAlpha * 255).toInt().coerceIn(0, 255)

        val barW = totalW + (shrunkBarW - totalW) * shrinkT
        val radius = minOf(barW, pillH) * 0.5f

        obsidianPaint.alpha = a
        rect.set(0f, 0f, barW, pillH)
        canvas.drawRoundRect(rect, radius, radius, obsidianPaint)

        val padH = 16f * density
        val trackH = 5f * density
        val trackLeft = padH
        val trackRight = barW - padH
        if (trackRight > trackLeft + trackH * 0.8f) {
            val trackTop = cy - trackH * 0.5f
            val trackBottom = cy + trackH * 0.5f
            val tr = trackH * 0.5f
            trackPaint.alpha = a
            rect.set(trackLeft, trackTop, trackRight, trackBottom)
            canvas.drawRoundRect(rect, tr, tr, trackPaint)

            val fillRight = trackLeft + (trackRight - trackLeft) * displayedProgress.coerceIn(0f, 1f)
            fillPaint.alpha = a
            rect.set(
                trackLeft,
                trackTop,
                fillRight.coerceAtLeast(trackLeft + trackH).coerceAtMost(trackRight),
                trackBottom
            )
            canvas.drawRoundRect(rect, tr, tr, fillPaint)
        }

        if (circleAlpha > 0.01f && circleScale > 0.01f) {
            val circleCx = totalW - circleD * 0.5f
            val r = (circleD * 0.5f) * circleScale
            val ca = (circleAlpha * overallAlpha * 255).toInt().coerceIn(0, 255)

            obsidianPaint.alpha = ca
            canvas.drawCircle(circleCx, cy, r, obsidianPaint)

            if (checkProgress > 0.01f) {
                val s = r * 0.72f
                checkFullPath.reset()
                checkFullPath.moveTo(circleCx - s * 0.46f, cy + s * 0.02f)
                checkFullPath.lineTo(circleCx - s * 0.10f, cy + s * 0.36f)
                checkFullPath.lineTo(circleCx + s * 0.48f, cy - s * 0.30f)

                checkMeasure.setPath(checkFullPath, false)
                checkDrawPath.reset()
                checkMeasure.getSegment(0f, checkMeasure.length * checkProgress, checkDrawPath, true)

                checkPaint.alpha = ca
                canvas.drawPath(checkDrawPath, checkPaint)
            }
        }
    }
}
