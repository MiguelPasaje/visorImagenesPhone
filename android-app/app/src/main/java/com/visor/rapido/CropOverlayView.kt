package com.visor.rapido

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Interactive draggable crop rectangle over an ImageView preview.
 * Coordinates are stored normalized [0..1] relative to the displayed image bounds.
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class Handle { NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, MOVE }

    private val imageBounds = RectF()
    private val cropNorm = RectF(0f, 0f, 1f, 1f)
    private val cropScreen = RectF()

    private var activeHandle = Handle.NONE
    private var lastX = 0f
    private var lastY = 0f
    private val hitRadius = 32f * resources.displayMetrics.density

    private val scrimPaint = Paint().apply { color = Color.argb(145, 0, 0, 0) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f * resources.displayMetrics.density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(100, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5EA8FF")
        style = Paint.Style.FILL
    }

    var onCropChanged: ((RectF) -> Unit)? = null

    fun setImageDimensions(imgWidth: Int, imgHeight: Int) {
        if (width <= 0 || height <= 0 || imgWidth <= 0 || imgHeight <= 0) return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val scale = minOf(vw / imgWidth, vh / imgHeight)
        val dw = imgWidth * scale
        val dh = imgHeight * scale
        val left = (vw - dw) / 2f
        val top = (vh - dh) / 2f
        imageBounds.set(left, top, left + dw, top + dh)
        invalidate()
    }

    fun setNormalizedCrop(left: Float, top: Float, right: Float, bottom: Float) {
        cropNorm.set(
            left.coerceIn(0f, 0.9f),
            top.coerceIn(0f, 0.9f),
            right.coerceIn(0.1f, 1f),
            bottom.coerceIn(0.1f, 1f)
        )
        invalidate()
    }

    fun getNormalizedCrop(): RectF = RectF(cropNorm)

    private fun updateScreenRect() {
        cropScreen.set(
            imageBounds.left + cropNorm.left * imageBounds.width(),
            imageBounds.top + cropNorm.top * imageBounds.height(),
            imageBounds.left + cropNorm.right * imageBounds.width(),
            imageBounds.top + cropNorm.bottom * imageBounds.height()
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (imageBounds.width() <= 0f || imageBounds.height() <= 0f) return
        updateScreenRect()

        // Dimmed regions outside crop
        canvas.drawRect(imageBounds.left, imageBounds.top, imageBounds.right, cropScreen.top, scrimPaint)
        canvas.drawRect(imageBounds.left, cropScreen.bottom, imageBounds.right, imageBounds.bottom, scrimPaint)
        canvas.drawRect(imageBounds.left, cropScreen.top, cropScreen.left, cropScreen.bottom, scrimPaint)
        canvas.drawRect(cropScreen.right, cropScreen.top, imageBounds.right, cropScreen.bottom, scrimPaint)

        // Rule of thirds
        val thirdW = cropScreen.width() / 3f
        val thirdH = cropScreen.height() / 3f
        canvas.drawLine(cropScreen.left + thirdW, cropScreen.top, cropScreen.left + thirdW, cropScreen.bottom, gridPaint)
        canvas.drawLine(cropScreen.left + 2 * thirdW, cropScreen.top, cropScreen.left + 2 * thirdW, cropScreen.bottom, gridPaint)
        canvas.drawLine(cropScreen.left, cropScreen.top + thirdH, cropScreen.right, cropScreen.top + thirdH, gridPaint)
        canvas.drawLine(cropScreen.left, cropScreen.top + 2 * thirdH, cropScreen.right, cropScreen.top + 2 * thirdH, gridPaint)

        canvas.drawRect(cropScreen, borderPaint)

        val r = 6f * resources.displayMetrics.density
        canvas.drawCircle(cropScreen.left, cropScreen.top, r, cornerPaint)
        canvas.drawCircle(cropScreen.right, cropScreen.top, r, cornerPaint)
        canvas.drawCircle(cropScreen.left, cropScreen.bottom, r, cornerPaint)
        canvas.drawCircle(cropScreen.right, cropScreen.bottom, r, cornerPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageBounds.width() <= 0f || imageBounds.height() <= 0f) return false
        updateScreenRect()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                activeHandle = detectHandle(event.x, event.y)
                return activeHandle != Handle.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == Handle.NONE) return false
                val dx = (event.x - lastX) / imageBounds.width()
                val dy = (event.y - lastY) / imageBounds.height()
                lastX = event.x
                lastY = event.y

                val minSize = 0.12f
                when (activeHandle) {
                    Handle.TOP_LEFT -> {
                        cropNorm.left = (cropNorm.left + dx).coerceIn(0f, cropNorm.right - minSize)
                        cropNorm.top = (cropNorm.top + dy).coerceIn(0f, cropNorm.bottom - minSize)
                    }
                    Handle.TOP_RIGHT -> {
                        cropNorm.right = (cropNorm.right + dx).coerceIn(cropNorm.left + minSize, 1f)
                        cropNorm.top = (cropNorm.top + dy).coerceIn(0f, cropNorm.bottom - minSize)
                    }
                    Handle.BOTTOM_LEFT -> {
                        cropNorm.left = (cropNorm.left + dx).coerceIn(0f, cropNorm.right - minSize)
                        cropNorm.bottom = (cropNorm.bottom + dy).coerceIn(cropNorm.top + minSize, 1f)
                    }
                    Handle.BOTTOM_RIGHT -> {
                        cropNorm.right = (cropNorm.right + dx).coerceIn(cropNorm.left + minSize, 1f)
                        cropNorm.bottom = (cropNorm.bottom + dy).coerceIn(cropNorm.top + minSize, 1f)
                    }
                    Handle.MOVE -> {
                        val cw = cropNorm.width()
                        val ch = cropNorm.height()
                        val nl = (cropNorm.left + dx).coerceIn(0f, 1f - cw)
                        val nt = (cropNorm.top + dy).coerceIn(0f, 1f - ch)
                        cropNorm.set(nl, nt, nl + cw, nt + ch)
                    }
                    Handle.NONE -> {}
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != Handle.NONE) {
                    activeHandle = Handle.NONE
                    onCropChanged?.invoke(RectF(cropNorm))
                    return true
                }
            }
        }
        return false
    }

    private fun detectHandle(x: Float, y: Float): Handle {
        return when {
            hypot(x - cropScreen.left, y - cropScreen.top) <= hitRadius -> Handle.TOP_LEFT
            hypot(x - cropScreen.right, y - cropScreen.top) <= hitRadius -> Handle.TOP_RIGHT
            hypot(x - cropScreen.left, y - cropScreen.bottom) <= hitRadius -> Handle.BOTTOM_LEFT
            hypot(x - cropScreen.right, y - cropScreen.bottom) <= hitRadius -> Handle.BOTTOM_RIGHT
            cropScreen.contains(x, y) -> Handle.MOVE
            else -> Handle.NONE
        }
    }
}
