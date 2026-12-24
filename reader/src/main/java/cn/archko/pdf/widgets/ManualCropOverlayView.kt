package cn.archko.pdf.widgets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class ManualCropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shadePaint = Paint().apply {
        color = 0x80000000.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }
    private val handlePaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.FILL
    }

    private val imageRect = RectF()
    private val cropRect = RectF(0f, 0f, 1f, 1f)
    private val displayRect = RectF()
    private var bitmap: Bitmap? = null
    private var pageWidth: Float = 0f
    private var pageHeight: Float = 0f
    private var dragMode = DRAG_NONE
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    var onCropChanged: ((RectF) -> Unit)? = null

    fun setPage(width: Int, height: Int, initialCrop: Rect?) {
        pageWidth = width.toFloat()
        pageHeight = height.toFloat()
        val rect = RectF(0f, 0f, 1f, 1f)
        if (initialCrop != null && pageWidth > 0f && pageHeight > 0f) {
            val left = (initialCrop.left / pageWidth).coerceIn(0f, 1f)
            val top = (initialCrop.top / pageHeight).coerceIn(0f, 1f)
            val right = (initialCrop.right / pageWidth).coerceIn(left, 1f)
            val bottom = (initialCrop.bottom / pageHeight).coerceIn(top, 1f)
            if (right > left && bottom > top) {
                rect.set(left, top, right, bottom)
            }
        }
        cropRect.set(rect)
        invalidate()
    }

    fun setBitmap(bitmap: Bitmap?) {
        this.bitmap = bitmap
        invalidate()
    }

    fun currentCropRect(): RectF = RectF(cropRect)

    fun getCropPageRect(): Rect {
        return Rect(
            (cropRect.left * pageWidth).roundToInt(),
            (cropRect.top * pageHeight).roundToInt(),
            (cropRect.right * pageWidth).roundToInt(),
            (cropRect.bottom * pageHeight).roundToInt()
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateImageRect()
    }

    private fun updateImageRect() {
        if (pageWidth <= 0f || pageHeight <= 0f || width == 0 || height == 0) {
            imageRect.set(0f, 0f, width.toFloat(), height.toFloat())
            return
        }
        val aspect = pageWidth / pageHeight
        var imageWidth = width.toFloat()
        var imageHeight = imageWidth / aspect
        if (imageHeight > height) {
            imageHeight = height.toFloat()
            imageWidth = imageHeight * aspect
        }
        val left = (width - imageWidth) / 2f
        val top = (height - imageHeight) / 2f
        imageRect.set(left, top, left + imageWidth, top + imageHeight)
    }

    private fun toDisplayRect(): RectF {
        displayRect.left = imageRect.left + cropRect.left * imageRect.width()
        displayRect.top = imageRect.top + cropRect.top * imageRect.height()
        displayRect.right = imageRect.left + cropRect.right * imageRect.width()
        displayRect.bottom = imageRect.top + cropRect.bottom * imageRect.height()
        return displayRect
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#303030"))
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) {
            updateImageRect()
        }
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled()) {
            canvas.drawBitmap(bmp, null, imageRect, bitmapPaint)
        }
        val rect = toDisplayRect()
        canvas.drawRect(imageRect.left, imageRect.top, imageRect.right, rect.top, shadePaint)
        canvas.drawRect(imageRect.left, rect.bottom, imageRect.right, imageRect.bottom, shadePaint)
        canvas.drawRect(imageRect.left, rect.top, rect.left, rect.bottom, shadePaint)
        canvas.drawRect(rect.right, rect.top, imageRect.right, rect.bottom, shadePaint)
        canvas.drawRect(rect, borderPaint)

        val cornerRadius = 7f * resources.displayMetrics.density
        val edgeRadius = 5f * resources.displayMetrics.density
        canvas.drawCircle(rect.left, rect.top, cornerRadius, handlePaint)
        canvas.drawCircle(rect.right, rect.top, cornerRadius, handlePaint)
        canvas.drawCircle(rect.left, rect.bottom, cornerRadius, handlePaint)
        canvas.drawCircle(rect.right, rect.bottom, cornerRadius, handlePaint)
        canvas.drawCircle(rect.centerX(), rect.top, edgeRadius, handlePaint)
        canvas.drawCircle(rect.centerX(), rect.bottom, edgeRadius, handlePaint)
        canvas.drawCircle(rect.left, rect.centerY(), edgeRadius, handlePaint)
        canvas.drawCircle(rect.right, rect.centerY(), edgeRadius, handlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (imageRect.width() <= 0f || imageRect.height() <= 0f) {
            return false
        }
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val displayed = toDisplayRect()
                val handle = 28f * resources.displayMetrics.density
                dragMode = when {
                    isNear(x, y, displayed.left, displayed.top, handle) -> DRAG_TOP_LEFT
                    isNear(x, y, displayed.right, displayed.top, handle) -> DRAG_TOP_RIGHT
                    isNear(x, y, displayed.left, displayed.bottom, handle) -> DRAG_BOTTOM_LEFT
                    isNear(x, y, displayed.right, displayed.bottom, handle) -> DRAG_BOTTOM_RIGHT
                    isNearEdge(x, y, displayed, handle, EDGE_TOP) -> DRAG_TOP
                    isNearEdge(x, y, displayed, handle, EDGE_BOTTOM) -> DRAG_BOTTOM
                    isNearEdge(x, y, displayed, handle, EDGE_LEFT) -> DRAG_LEFT
                    isNearEdge(x, y, displayed, handle, EDGE_RIGHT) -> DRAG_RIGHT
                    displayed.contains(x, y) -> DRAG_MOVE
                    else -> DRAG_NONE
                }
                lastTouchX = x
                lastTouchY = y
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DRAG_NONE) {
                    return true
                }
                val dx = (x - lastTouchX) / imageRect.width()
                val dy = (y - lastTouchY) / imageRect.height()
                lastTouchX = x
                lastTouchY = y
                applyDrag(dx, dy)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = DRAG_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun applyDrag(dx: Float, dy: Float) {
        val rect = RectF(cropRect)
        val minSize = 0.05f
        val updated = when (dragMode) {
            DRAG_MOVE -> {
                val moveX = dx.coerceIn(-rect.left, 1f - rect.right)
                val moveY = dy.coerceIn(-rect.top, 1f - rect.bottom)
                RectF(
                    rect.left + moveX,
                    rect.top + moveY,
                    rect.right + moveX,
                    rect.bottom + moveY
                )
            }

            DRAG_TOP -> RectF(
                rect.left,
                (rect.top + dy).coerceIn(0f, rect.bottom - minSize),
                rect.right,
                rect.bottom
            )

            DRAG_BOTTOM -> RectF(
                rect.left,
                rect.top,
                rect.right,
                (rect.bottom + dy).coerceIn(rect.top + minSize, 1f)
            )

            DRAG_LEFT -> RectF(
                (rect.left + dx).coerceIn(0f, rect.right - minSize),
                rect.top,
                rect.right,
                rect.bottom
            )

            DRAG_RIGHT -> RectF(
                rect.left,
                rect.top,
                (rect.right + dx).coerceIn(rect.left + minSize, 1f),
                rect.bottom
            )

            DRAG_TOP_LEFT -> RectF(
                (rect.left + dx).coerceIn(0f, rect.right - minSize),
                (rect.top + dy).coerceIn(0f, rect.bottom - minSize),
                rect.right,
                rect.bottom
            )

            DRAG_TOP_RIGHT -> RectF(
                rect.left,
                (rect.top + dy).coerceIn(0f, rect.bottom - minSize),
                (rect.right + dx).coerceIn(rect.left + minSize, 1f),
                rect.bottom
            )

            DRAG_BOTTOM_LEFT -> RectF(
                (rect.left + dx).coerceIn(0f, rect.right - minSize),
                rect.top,
                rect.right,
                (rect.bottom + dy).coerceIn(rect.top + minSize, 1f)
            )

            DRAG_BOTTOM_RIGHT -> RectF(
                rect.left,
                rect.top,
                (rect.right + dx).coerceIn(rect.left + minSize, 1f),
                (rect.bottom + dy).coerceIn(rect.top + minSize, 1f)
            )

            else -> rect
        }
        cropRect.set(updated)
        invalidate()
        onCropChanged?.invoke(RectF(cropRect))
    }

    private fun isNear(px: Float, py: Float, x: Float, y: Float, radius: Float): Boolean {
        return hypot((px - x).toDouble(), (py - y).toDouble()) <= radius.toDouble()
    }

    private fun isNearEdge(px: Float, py: Float, rect: RectF, radius: Float, edge: Int): Boolean {
        return when (edge) {
            EDGE_TOP -> px in (rect.left - radius)..(rect.right + radius) && abs(py - rect.top) <= radius
            EDGE_BOTTOM -> px in (rect.left - radius)..(rect.right + radius) && abs(py - rect.bottom) <= radius
            EDGE_LEFT -> py in (rect.top - radius)..(rect.bottom + radius) && abs(px - rect.left) <= radius
            else -> py in (rect.top - radius)..(rect.bottom + radius) && abs(px - rect.right) <= radius
        }
    }

    companion object {
        private const val DRAG_NONE = 0
        private const val DRAG_MOVE = 1
        private const val DRAG_TOP = 2
        private const val DRAG_BOTTOM = 3
        private const val DRAG_LEFT = 4
        private const val DRAG_RIGHT = 5
        private const val DRAG_TOP_LEFT = 6
        private const val DRAG_TOP_RIGHT = 7
        private const val DRAG_BOTTOM_LEFT = 8
        private const val DRAG_BOTTOM_RIGHT = 9

        private const val EDGE_TOP = 0
        private const val EDGE_BOTTOM = 1
        private const val EDGE_LEFT = 2
        private const val EDGE_RIGHT = 3
    }
}
