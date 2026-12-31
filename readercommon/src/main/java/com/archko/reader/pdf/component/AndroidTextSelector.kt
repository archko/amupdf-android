package com.archko.reader.pdf.component

import android.graphics.Bitmap
import com.archko.reader.image.DjvuLoader
import com.archko.reader.pdf.state.OcrEngine
import com.archko.reader.pdf.util.FileTypeUtils
import com.archko.reader.pdf.util.Logger

fun createTextSelector(
    path: String,
    structuredTextCallback: (Int) -> StructuredText?
): TextSelector {
    if (FileTypeUtils.isDjvuFile(path)) {
        return DjvuTextSelector(structuredTextCallback)
    }
    return AndroidTextSelector(structuredTextCallback)
}

fun createStructuredTextImpl(
    path: String,
    nativeStructuredText: Any
): StructuredText {
    if (FileTypeUtils.isDjvuFile(path)) {
        return DjvuStructuredTextImpl(nativeStructuredText)
    }
    return AndroidStructuredTextImpl(nativeStructuredText)
}

/**
 * Android平台的文本选择器实现
 */
class AndroidTextSelector(
    private val structuredTextCallback: (Int) -> StructuredText?
) : TextSelector {

    private val ocrEngine = OcrEngine()

    override fun getStructuredText(pageIndex: Int): StructuredText? {
        return structuredTextCallback(pageIndex)
    }

    override fun quadToScreenQuad(
        quad: MuPdfQuad,
        pdfToScreenTransform: (Float, Float) -> Offset
    ): ScreenQuad {
        val ul = pdfToScreenTransform(quad.ul_x, quad.ul_y)
        val ur = pdfToScreenTransform(quad.ur_x, quad.ur_y)
        val ll = pdfToScreenTransform(quad.ll_x, quad.ll_y)
        val lr = pdfToScreenTransform(quad.lr_x, quad.lr_y)
        return ScreenQuad(ul, ur, ll, lr)
    }

    override fun extractTextFromImage(bitmap: Bitmap): String {
        return ocrEngine.recognizeText(bitmap)
    }
}

/**
 * Android平台的StructuredText实现
 */
class AndroidStructuredTextImpl(
    private val nativeStructuredText: Any
) : StructuredText {

    override fun highlight(startPoint: PagePoint, endPoint: PagePoint): Array<MuPdfQuad> {
        return try {
            val structuredText = nativeStructuredText as com.artifex.mupdf.fitz.StructuredText
            val nativeStart = com.artifex.mupdf.fitz.Point(startPoint.x, startPoint.y)
            val nativeEnd = com.artifex.mupdf.fitz.Point(endPoint.x, endPoint.y)
            val nativeQuads = structuredText.highlight(nativeStart, nativeEnd)
            nativeQuads?.map { quad ->
                MuPdfQuad(
                    ul_x = quad.ul_x, ul_y = quad.ul_y,
                    ur_x = quad.ur_x, ur_y = quad.ur_y,
                    ll_x = quad.ll_x, ll_y = quad.ll_y,
                    lr_x = quad.lr_x, lr_y = quad.lr_y
                )
            }?.toTypedArray() ?: emptyArray()
        } catch (e: Exception) {
            Logger.e("MuPDF highlight error", "${e.message}", e)
            emptyArray()
        }
    }

    override fun selectText(index: Int, startPoint: PagePoint, endPoint: PagePoint): String {
        return try {
            val structuredText = nativeStructuredText as com.artifex.mupdf.fitz.StructuredText
            val nativeStart = com.artifex.mupdf.fitz.Point(startPoint.x, startPoint.y)
            val nativeEnd = com.artifex.mupdf.fitz.Point(endPoint.x, endPoint.y)
            structuredText.copy(nativeStart, nativeEnd) ?: ""
        } catch (e: Exception) {
            Logger.e("MuPDF copy error", "${e.message}", e)
            ""
        }
    }

    override fun snapSelection(
        startPoint: PagePoint,
        endPoint: PagePoint,
        mode: Int
    ): MuPdfQuad? {
        return try {
            val structuredText = nativeStructuredText as com.artifex.mupdf.fitz.StructuredText
            val nativeStart = com.artifex.mupdf.fitz.Point(startPoint.x, startPoint.y)
            val nativeEnd = com.artifex.mupdf.fitz.Point(endPoint.x, endPoint.y)
            val nativeQuad = structuredText.snapSelection(nativeStart, nativeEnd, mode)

            nativeQuad?.let { quad ->
                MuPdfQuad(
                    ul_x = quad.ul_x, ul_y = quad.ul_y,
                    ur_x = quad.ur_x, ur_y = quad.ur_y,
                    ll_x = quad.ll_x, ll_y = quad.ll_y,
                    lr_x = quad.lr_x, lr_y = quad.lr_y
                )
            }
        } catch (e: Exception) {
            Logger.d("MuPDF snapSelection error", "${e.message}")
            null
        }
    }

    override fun search(index: Int, needle: String, flags: Int): Array<Array<MuPdfQuad>> {
        return try {
            val structuredText = nativeStructuredText as com.artifex.mupdf.fitz.StructuredText
            val nativeResults = structuredText.search(needle)

            nativeResults.map { quadArray ->
                quadArray.map { quad ->
                    MuPdfQuad(
                        ul_x = quad.ul_x, ul_y = quad.ul_y,
                        ur_x = quad.ur_x, ur_y = quad.ur_y,
                        ll_x = quad.ll_x, ll_y = quad.ll_y,
                        lr_x = quad.lr_x, lr_y = quad.lr_y
                    )
                }.toTypedArray()
            }.toTypedArray()
        } catch (e: Exception) {
            Logger.d("MuPDF search error", "${e.message}")
            emptyArray()
        }
    }
}

