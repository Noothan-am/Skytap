package com.skytap.mobile.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

sealed class OverlayAnnotation {
    data class TapRipple(val x: Float, val y: Float, val label: String = "", val dryRun: Boolean = false) : OverlayAnnotation()
    data class SwipeArrow(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : OverlayAnnotation()
    data class GuideCircle(val x: Float, val y: Float, val radius: Float) : OverlayAnnotation()
    data class GuideHighlight(val x: Float, val y: Float, val w: Float, val h: Float) : OverlayAnnotation()
    data class GuidePointer(val x: Float, val y: Float, val label: String) : OverlayAnnotation()
}

/**
 * Full-screen non-touchable transparent canvas showing animated tap ripples, swipe paths,
 * and Guide mode spotlights/highlights/arrows without blocking user touches.
 */
class OverlayCanvasView(context: Context) : View(context) {
    private val annotations = mutableListOf<OverlayAnnotation>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reusableRect = RectF()

    private val rippleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        color = Color.parseColor("#38BDF8")
    }

    private val rippleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#4438BDF8")
    }

    private val guideStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        color = Color.parseColor("#A855F7")
    }

    private val guideFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#30A855F7")
    }

    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E60F172A")
    }

    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        isFakeBoldText = true
    }

    fun showTransient(annotation: OverlayAnnotation, ttlMs: Long = 1_600L) {
        mainHandler.post {
            annotations.add(annotation)
            invalidate()
            mainHandler.postDelayed({
                annotations.remove(annotation)
                invalidate()
            }, ttlMs)
        }
    }

    fun addPersistentGuide(annotation: OverlayAnnotation) {
        mainHandler.post {
            annotations.add(annotation)
            invalidate()
        }
    }

    fun clearAll() {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            annotations.clear()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacksAndMessages(null)
        annotations.clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (item in annotations) {
            when (item) {
                is OverlayAnnotation.TapRipple -> {
                    rippleStroke.color = if (item.dryRun) Color.parseColor("#F59E0B") else Color.parseColor("#38BDF8")
                    rippleFill.color = if (item.dryRun) Color.parseColor("#38F59E0B") else Color.parseColor("#4038BDF8")
                    canvas.drawCircle(item.x, item.y, 48f, rippleFill)
                    canvas.drawCircle(item.x, item.y, 48f, rippleStroke)
                    canvas.drawCircle(item.x, item.y, 12f, rippleStroke)
                    if (item.label.isNotBlank()) {
                        drawCalloutPill(canvas, item.x, item.y - 68f, item.label)
                    }
                }

                is OverlayAnnotation.SwipeArrow -> {
                    drawArrow(canvas, item.x1, item.y1, item.x2, item.y2, rippleStroke)
                }

                is OverlayAnnotation.GuideCircle -> {
                    canvas.drawCircle(item.x, item.y, item.radius, guideFill)
                    canvas.drawCircle(item.x, item.y, item.radius, guideStroke)
                }

                is OverlayAnnotation.GuideHighlight -> {
                    reusableRect.set(item.x, item.y, item.x + item.w, item.y + item.h)
                    canvas.drawRoundRect(reusableRect, 20f, 20f, guideFill)
                    canvas.drawRoundRect(reusableRect, 20f, 20f, guideStroke)
                }

                is OverlayAnnotation.GuidePointer -> {
                    canvas.drawCircle(item.x, item.y, 34f, guideFill)
                    canvas.drawCircle(item.x, item.y, 34f, guideStroke)
                    if (item.label.isNotBlank()) {
                        drawCalloutPill(canvas, item.x, item.y - 54f, item.label)
                    }
                }
            }
        }
    }

    private fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {
        canvas.drawLine(x1, y1, x2, y2, paint)
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val headLen = 34.0
        val ax1 = (x2 - headLen * cos(angle - Math.PI / 6)).toFloat()
        val ay1 = (y2 - headLen * sin(angle - Math.PI / 6)).toFloat()
        val ax2 = (x2 - headLen * cos(angle + Math.PI / 6)).toFloat()
        val ay2 = (y2 - headLen * sin(angle + Math.PI / 6)).toFloat()
        canvas.drawLine(x2, y2, ax1, ay1, paint)
        canvas.drawLine(x2, y2, ax2, ay2, paint)
    }

    private fun drawCalloutPill(canvas: Canvas, cx: Float, cy: Float, text: String) {
        val textWidth = labelText.measureText(text)
        val padH = 26f
        val padV = 16f
        val halfW = textWidth / 2f + padH
        val clampedCx = cx.coerceIn(halfW + 16f, (width - halfW - 16f).coerceAtLeast(halfW + 16f))
        val clampedCy = cy.coerceAtLeast(60f)
        reusableRect.set(clampedCx - halfW, clampedCy - 36f - padV, clampedCx + halfW, clampedCy + padV)
        canvas.drawRoundRect(reusableRect, 28f, 28f, labelBg)
        canvas.drawText(text, clampedCx - textWidth / 2f, clampedCy - 4f, labelText)
    }
}

