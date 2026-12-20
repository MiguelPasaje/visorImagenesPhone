package com.visor.rapido

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import uniffi.photo_core.HistogramData

class HistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var data: HistogramData? = null

    private val bgPaint = Paint().apply { color = Color.rgb(20, 22, 28) }
    private val rPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 255, 82, 82)
        style = Paint.Style.FILL
    }
    private val gPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 76, 217, 100)
        style = Paint.Style.FILL
    }
    private val bPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 77, 163, 255)
        style = Paint.Style.FILL
    }
    private val lumaStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 245, 245, 245)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val path = Path()

    fun setHistogram(histogram: HistogramData) {
        data = histogram
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val hist = data ?: return
        val bins = hist.luma.size
        if (bins < 2) return

        val maxVal = maxOf(
            hist.r.maxOrNull() ?: 1u,
            hist.g.maxOrNull() ?: 1u,
            hist.b.maxOrNull() ?: 1u
        ).toFloat().coerceAtLeast(1f)

        drawChannelFilled(canvas, hist.r, maxVal, w, h, rPaint)
        drawChannelFilled(canvas, hist.g, maxVal, w, h, gPaint)
        drawChannelFilled(canvas, hist.b, maxVal, w, h, bPaint)
        drawLumaLine(canvas, hist.luma, maxVal, w, h)
    }

    private fun drawChannelFilled(
        canvas: Canvas,
        values: List<UInt>,
        maxVal: Float,
        w: Float,
        h: Float,
        paint: Paint
    ) {
        path.reset()
        path.moveTo(0f, h)
        val step = w / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { i, v ->
            val x = i * step
            val y = h - (v.toFloat() / maxVal).coerceIn(0f, 1f) * (h * 0.92f)
            path.lineTo(x, y)
        }
        path.lineTo(w, h)
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun drawLumaLine(
        canvas: Canvas,
        values: List<UInt>,
        maxVal: Float,
        w: Float,
        h: Float
    ) {
        path.reset()
        val step = w / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { i, v ->
            val x = i * step
            val y = h - (v.toFloat() / maxVal).coerceIn(0f, 1f) * (h * 0.92f)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, lumaStroke)
    }
}