class DjvuTextSelector(
    private val structuredTextCallback: (Int) -> StructuredText?
) : TextSelector {

    private val ocrEngine = OcrEngine()

    override fun getStructuredText(pageIndex: Int): StructuredText? {
        return structuredTextCallback(pageIndex)
    }

    override fun quadToScreenQuad(
        quad: MuPdfQuad,
        pdfToScreenTransform: (Float, Float) -> Offset
    ): ScreenQuad {
        val ul = pdfToScreenTransform(quad.ul_x, quad.ul_y)
        val ur = pdfToScreenTransform(quad.ur_x, quad.ur_y)
        val ll = pdfToScreenTransform(quad.ll_x, quad.ll_y)
        val lr = pdfToScreenTransform(quad.lr_x, quad.lr_y)
        return ScreenQuad(ul, ur, ll, lr)
    }

    override fun extractTextFromImage(bitmap: Bitmap): String {
        return ocrEngine.recognizeText(bitmap)
    }
}

class DjvuStructuredTextImpl(private val text: Any) : StructuredText {
    override fun highlight(startPoint: PagePoint, endPoint: PagePoint): Array<MuPdfQuad> {
        return try {
            val left = minOf(startPoint.x, endPoint.x)
            val top = minOf(startPoint.y, endPoint.y)
            val right = maxOf(startPoint.x, endPoint.x)
            val bottom = maxOf(startPoint.y, endPoint.y)

            Logger.d("highlight", "使用坐标选择 start:($startPoint) end:($endPoint) -> rect:($left,$top,$right,$bottom)")

            if (left != right || top != bottom) {
                val quad = MuPdfQuad(
                    ul_x = left, ul_y = top,
                    ur_x = right, ur_y = top,
                    ll_x = left, ll_y = bottom,
                    lr_x = right, lr_y = bottom
                )
                arrayOf(quad)
            } else {
                emptyArray()
            }
        } catch (e: Exception) {
            Logger.e("AndroidTextSelector", "Exception", e)
            emptyArray()
        }
    }

    override fun selectText(index: Int, startPoint: PagePoint, endPoint: PagePoint): String {
        val loader = text as DjvuLoader
        val result = loader.selectText(
            index,
            startPoint.x.toInt(),
            startPoint.y.toInt(),
            endPoint.x.toInt(),
            endPoint.y.toInt()
        )
        Logger.d("selectText", "start:$startPoint, end:$endPoint, text:$result")
        if (null != result) {
            return result.text
        }
        return ""
    }

    override fun snapSelection(startPoint: PagePoint, endPoint: PagePoint, mode: Int): MuPdfQuad? {
        return null
    }

    override fun search(index: Int, needle: String, flags: Int): Array<Array<MuPdfQuad>> {
        try {
            val loader = text as DjvuLoader
            val nativeResults = loader.searchText(index, needle)

            return nativeResults?.map { result ->
                val x = result.x.toFloat()
                val y = result.y.toFloat()
                val width = result.width.toFloat()
                val height = result.height.toFloat()

                val quad = MuPdfQuad(
                    ul_x = x, ul_y = y,
                    ur_x = x + width, ur_y = y,
                    ll_x = x, ll_y = y + height,
                    lr_x = x + width, lr_y = y + height
                )
                arrayOf(quad)
            }?.toTypedArray() ?: emptyArray()
        } catch (e: Exception) {
            Logger.d("djvu search error", "${e.message}")
            return emptyArray()
        }
    }
}
