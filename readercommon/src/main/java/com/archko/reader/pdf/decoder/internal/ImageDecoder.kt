package com.archko.reader.pdf.decoder.internal

import android.graphics.Bitmap
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.ReflowBean
import com.archko.reader.pdf.component.DecodeTask
import com.archko.reader.pdf.component.IntSize
import com.archko.reader.pdf.component.Rect
import com.archko.reader.pdf.component.SearchResult
import com.archko.reader.pdf.component.Size
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.entity.Item
import com.archko.reader.pdf.entity.ReflowCacheBean

/**
 * @author: archko 2025/4/11 :15:51
 */
interface ImageDecoder {

    var pageCount: Int
    var pageSizes: List<Size>
    var originalPageSizes: List<Size>
    var outlineItems: List<Item>?
    var cropMode: Int
    val aPageList: MutableList<APage>?
    var cacheBean: ReflowCacheBean?

    /** Size of the full image, without any scaling applied. */
    var imageSize: IntSize

    fun size(viewportSize: IntSize): IntSize

    fun getPageLinks(pageIndex: Int): List<Hyperlink>

    fun renderPage(
        aPage: APage,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int,
        crop: Boolean
    ): Bitmap

    fun renderPageRegion(
        region: Rect,
        index: Int,
        scale: Float,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int
    ): Bitmap

    fun renderPageRegion(
        task: DecodeTask,
        totalScale: Float
    ): Bitmap

    fun close()

    fun getStructuredText(index: Int): Any?

    fun decodeReflowSinglePage(pageIndex: Int): ReflowBean?

    fun decodeReflowAllPages(): List<ReflowBean>

    fun search(query: String, caseSensitive: Boolean = false): List<SearchResult> {
        return emptyList()
    }
}
