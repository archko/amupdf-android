package com.archko.reader.pdf.component

data class Rect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val center: Offset get() = Offset((left + right) / 2f, (top + bottom) / 2f)
    val topLeft: Offset get() = Offset(left, top)
    val bottomRight: Offset get() = Offset(right, bottom)
    val isEmpty: Boolean get() = left >= right || top >= bottom

    fun contains(offset: Offset): Boolean {
        return offset.x >= left && offset.x < right && offset.y >= top && offset.y < bottom
    }

    fun contains(x: Float, y: Float): Boolean {
        return x >= left && x < right && y >= top && y < bottom
    }

    fun overlaps(other: Rect): Boolean {
        return left < other.right && right > other.left && top < other.bottom && bottom > other.top
    }

    fun translate(dx: Float, dy: Float): Rect {
        return Rect(left + dx, top + dy, right + dx, bottom + dy)
    }

    fun translate(offset: Offset): Rect {
        return translate(offset.x, offset.y)
    }

    fun intersect(other: Rect): Rect {
        val left = maxOf(this.left, other.left)
        val top = maxOf(this.top, other.top)
        val right = minOf(this.right, other.right)
        val bottom = minOf(this.bottom, other.bottom)
        return if (left < right && top < bottom) Rect(left, top, right, bottom) else Rect(left, top, left, top)
    }

    fun inflate(delta: Float): Rect {
        return Rect(left - delta, top - delta, right + delta, bottom + delta)
    }

    fun deflate(delta: Float): Rect {
        return inflate(-delta)
    }

    companion object {
        @JvmField
        val Zero = Rect(0f, 0f, 0f, 0f)
    }
}
