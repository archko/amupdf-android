package com.archko.reader.pdf.component

import android.graphics.Bitmap

/**
 * MuPDF Point类的抽象表示
 */
data class PagePoint(
    val x: Float,
    val y: Float
)

/**
 * MuPDF Quad类的抽象表示
 */
data class MuPdfQuad(
    val ul_x: Float, val ul_y: Float,
    val ur_x: Float, val ur_y: Float,
    val ll_x: Float, val ll_y: Float,
    val lr_x: Float, val lr_y: Float
)

/**
 * 结构化文本接口，对应MuPDF的StructuredText
 */
interface StructuredText {
    fun highlight(startPoint: PagePoint, endPoint: PagePoint): Array<MuPdfQuad>

    fun selectText(index: Int, startPoint: PagePoint, endPoint: PagePoint): String

    fun snapSelection(startPoint: PagePoint, endPoint: PagePoint, mode: Int): MuPdfQuad?

    fun search(index: Int, needle: String, flags: Int = 0): Array<Array<MuPdfQuad>>
}

/**
 * 文本选择接口，由不同平台实现
 */
interface TextSelector {
    fun getStructuredText(pageIndex: Int): StructuredText?

    fun quadToScreenQuad(
        quad: MuPdfQuad,
        pdfToScreenTransform: (Float, Float) -> Offset
    ): ScreenQuad

    fun extractTextFromImage(bitmap: Bitmap): String
}

/**
 * 屏幕坐标系的四边形
 */
data class ScreenQuad(
    val ul: Offset = Offset.Zero,
    val ur: Offset = Offset.Zero,
    val ll: Offset = Offset.Zero,
    val lr: Offset = Offset.Zero
)

/**
 * 文本选择数据类
 */
data class TextSelection(
    val startPoint: PagePoint,
    val endPoint: PagePoint,
    val text: String,
    val quads: Array<MuPdfQuad>
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as TextSelection

        if (startPoint != other.startPoint) return false
        if (endPoint != other.endPoint) return false
        if (text != other.text) return false
        if (!quads.contentEquals(other.quads)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = startPoint.hashCode()
        result = 31 * result + endPoint.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + quads.contentHashCode()
        return result
    }
}

/**
 * 文本选择常量
 */
object TextSelectionConstants {
    const val SELECT_CHARS: Int = 0
    const val SELECT_WORDS: Int = 1
    const val SELECT_LINES: Int = 2
}
