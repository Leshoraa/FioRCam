/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.leshoraa.fiorcam.model.GuideMode
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * ViewfinderOverlayView - Composition guides, focus reticle, and EV slider.
 *
 * Renders photography/videography framing overlays and a 4-corner focus box
 * with a vertical exposure sun indicator directly on the viewfinder canvas.
 */
class ViewfinderOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var guideMode: GuideMode = GuideMode.RULE_OF_THIRDS
        set(value) {
            field = value
            invalidate()
        }

    var exposureRatio: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private var focusX = -1f
    private var focusY = -1f
    private var focusAlpha = 0f

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x44FFFFFF
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val accentGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        strokeWidth = 1.35f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val dashedGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x48FFFFFF
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.FILL
    }

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 1.6f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fillWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }

    private val sliderTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x77FFFFFF
        strokeWidth = 1.4f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val spiralPath = Path()
    private val arcRect = RectF()

    private val fadeRunnable = Runnable {
        focusAlpha = 0f
        invalidate()
    }

    fun showFocusAt(x: Float, y: Float) {
        focusX = x
        focusY = y
        focusAlpha = 1f
        removeCallbacks(fadeRunnable)
        postDelayed(fadeRunnable, 2600L)
        invalidate()
    }

    fun isFocusVisible(): Boolean = focusAlpha > 0f

    fun keepFocusAlive() {
        if (focusAlpha > 0f) {
            removeCallbacks(fadeRunnable)
            postDelayed(fadeRunnable, 2600L)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        when (guideMode) {
            GuideMode.OFF -> {}
            GuideMode.RULE_OF_THIRDS -> drawRuleOfThirds(canvas, w, h)
            GuideMode.GOLDEN_RATIO -> drawGoldenRatio(canvas, w, h)
            GuideMode.GOLDEN_SPIRAL -> drawGoldenSpiral(canvas, w, h)
            GuideMode.LEADING_LINES -> drawLeadingLines(canvas, w, h)
            GuideMode.CINEMA -> drawCinemaGuides(canvas, w, h)
            GuideMode.SQUARE -> drawSquareGuide(canvas, w, h)
        }

        if (focusAlpha > 0f && focusX >= 0f && focusY >= 0f) {
            drawFocusReticle(canvas, w, h)
        }
    }

    private fun drawFocusReticle(canvas: Canvas, w: Float, h: Float) {
        val boxHalf = 34f * density
        val corner = 12f * density
        val l = (focusX - boxHalf).coerceIn(16f * density, w - 90f * density)
        val t = (focusY - boxHalf).coerceIn(16f * density, h - boxHalf * 2 - 16f * density)
        val r = l + boxHalf * 2
        val b = t + boxHalf * 2
        val cx = (l + r) * 0.5f
        val cy = (t + b) * 0.5f

        canvas.drawLine(l, t + corner, l, t, reticlePaint)
        canvas.drawLine(l, t, l + corner, t, reticlePaint)
        canvas.drawLine(r - corner, t, r, t, reticlePaint)
        canvas.drawLine(r, t, r, t + corner, reticlePaint)
        canvas.drawLine(l, b - corner, l, b, reticlePaint)
        canvas.drawLine(l, b, l + corner, b, reticlePaint)
        canvas.drawLine(r - corner, b, r, b, reticlePaint)
        canvas.drawLine(r, b, r, b - corner, reticlePaint)

        canvas.drawCircle(cx, cy, 1.8f * density, fillWhitePaint)

        val sx = r + 16f * density
        val st = t - 8f * density
        val sb = b + 8f * density
        canvas.drawLine(sx, st, sx, sb, sliderTrackPaint)

        val sunY = sb - exposureRatio * (sb - st)
        val sunR = 3.2f * density
        canvas.drawCircle(sx, sunY, sunR, fillWhitePaint)
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            val r1 = sunR + 2.2f * density
            val r2 = sunR + 4.4f * density
            canvas.drawLine(
                sx + (cos(angle) * r1).toFloat(),
                sunY + (sin(angle) * r1).toFloat(),
                sx + (cos(angle) * r2).toFloat(),
                sunY + (sin(angle) * r2).toFloat(),
                sliderTrackPaint
            )
        }
    }

    private fun drawRuleOfThirds(canvas: Canvas, w: Float, h: Float) {
        val x1 = w / 3f
        val x2 = w * 2f / 3f
        val y1 = h / 3f
        val y2 = h * 2f / 3f
        canvas.drawLine(x1, 0f, x1, h, gridPaint)
        canvas.drawLine(x2, 0f, x2, h, gridPaint)
        canvas.drawLine(0f, y1, w, y1, gridPaint)
        canvas.drawLine(0f, y2, w, y2, gridPaint)
    }

    private fun drawGoldenRatio(canvas: Canvas, w: Float, h: Float) {
        val x1 = w * 0.381966f
        val x2 = w * 0.618034f
        val y1 = h * 0.381966f
        val y2 = h * 0.618034f
        canvas.drawLine(x1, 0f, x1, h, gridPaint)
        canvas.drawLine(x2, 0f, x2, h, gridPaint)
        canvas.drawLine(0f, y1, w, y1, gridPaint)
        canvas.drawLine(0f, y2, w, y2, gridPaint)
        val r = 2.2f * density
        canvas.drawCircle(x1, y1, r, accentGuidePaint)
        canvas.drawCircle(x2, y1, r, accentGuidePaint)
        canvas.drawCircle(x1, y2, r, accentGuidePaint)
        canvas.drawCircle(x2, y2, r, accentGuidePaint)
    }

    private fun drawGoldenSpiral(canvas: Canvas, w: Float, h: Float) {
        /* 7 nested golden subdivisions curling clockwise into the focal eye. */
        val invPhi = 0.618034f
        var l = 0f
        var t = 0f
        var r = w
        var b = h

        spiralPath.reset()
        spiralPath.moveTo(l, t)
        for (step in 0 until 7) {
            val rw = r - l
            val rh = b - t
            when (step % 4) {
                0 -> {
                    val splitY = t + rh * invPhi
                    val boxH = splitY - t
                    canvas.drawLine(l, splitY, r, splitY, gridPaint)
                    arcRect.set(l - rw, t, r, splitY + boxH)
                    spiralPath.arcTo(arcRect, 270f, 90f, false)
                    t = splitY
                }
                1 -> {
                    val splitX = r - rw * invPhi
                    val boxW = r - splitX
                    canvas.drawLine(splitX, t, splitX, b, gridPaint)
                    arcRect.set(splitX - boxW, t - rh, r, b)
                    spiralPath.arcTo(arcRect, 0f, 90f, false)
                    r = splitX
                }
                2 -> {
                    val splitY = b - rh * invPhi
                    val boxH = b - splitY
                    canvas.drawLine(l, splitY, r, splitY, gridPaint)
                    arcRect.set(l, splitY - boxH, r + rw, b)
                    spiralPath.arcTo(arcRect, 90f, 90f, false)
                    b = splitY
                }
                3 -> {
                    val splitX = l + rw * invPhi
                    val boxW = splitX - l
                    canvas.drawLine(splitX, t, splitX, b, gridPaint)
                    arcRect.set(l, t, splitX + boxW, b + rh)
                    spiralPath.arcTo(arcRect, 180f, 90f, false)
                    l = splitX
                }
            }
        }
        canvas.drawPath(spiralPath, accentGuidePaint)
        canvas.drawCircle((l + r) * 0.5f, (t + b) * 0.5f, 2.5f * density, fillWhitePaint)
    }

    private fun drawLeadingLines(canvas: Canvas, w: Float, h: Float) {
        canvas.drawLine(0f, 0f, w, h, gridPaint)
        canvas.drawLine(w, 0f, 0f, h, gridPaint)

        /* Reciprocal golden triangle perpendiculars from opposite corners. */
        val denom = w * w + h * h
        val t1 = (w * w) / denom
        val px1 = w * t1
        val py1 = h * t1
        canvas.drawLine(w, 0f, px1, py1, dashedGuidePaint)
        canvas.drawLine(0f, h, w - px1, h - py1, dashedGuidePaint)

        val cx = w * 0.5f
        val cy = h * 0.5f
        val cross = 12f * density
        canvas.drawLine(0f, cy, w, cy, dashedGuidePaint)
        canvas.drawLine(cx - cross, cy, cx + cross, cy, accentGuidePaint)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, accentGuidePaint)
    }

    private fun drawCinemaGuides(canvas: Canvas, w: Float, h: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f

        val cinemaH = (w / 2.39f).coerceAtMost(h * 0.72f)
        val topBar = (h - cinemaH) * 0.5f
        val botBar = topBar + cinemaH
        canvas.drawRect(0f, 0f, w, topBar, maskPaint)
        canvas.drawRect(0f, botBar, w, h, maskPaint)
        canvas.drawLine(0f, topBar, w, topBar, accentGuidePaint)
        canvas.drawLine(0f, botBar, w, botBar, accentGuidePaint)

        /* 90% Action Safe and 80% Title Safe broadcast boundaries. */
        canvas.drawRect(w * 0.05f, h * 0.05f, w * 0.95f, h * 0.95f, gridPaint)
        canvas.drawRect(w * 0.10f, h * 0.10f, w * 0.90f, h * 0.90f, dashedGuidePaint)

        val cross = 10f * density
        canvas.drawLine(cx - cross, cy, cx + cross, cy, accentGuidePaint)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, accentGuidePaint)
    }

    private fun drawSquareGuide(canvas: Canvas, w: Float, h: Float) {
        val side = min(w, h)
        val l = (w - side) * 0.5f
        val t = (h - side) * 0.5f
        val r = l + side
        val b = t + side

        if (t > 1f) {
            canvas.drawRect(0f, 0f, w, t, maskPaint)
            canvas.drawRect(0f, b, w, h, maskPaint)
        }
        canvas.drawRect(l, t, r, b, accentGuidePaint)

        val cx = w * 0.5f
        val cy = h * 0.5f
        canvas.drawLine(cx, t, cx, b, dashedGuidePaint)
        canvas.drawLine(l, cy, r, cy, dashedGuidePaint)
    }
}
