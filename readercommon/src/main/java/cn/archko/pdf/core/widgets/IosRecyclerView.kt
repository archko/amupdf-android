package cn.archko.pdf.core.widgets

import android.content.Context
import android.util.AttributeSet
import android.widget.OverScroller
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/**
 * 与 DocumentView 一致的惯性滑动参数：
 * 更小的摩擦系数让 fling 滑行更久，初速度略放大贴近 iOS 手感。
 */
const val IOS_FLING_FRICTION = 0.005f
const val IOS_FLING_VELOCITY_SCALE = 1.15f

/**
 * 使用自定义摩擦力和初速度缩放的 OverScroller。
 */
class IosOverScroller(context: Context) : OverScroller(context) {

    init {
        setFriction(IOS_FLING_FRICTION)
    }

    override fun fling(
        startX: Int,
        startY: Int,
        velocityX: Int,
        velocityY: Int,
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int
    ) {
        super.fling(
            startX,
            startY,
            (velocityX * IOS_FLING_VELOCITY_SCALE).roundToInt(),
            (velocityY * IOS_FLING_VELOCITY_SCALE).roundToInt(),
            minX,
            maxX,
            minY,
            maxY
        )
    }
}

/**
 * 替换 RecyclerView 内部 ViewFlinger 使用的 OverScroller，
 * 保留 RecyclerView 自身的滚动状态、nested scrolling 和回收逻辑，
 * 只改变 fling 曲线。失败时回退到系统默认实现。
 */
internal fun RecyclerView.installIosFlingScroller() {
    try {
        val viewFlingerField = RecyclerView::class.java.getDeclaredField("mViewFlinger")
        viewFlingerField.isAccessible = true
        val viewFlinger = viewFlingerField.get(this) ?: return
        val scrollerField = viewFlinger.javaClass.getDeclaredField("mOverScroller")
        scrollerField.isAccessible = true
        scrollerField.set(viewFlinger, IosOverScroller(context))
    } catch (_: Throwable) {
        // 字段变化时退回系统默认 fling，不影响功能
    }
}

/**
 * 使用 iOS 风格惯性滑动的 RecyclerView。
 */
open class IosRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    init {
        installIosFlingScroller()
    }
}
