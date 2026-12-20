package com.visor.rapido

import android.content.Context
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    private val matrixValues = FloatArray(9)
    private val imageMatrixCurrent = Matrix()
    private val savedMatrix = Matrix()

    private var minScale = 1f
    private var maxScale = 5f
    private var currentScale = 1f
    private val lastTouch = PointF()
    private var isDragging = false

    var onSingleTap: (() -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val targetScale = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                val factor = targetScale / currentScale
                currentScale = targetScale
                imageMatrixCurrent.postScale(factor, factor, detector.focusX, detector.focusY)
                fixTranslation()
                imageMatrix = imageMatrixCurrent
                parent?.requestDisallowInterceptTouchEvent(currentScale > minScale * 1.02f)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale > minScale * 1.2f) minScale else minScale * 2.5f
                val factor = target / currentScale
                currentScale = target
                imageMatrixCurrent.postScale(factor, factor, e.x, e.y)
                fixTranslation()
                imageMatrix = imageMatrixCurrent
                parent?.requestDisallowInterceptTouchEvent(currentScale > minScale * 1.02f)
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        fitToView()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitToView()
    }

    fun resetZoom() {
        fitToView()
    }

    private fun fitToView() {
        val d = drawable ?: return
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val imgW = d.intrinsicWidth.toFloat()
        val imgH = d.intrinsicHeight.toFloat()
        if (viewW <= 0f || viewH <= 0f || imgW <= 0f || imgH <= 0f) return

        val scale = minOf(viewW / imgW, viewH / imgH)
        minScale = scale
        maxScale = scale * 5f
        currentScale = scale

        val dx = (viewW - imgW * scale) / 2f
        val dy = (viewH - imgH * scale) / 2f

        imageMatrixCurrent.reset()
        imageMatrixCurrent.postScale(scale, scale)
        imageMatrixCurrent.postTranslate(dx, dy)
        imageMatrix = imageMatrixCurrent
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                savedMatrix.set(imageMatrixCurrent)
                lastTouch.set(event.x, event.y)
                isDragging = true
                parent?.requestDisallowInterceptTouchEvent(currentScale > minScale * 1.02f)
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && currentScale > minScale * 1.02f) {
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    imageMatrixCurrent.postTranslate(dx, dy)
                    fixTranslation()
                    imageMatrix = imageMatrixCurrent
                    lastTouch.set(event.x, event.y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                if (currentScale <= minScale * 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        return true
    }

    private fun fixTranslation() {
        val d = drawable ?: return
        imageMatrixCurrent.getValues(matrixValues)
        val transX = matrixValues[Matrix.MTRANS_X]
        val transY = matrixValues[Matrix.MTRANS_Y]
        val scaleX = matrixValues[Matrix.MSCALE_X]
        val contentW = d.intrinsicWidth * scaleX
        val contentH = d.intrinsicHeight * scaleX
        val viewW = width.toFloat()
        val viewH = height.toFloat()

        val fixX = computeClampDelta(transX, viewW, contentW)
        val fixY = computeClampDelta(transY, viewH, contentH)
        if (fixX != 0f || fixY != 0f) {
            imageMatrixCurrent.postTranslate(fixX, fixY)
        }
    }

    private fun computeClampDelta(trans: Float, viewSize: Float, contentSize: Float): Float {
        return if (contentSize <= viewSize) {
            (viewSize - contentSize) / 2f - trans
        } else {
            val minT = viewSize - contentSize
            when {
                trans < minT -> minT - trans
                trans > 0f -> -trans
                else -> 0f
            }
        }
    }
}
