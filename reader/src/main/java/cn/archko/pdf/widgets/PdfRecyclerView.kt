package cn.archko.pdf.widgets

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import cn.archko.pdf.core.widgets.IosOverScroller
import cn.archko.pdf.core.widgets.IosRecyclerView
import kotlin.math.abs

/**
 * 支持双指缩放、任意方向拖动与fling的RecyclerView。
 *
 * 缩放只对当前已经绘制到屏幕上的内容做Canvas变换,不会触发重新布局或重新解码。
 * 放大后垂直方向的拖动会同步给RecyclerView自身的滚动,水平方向使用Canvas偏移,
 * 这样RecyclerView仍然可以正常回收和复用子View。
 *
 * @author: archko 2024/9/6 :20:47
 */
class PdfRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) :
IosRecyclerView(context, attrs, defStyleAttr) {

    private val scaleGestureDetector: ScaleGestureDetector =
    ScaleGestureDetector(context, ScaleListener()).apply {
        setQuickScaleEnabled(false)
    }
    var gestureDetector: GestureDetector? = null

    private var mScaleFactor = 1f
    private var mIsZoomEnabled = true
    private var mMaxZoom = 4f
    private val mMinZoom = 1f

    // 屏幕坐标 = 子View坐标 * mScaleFactor + (mOffsetX, mOffsetY)
    private var mOffsetX = 0f
    private var mOffsetY = 0f

    private var mCustomGestureActive = false
    private var mIsPinching = false
    private var mSuppressFling = false
    private var mLastTouchX = 0f
    private var mLastTouchY = 0f
    private var mLastFocusX = 0f
    private var mLastFocusY = 0f
    private var mVelocityTracker: VelocityTracker? = null

    private var mGestureCanceled = false
    private var mSuppressGestureUntilUp = false

    private val mFlingScroller = IosOverScroller(context)
    private var mFlingRunning = false
    private var mFlingLastX = 0
    private var mFlingLastY = 0
    private val mMinFlingVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity

    // 垂直拖动转成RecyclerView原生滚动时的余数,避免慢速拖动丢像素
    private var mVerticalScrollRemainder = 0f
    private var mTrackingNativeScroll = false
    private var mLastNativeScrollDy = 0

    init {
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (mTrackingNativeScroll) {
                    mLastNativeScrollDy += dy
                }
            }
        })
    }

    fun setZoomEnabled(isZoomEnabled: Boolean) {
        mIsZoomEnabled = isZoomEnabled
        if (!isZoomEnabled) {
            stopFling()
            mCustomGestureActive = false
            mIsPinching = false
            mSuppressFling = false
            mVelocityTracker?.recycle()
            mVelocityTracker = null
            resetZoomTransform()
        }
    }

    fun setMaxZoom(maxZoom: Float) {
        mMaxZoom = maxZoom.coerceAtLeast(mMinZoom)
        if (mScaleFactor > mMaxZoom) {
            mScaleFactor = mMaxZoom
            if (mScaleFactor <= 1.0001f) {
                resetZoomTransform()
            } else {
                clampOffsets()
                invalidate()
            }
        }
    }

    fun getZoom(): Float = mScaleFactor

    fun isZoomed(): Boolean = mScaleFactor > 1.0001f

    fun resetZoom() {
        stopFling()
        resetZoomTransform()
    }

    private fun resetZoomTransform() {
        mScaleFactor = mMinZoom
        mOffsetX = 0f
        mOffsetY = 0f
        mVerticalScrollRemainder = 0f
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != 0 && oldh != 0 && (w != oldw || h != oldh)) {
            resetZoom()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        stopFling()
        super.onDetachedFromWindow()
    }

    override fun draw(canvas: Canvas) {
        if (mScaleFactor != 1f || mOffsetX != 0f || mOffsetY != 0f) {
            val save = canvas.save()
            canvas.translate(mOffsetX, mOffsetY)
            canvas.scale(mScaleFactor, mScaleFactor)
            super.draw(canvas)
            canvas.restoreToCount(save)
        } else {
            super.draw(canvas)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        val pointerCount = ev.pointerCount

        if (!mIsZoomEnabled) {
            if (action == MotionEvent.ACTION_DOWN) {
                mGestureCanceled = false
                mSuppressGestureUntilUp = false
            }
            gestureDetector?.onTouchEvent(ev)
            return super.dispatchTouchEvent(ev)
        }

        if (action == MotionEvent.ACTION_DOWN) {
            mGestureCanceled = false
            mSuppressGestureUntilUp = false
            stopFling()
        }

        val wasCustom = mCustomGestureActive
        val needCustom = wasCustom ||
        mScaleFactor > 1.0001f ||
        action == MotionEvent.ACTION_POINTER_DOWN

        if (!needCustom) {
            feedGestureDetector(ev, pointerCount)
            scaleGestureDetector.onTouchEvent(ev)
            val handled = super.dispatchTouchEvent(ev)
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mSuppressGestureUntilUp = false
            }
            return handled
        }

        if (!wasCustom) {
            if (action != MotionEvent.ACTION_DOWN) {
                cancelSuperTouch(ev)
            }
            stopFling()
            stopScroll()
            startCustomGesture(ev)
        }

        feedGestureDetector(ev, pointerCount)
        scaleGestureDetector.onTouchEvent(ev)
        val handled = handleCustomTouch(ev)

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            endCustomGesture()
            mSuppressGestureUntilUp = false
        }
        return handled
    }

    private fun feedGestureDetector(ev: MotionEvent, pointerCount: Int) {
        if (pointerCount >= 2 || mSuppressGestureUntilUp) {
            if (!mGestureCanceled) {
                cancelGestureDetector(ev)
                mGestureCanceled = true
            }
            mSuppressGestureUntilUp = true
        } else {
            gestureDetector?.onTouchEvent(ev)
        }
    }

    private fun cancelGestureDetector(ev: MotionEvent) {
        val detector = gestureDetector ?: return
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        detector.onTouchEvent(cancel)
        cancel.recycle()
    }

    private fun cancelSuperTouch(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    private fun startCustomGesture(ev: MotionEvent) {
        mCustomGestureActive = true
        mIsPinching = false
        mSuppressFling = ev.pointerCount >= 2
        stopFling()
        stopScroll()
        mVelocityTracker?.recycle()
        mVelocityTracker = VelocityTracker.obtain()
        mLastTouchX = ev.x
        mLastTouchY = ev.y
        mLastFocusX = ev.x
        mLastFocusY = ev.y
    }

    private fun handleCustomTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mLastTouchX = ev.x
                mLastTouchY = ev.y
                mVelocityTracker?.addMovement(ev)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                mSuppressFling = true
                mVelocityTracker?.clear()
            }

            MotionEvent.ACTION_MOVE -> {
                mVelocityTracker?.addMovement(ev)
                if (ev.pointerCount == 1 && !mIsPinching) {
                    val x = ev.getX(0)
                    val y = ev.getY(0)
                    val dx = x - mLastTouchX
                    val dy = y - mLastTouchY
                    mLastTouchX = x
                    mLastTouchY = y
                    applyPan(dx, dy)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = ev.actionIndex
                val newIndex = if (upIndex == 0) 1 else 0
                if (newIndex < ev.pointerCount) {
                    mLastTouchX = ev.getX(newIndex)
                    mLastTouchY = ev.getY(newIndex)
                }
                mSuppressFling = true
                mVelocityTracker?.clear()
            }

            MotionEvent.ACTION_UP -> {
                mVelocityTracker?.addMovement(ev)
                maybeStartFling()
            }

            MotionEvent.ACTION_CANCEL -> {
                stopFling()
            }
        }
        return true
    }

    private fun endCustomGesture() {
        mCustomGestureActive = false
        mIsPinching = false
        mSuppressFling = false
        mVelocityTracker?.recycle()
        mVelocityTracker = null
        if (mScaleFactor <= 1.0001f) {
            mScaleFactor = mMinZoom
            mOffsetX = 0f
            mOffsetY = 0f
            mVerticalScrollRemainder = 0f
        }
        invalidate()
    }

    private fun applyPan(dx: Float, dy: Float) {
        if (mScaleFactor <= 1.0001f) {
            if (dy != 0f) {
                requestNativeScroll(-dy / mScaleFactor)
            }
            mOffsetX = 0f
            mOffsetY = 0f
            return
        }
        val minTx = -(mScaleFactor - 1f) * width
        mOffsetX = (mOffsetX + dx).coerceIn(minTx, 0f)
        mOffsetY += dy
        clampVerticalWithTransfer()
        invalidate()
    }

    private fun applyScale(focusX: Float, focusY: Float, factor: Float) {
        if (width <= 0 || height <= 0) {
            return
        }
        val oldScale = mScaleFactor
        val newScale = (oldScale * factor).coerceIn(mMinZoom, mMaxZoom)
        if (abs(newScale - oldScale) < 0.00001f) {
            return
        }
        val ratio = newScale / oldScale
        mOffsetX = ratio * mOffsetX + (1f - ratio) * focusX
        mOffsetY = ratio * mOffsetY + (1f - ratio) * focusY
        mScaleFactor = newScale
        clampOffsets()
        invalidate()
    }

        private fun clampOffsets() {
            val minTx = -(mScaleFactor - 1f) * width
            mOffsetX = mOffsetX.coerceIn(minTx, 0f)
            clampVerticalWithTransfer()
        }

        /**
     * 保持 mOffsetY 在 [-(scale-1)*height, 0] 范围内,超出的垂直位移转移给RecyclerView原生滚动。
     * 这样当前可见区域始终落在RecyclerView已经布局的范围内,不会出现空白。
     */
        private fun clampVerticalWithTransfer() {
            val minTy = -(mScaleFactor - 1f) * height
            if (mOffsetY > 0f) {
                val excess = mOffsetY
                mOffsetY = 0f
                requestNativeScroll(-excess / mScaleFactor)
            } else if (mOffsetY < minTy) {
                val excess = mOffsetY - minTy
                mOffsetY = minTy
                requestNativeScroll(-excess / mScaleFactor)
            }
        }

        private fun requestNativeScroll(contentDy: Float) {
            if (contentDy == 0f) {
                return
            }
            val total = contentDy + mVerticalScrollRemainder
            val scrollDy = total.toInt()
            if (scrollDy == 0) {
                mVerticalScrollRemainder = total
                return
            }
            val actual = scrollNativeVertical(scrollDy)
            if (actual == scrollDy) {
                mVerticalScrollRemainder = total - scrollDy
            } else {
                // 已经到内容边界,丢弃未消费的滚动,避免余量积累
                mVerticalScrollRemainder = 0f
            }
        }

        private fun scrollNativeVertical(dy: Int): Int {
            if (dy == 0) {
                return 0
            }
            mLastNativeScrollDy = 0
            mTrackingNativeScroll = true
            scrollBy(0, dy)
            mTrackingNativeScroll = false
            return mLastNativeScrollDy
        }

        private fun maybeStartFling() {
            if (mSuppressFling || mIsPinching || mScaleFactor <= 1.0001f) {
                return
            }
            val tracker = mVelocityTracker ?: return
            tracker.computeCurrentVelocity(1000)
            val vx = tracker.xVelocity
            val vy = tracker.yVelocity
            if (abs(vx) < mMinFlingVelocity && abs(vy) < mMinFlingVelocity) {
                return
            }
            startFling(vx, vy)
        }

        private fun startFling(velocityX: Float, velocityY: Float) {
            stopFling()
            val range = Int.MAX_VALUE / 4
            mFlingScroller.fling(
                0, 0,
                velocityX.toInt(), velocityY.toInt(),
                -range, range, -range, range
            )
            mFlingLastX = 0
            mFlingLastY = 0
            mFlingRunning = true
            postOnAnimation(mFlingRunnable)
        }

        private fun stopFling() {
            mFlingRunning = false
            mFlingScroller.forceFinished(true)
            removeCallbacks(mFlingRunnable)
        }

        private val mFlingRunnable = object : Runnable {
            override fun run() {
                if (!mFlingRunning) {
                    return
                }
                val more = mFlingScroller.computeScrollOffset()
                if (!more) {
                    mFlingRunning = false
                    return
                }
                val cx = mFlingScroller.currX
                val cy = mFlingScroller.currY
                val dx = cx - mFlingLastX
                val dy = cy - mFlingLastY
                mFlingLastX = cx
                mFlingLastY = cy
                if (dx != 0 || dy != 0) {
                    applyPan(dx.toFloat(), dy.toFloat())
                }
                if (!mFlingScroller.isFinished && mFlingRunning) {
                    postOnAnimation(this)
                } else {
                    mFlingRunning = false
                }
            }
        }

        private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!mIsZoomEnabled) {
                    return false
                }
                mIsPinching = true
                mSuppressFling = true
                mLastFocusX = detector.focusX
                mLastFocusY = detector.focusY
                stopFling()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!mIsZoomEnabled) {
                    return false
                }
                val focusX = detector.focusX
                val focusY = detector.focusY
                val dx = focusX - mLastFocusX
                val dy = focusY - mLastFocusY
                mLastFocusX = focusX
                mLastFocusY = focusY
                if (dx != 0f || dy != 0f) {
                    applyPan(dx, dy)
                }
                val factor = detector.scaleFactor
                if (factor != 1f) {
                    applyScale(focusX, focusY, factor)
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                super.onScaleEnd(detector)
                mIsPinching = false
            }
        }
    }
