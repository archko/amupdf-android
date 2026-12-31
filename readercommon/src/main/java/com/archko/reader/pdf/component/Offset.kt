package com.archko.reader.pdf.component

import kotlin.math.sqrt

data class Offset(
    val x: Float,
    val y: Float
) {
    operator fun plus(other: Offset): Offset = Offset(x + other.x, y + other.y)
    operator fun minus(other: Offset): Offset = Offset(x - other.x, y - other.y)
    operator fun times(operand: Float): Offset = Offset(x * operand, y * operand)
    operator fun div(operand: Float): Offset = Offset(x / operand, y / operand)
    operator fun unaryMinus(): Offset = Offset(-x, -y)

    fun getDistance(): Float = sqrt(x * x + y * y)

    fun getDistanceSquared(): Float = x * x + y * y

    companion object {
        @JvmField
        val Zero = Offset(0f, 0f)
    }
}
