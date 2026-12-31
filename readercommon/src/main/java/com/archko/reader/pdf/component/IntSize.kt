package com.archko.reader.pdf.component

data class IntSize(
    val width: Int,
    val height: Int
) {
    companion object {
        @JvmField
        val Zero = IntSize(0, 0)
    }
}
