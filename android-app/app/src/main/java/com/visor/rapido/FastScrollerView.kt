package com.visor.rapido

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Interactive right-edge scrollbar with a draggable thumb and floating date bubble.
 * Lets the user scrub directly through tens of thousands of photos and see the target date.
 */
class FastScrollerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var recyclerView: RecyclerView? = null
    private var labelProvider: ((Int) -> String?)? = null

    private var thumbProgress = 0f
    private var isDragging = false
    private var isVisibleThumb = false
    private var currentBubbleText: String? = null

    private val density = resources.displayMetrics.density
    private val thumbWidth = 6f * density
    private val thumbWidthDragging = 10f * density
    private val thumbHeight = 52f * density
    private val touchStripWidth = 38f * density
    private val trackMarginEnd = 4f * density
    private val topPadding = 12f * density
    private val bottomPadding = 84f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4DA3FF")
    }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 24, 27, 34)
    }
    private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(120, 77, 163, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * resources.displayMetrics.scaledDensity
        isFakeBoldText = true
    }

    private val thumbRect = RectF()
    private val bubbleRect = RectF()
    private val hideRunnable = Runnable {
        if (!isDragging) {
            isVisibleThumb = false
            invalidate()
        }
    }

    fun attach(rv: RecyclerView, onLabelForPosition: (Int) -> String?) {
        recyclerView = rv
        labelProvider = onLabelForPosition
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (isDragging) return
                val range = recyclerView.computeVerticalScrollRange()
                val extent = recyclerView.computeVerticalScrollExtent()
                val offset = recyclerView.computeVerticalScrollOffset()
                val maxScroll = (range - extent).coerceAtLeast(1)
                thumbProgress = (offset.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
                if (dy != 0 && range > extent) {
                    showTemporarily()
                }
                invalidate()
            }
        })
    }

    private fun showTemporarily() {
        isVisibleThumb = true
        removeCallbacks(hideRunnable)
        postDelayed(hideRunnable, 1400L)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val rv = recyclerView ?: return false
        val itemCount = rv.adapter?.itemCount ?: 0
        if (itemCount <= 0) return false

        val canScroll = rv.computeVerticalScrollRange() > rv.computeVerticalScrollExtent()
        if (!canScroll && !isDragging) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x < width - touchStripWidth) {
                    return false
                }
                isDragging = true
                isVisibleThumb = true
                removeCallbacks(hideRunnable)
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouchY(event.y, rv, itemCount)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                updateFromTouchY(event.y, rv, itemCount)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                currentBubbleText = null
                parent?.requestDisallowInterceptTouchEvent(false)
                postDelayed(hideRunnable, 1100L)
                invalidate()
                return true
            }
        }
        return false
    }

    private fun updateFromTouchY(y: Float, rv: RecyclerView, itemCount: Int) {
        val usableHeight = (height - topPadding - bottomPadding - thumbHeight).coerceAtLeast(1f)
        val clampedY = (y - topPadding - thumbHeight / 2f).coerceIn(0f, usableHeight)
        thumbProgress = (clampedY / usableHeight).coerceIn(0f, 1f)

        val targetPos = (thumbProgress * (itemCount - 1)).toInt().coerceIn(0, itemCount - 1)
        val lm = rv.layoutManager
        if (lm is GridLayoutManager) {
            lm.scrollToPositionWithOffset(targetPos, 0)
        } else {
            rv.scrollToPosition(targetPos)
        }

        currentBubbleText = labelProvider?.invoke(targetPos)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isVisibleThumb && !isDragging) return

        val usableHeight = (height - topPadding - bottomPadding - thumbHeight).coerceAtLeast(1f)
        val topY = topPadding + thumbProgress * usableHeight
        val currentWidth = if (isDragging) thumbWidthDragging else thumbWidth
        val rightX = width - trackMarginEnd
        val leftX = rightX - currentWidth

        if (isDragging) {
            canvas.drawRoundRect(
                rightX - thumbWidth / 2f - 1f * density,
                topPadding,
                rightX - thumbWidth / 2f + 1f * density,
                height - bottomPadding,
                2f * density,
                2f * density,
                trackPaint
            )
        }

        thumbRect.set(leftX, topY, rightX, topY + thumbHeight)
        canvas.drawRoundRect(thumbRect, currentWidth / 2f, currentWidth / 2f, thumbPaint)

        val label = currentBubbleText
        if (isDragging && !label.isNullOrBlank()) {
            val padH = 14f * density
            val padV = 9f * density
            val textW = textPaint.measureText(label)
            val fm = textPaint.fontMetrics
            val textH = fm.descent - fm.ascent

            val bWidth = textW + 2 * padH
            val bHeight = textH + 2 * padV
            val bRight = leftX - 12f * density
            val bLeft = (bRight - bWidth).coerceAtLeast(12f * density)
            val bTop = (topY + thumbHeight / 2f - bHeight / 2f)
                .coerceIn(topPadding, (height - bottomPadding - bHeight).coerceAtLeast(topPadding))

            bubbleRect.set(bLeft, bTop, bLeft + bWidth, bTop + bHeight)
            val radius = bHeight / 2f
            canvas.drawRoundRect(bubbleRect, radius, radius, bubblePaint)
            canvas.drawRoundRect(bubbleRect, radius, radius, bubbleBorderPaint)
            canvas.drawText(label, bLeft + padH, bTop + padV - fm.ascent, textPaint)
        }
    }
}
