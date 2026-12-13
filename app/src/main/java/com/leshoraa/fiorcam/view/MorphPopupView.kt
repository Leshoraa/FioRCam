/*
 * Copyright (C) 2026 FioRed OS - Created by Fioren (Leshoraa)
 */
package com.leshoraa.fiorcam.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * MorphPopupView - Two-stage Center-X circle-to-card morphing header popup.
 *
 * Drops a 40dp circle from behind the top bar and expands it horizontally with
 * a damped spring. Positions content strictly via translationY so parent
 * LayoutParams never mutate and header icons never flicker during animation.
 */
class MorphPopupView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF18181B.toInt()
        style = Paint.Style.FILL
    }
    private val pillRect = RectF()
    private val clipPath = Path()

    private val contentRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val pad = (6 * density).toInt()
        setPadding(pad, pad, pad, pad)
    }

    private val circleSize = 40f * density

    private var startCy = 0f
    private var endCy = 0f
    private var centerX = 0f

    private var startW = circleSize
    private var endW = 200f * density
    private var startH = circleSize
    private var endH = 48f * density

    private var curCy = 0f
    private var curW = 0f
    private var curH = 0f
    private var curProgress = 0f
    private var isOpening = false

    private var animator: ValueAnimator? = null

    private val dropEaseOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val liftEaseIn = PathInterpolator(0.45f, 0f, 0.85f, 0.35f)
    private val contractEase = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    private val expandSpring = Interpolator { t ->
        if (t <= 0f) return@Interpolator 0f
        if (t >= 1f) return@Interpolator 1f
        val zeta = 0.82
        val omega = 7.6
        val wd = omega * sqrt(1.0 - zeta * zeta)
        val decay = exp(-zeta * omega * t)
        (1.0 - decay * (cos(wd * t) + (zeta * omega / wd) * sin(wd * t))).toFloat()
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        visibility = View.INVISIBLE
        addView(
            contentRow,
            LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )
    }

    fun getContentRow(): LinearLayout = contentRow

    fun isShowing(): Boolean = visibility == View.VISIBLE && (isOpening || curProgress > 0.05f)

    fun openFrom(topBar: View) {
        animator?.cancel()
        bgPaint.alpha = 255
        val wasVisible = (visibility == View.VISIBLE && curProgress > 0.35f)

        val unspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        contentRow.measure(unspec, unspec)
        val targetW = contentRow.measuredWidth.toFloat().coerceAtLeast(48f * density)
        val targetH = contentRow.measuredHeight.toFloat().coerceAtLeast(48f * density)

        val myLoc = IntArray(2)
        val barLoc = IntArray(2)
        getLocationInWindow(myLoc)
        topBar.getLocationInWindow(barLoc)

        val containerW = if (width > 0) width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
        centerX = containerW * 0.5f

        val barTopLocal = (barLoc[1] - myLoc[1]).toFloat()
        val barBottomLocal = barTopLocal + topBar.height.toFloat()

        startCy = barTopLocal + topBar.height * 0.5f
        endCy = barBottomLocal + 8f * density + targetH * 0.5f

        contentRow.translationY = endCy - targetH * 0.5f
        contentRow.alpha = 0f

        isOpening = true
        visibility = View.VISIBLE

        if (wasVisible) {
            val fromW = curW
            val fromH = curH
            val fromCy = curCy
            endW = targetW
            endH = targetH

            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 400L
                interpolator = LinearInterpolator()
                addUpdateListener { va ->
                    val raw = va.animatedValue as Float
                    val sp = expandSpring.getInterpolation(raw)
                    curProgress = 1f
                    curCy = fromCy + (endCy - fromCy) * sp
                    curW = (fromW + (endW - fromW) * sp).coerceAtLeast(circleSize)
                    curH = (fromH + (endH - fromH) * sp).coerceAtLeast(circleSize)
                    contentRow.alpha = ((raw - 0.18f) / 0.52f).coerceIn(0f, 1f)
                    invalidate()
                }
            }
            animator = anim
            anim.start()
            return
        }

        startW = circleSize
        startH = circleSize
        endW = targetW
        endH = targetH
        curCy = startCy
        curW = circleSize
        curH = circleSize
        curProgress = 0f

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val raw = va.animatedValue as Float
                curProgress = raw

                val dropFrac = (raw / 0.42f).coerceIn(0f, 1f)
                curCy = startCy + (endCy - startCy) * dropEaseOut.getInterpolation(dropFrac)

                val expFrac = ((raw - 0.36f) / 0.64f).coerceIn(0f, 1f)
                val expEased = expandSpring.getInterpolation(expFrac)
                curW = (circleSize + (endW - circleSize) * expEased).coerceAtLeast(circleSize)
                curH = (circleSize + (endH - circleSize) * expEased).coerceAtLeast(circleSize)

                contentRow.alpha = ((raw - 0.48f) / 0.34f).coerceIn(0f, 1f)
                bgPaint.alpha = (((raw / 0.14f).coerceIn(0f, 1f)) * 255).toInt()
                invalidate()
            }
        }
        animator = anim
        anim.start()
    }

    fun close(onClosed: (() -> Unit)? = null) {
        if (visibility != View.VISIBLE) {
            onClosed?.invoke()
            return
        }
        animator?.cancel()
        isOpening = false

        val fromCy = curCy
        val fromW = curW
        val fromH = curH
        val fromContentAlpha = contentRow.alpha

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 460L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val raw = va.animatedValue as Float
                curProgress = 1f - raw

                val contractFrac = (raw / 0.56f).coerceIn(0f, 1f)
                val contractEased = contractEase.getInterpolation(contractFrac)
                curW = (fromW + (circleSize - fromW) * contractEased).coerceAtLeast(circleSize)
                curH = (fromH + (circleSize - fromH) * contractEased).coerceAtLeast(circleSize)

                contentRow.alpha = (1f - (raw / 0.32f)).coerceIn(0f, 1f) * fromContentAlpha

                val liftFrac = ((raw - 0.52f) / 0.48f).coerceIn(0f, 1f)
                curCy = fromCy + (startCy - fromCy) * liftEaseIn.getInterpolation(liftFrac)

                bgPaint.alpha = ((1f - ((raw - 0.80f) / 0.20f).coerceIn(0f, 1f)) * 255).toInt()
                invalidate()

                if (raw >= 1f) {
                    visibility = View.INVISIBLE
                    bgPaint.alpha = 255
                    curProgress = 0f
                    curW = 0f
                    curH = 0f
                    onClosed?.invoke()
                }
            }
        }
        animator = anim
        anim.start()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (curW <= 0f || curH <= 0f) return
        val left = centerX - curW * 0.5f
        val top = curCy - curH * 0.5f
        val right = centerX + curW * 0.5f
        val bottom = curCy + curH * 0.5f
        /* Cap corner radius at 24dp so 2-row cards keep concentric corners. */
        val radius = minOf(curW, curH, 48f * density) * 0.5f

        pillRect.set(left, top, right, bottom)
        clipPath.reset()
        clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)

        canvas.drawRoundRect(pillRect, radius, radius, bgPaint)

        val save = canvas.save()
        canvas.clipPath(clipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = false
}
