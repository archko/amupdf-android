package cn.archko.pdf.decode

import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import cn.archko.pdf.common.ReflowCache
import cn.archko.pdf.common.ReflowHelper
import com.archko.reader.pdf.cache.ImageCache
import cn.archko.pdf.core.entity.APage
import com.archko.reader.k2pdfopt.K2PdfOpt
import com.archko.reader.pdf.component.IntSize
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.PageSizeBean
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

/**
 * Compatibility layer used by the legacy thumbnail/grid/edit/reflow screens.
 * All actual rendering is delegated to the new ImageDecoder implementation.
 */
class DocDecodeService(private val decoder: ImageDecoder) {

    interface IView {
        fun getWidth(): Int
        fun getHeight(): Int
    }

    interface DecodeCallback {
        fun decodeComplete(bitmap: Bitmap?, param: Boolean, args: Any?)
        fun shouldRender(index: Int, param: Boolean): Boolean
    }

    private var containerView: IView? = null
    private var pageSizeBean: PageSizeBean? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "DocDecodeService")
    }
    private val tasks = HashMap<String, Future<*>>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val k2PdfOpt = K2PdfOpt()
    private var reflowCache: ReflowCache? = null
    @Volatile
    private var isRecycled = false

    val document: ImageDecoder
        get() = decoder

    val pageList: MutableList<APage>
        get() = decoder.aPageList ?: mutableListOf()

    val pageCount: Int
        get() = decoder.pageCount

    fun setContainerView(containerView: IView?) {
        this.containerView = containerView
    }

    fun open(path: String?, cachePage: Boolean): ImageDecoder {
        if (!path.isNullOrBlank()) {
            reflowCache = ReflowCache(path)
        }
        val list = decoder.aPageList
        pageSizeBean = PageSizeBean().apply {
            this.list = list?.toMutableList() ?: mutableListOf()
            this.cropMode = decoder.cropMode
        }
        return decoder
    }

    fun getPageSizeBean(): PageSizeBean? = pageSizeBean

    fun getAPage(pageIndex: Int): APage {
        return pageList.getOrNull(pageIndex) ?: APage(pageIndex, 1f, 1f, 1f)
    }

    fun renderPagePreview(pageIndex: Int, targetWidth: Int): Bitmap? {
        val aPage = pageList.getOrNull(pageIndex) ?: return null
        val width = targetWidth.coerceAtLeast(1)
        val ratio = if (aPage.width > 0f) aPage.height / aPage.width else 1f
        val height = (width * ratio).roundToInt().coerceAtLeast(1)
        return try {
            decoder.renderPage(
                aPage,
                IntSize(width, height),
                width,
                height,
                false
            )
        } catch (_: Exception) {
            null
        }
    }

    fun applyManualCrop(rect: android.graphics.Rect?) {
        if (rect == null) return
        pageList.forEach { page ->
            page.manualCropBounds = rect
            page.setCropBounds(rect)
        }
    }

    fun decodePage(
        decodeKey: String,
        node: Any?,
        crop: Boolean,
        pageNumber: Int,
        decodeCallback: DecodeCallback,
        zoom: Float,
        pageSliceBounds: RectF,
        dpi: Int,
        fontSize: Float,
        wordSpacing: Float = -0.2f
    ) {
        if (isRecycled) return
        val future = executor.submit {
            try {
                performDecode(
                    decodeKey = decodeKey,
                    crop = crop,
                    pageNumber = pageNumber,
                    callback = decodeCallback,
                    zoom = zoom,
                    pageSliceBounds = pageSliceBounds,
                    dpi = dpi,
                    fontSize = fontSize,
                    wordSpacing = wordSpacing
                )
            } catch (e: Exception) {
                Log.e(TAG, "decode error:$pageNumber, $e")
                decodeCallback.decodeComplete(null, false, null)
            }
        }
        val old = tasks.put(decodeKey, future)
        old?.cancel(false)
    }

    fun stopDecoding(decodeKey: String) {
        if (isRecycled) return
        val future = tasks.remove(decodeKey)
        if (future != null && !future.isDone) {
            future.cancel(false)
        }
    }

    private fun performDecode(
        decodeKey: String,
        crop: Boolean,
        pageNumber: Int,
        callback: DecodeCallback,
        zoom: Float,
        pageSliceBounds: RectF,
        dpi: Int,
        fontSize: Float,
        wordSpacing: Float
    ) {
        if (isRecycled) return
        if (!callback.shouldRender(pageNumber, dpi == 0)) {
            return
        }
        val aPage = pageList.getOrNull(pageNumber) ?: return
        val pageWidthPts = aPage.getWidth(crop)
        val pageHeightPts = aPage.getHeight(crop)
        val renderDpi = if (dpi > 0) ReflowHelper.renderDpiForPage(pageWidthPts, pageHeightPts) else 0f

        var reflowKey: String? = null
        val cache = reflowCache
        if (dpi > 0 && cache != null) {
            reflowKey = cache.buildKey(
                pageNumber,
                getTargetWidth(),
                getTargetHeight(),
                dpi,
                renderDpi,
                fontSize,
                wordSpacing,
                crop,
                com.archko.reader.pdf.component.Vertical,
                pageSliceBounds
            )
            val cached = cache.load(reflowKey)
            if (!cached.isNullOrEmpty()) {
                if (!callback.shouldRender(pageNumber, dpi == 0)) {
                    cached.forEach { it.recycle() }
                    return
                }
                finishDecoding(callback, null, cached, pageNumber)
                return
            }
        }

        val cachedBitmap = ImageCache.getBitmap(decodeKey)
        if (cachedBitmap != null) {
            val sourceDpi = ReflowHelper.sourceDpiForBitmap(
                cachedBitmap.width,
                aPage.getWidth(crop) * pageSliceBounds.width()
            ).takeIf { it > 0f } ?: renderDpi
            k2pdfAndFinish(callback, cachedBitmap, sourceDpi, dpi, fontSize, wordSpacing, reflowKey, pageNumber)
            return
        }

        val targetWidth = getTargetWidth().takeIf { it > 0 } ?: 360
        val sliceWidth = if (pageSliceBounds.width() > 0f) pageSliceBounds.width() else 1f
        val sliceHeight = if (pageSliceBounds.height() > 0f) pageSliceBounds.height() else 1f
        val outWidth: Int
        val outHeight: Int
        if (dpi > 0) {
            val scale = renderDpi / 72f
            outWidth = (scale * pageWidthPts * sliceWidth).roundToInt().coerceAtLeast(1)
            outHeight = (scale * pageHeightPts * sliceHeight).roundToInt().coerceAtLeast(1)
        } else {
            outWidth = (targetWidth * zoom * sliceWidth).roundToInt().coerceAtLeast(1)
            val ratio = if (pageWidthPts > 0f) pageHeightPts / pageWidthPts else 1f
            outHeight = (targetWidth * zoom * ratio * sliceHeight).roundToInt().coerceAtLeast(1)
        }

        val bitmap = decoder.renderPage(
            aPage,
            IntSize(getTargetWidth(), getTargetHeight()),
            outWidth,
            outHeight,
            crop
        )
        if (!callback.shouldRender(pageNumber, dpi == 0)) {
            return
        }
        ImageCache.addBitmap(decodeKey, bitmap)
        val sourceDpi = ReflowHelper.sourceDpiForBitmap(
            bitmap.width,
            aPage.getWidth(crop) * pageSliceBounds.width()
        ).takeIf { it > 0f } ?: renderDpi
        k2pdfAndFinish(callback, bitmap, sourceDpi, dpi, fontSize, wordSpacing, reflowKey, pageNumber)
    }

    private fun k2pdfAndFinish(
        callback: DecodeCallback,
        bitmap: Bitmap,
        sourceDpi: Float,
        dpi: Int,
        fontSize: Float,
        wordSpacing: Float,
        reflowKey: String?,
        pageNumber: Int
    ) {
        var bitmaps: List<Bitmap>? = null
        if (dpi > 0) {
            bitmaps = ReflowHelper.k2pdf2bitmap(
                k2PdfOpt,
                fontSize,
                bitmap,
                getTargetWidth(),
                getTargetHeight(),
                dpi,
                sourceDpi,
                wordSpacing
            )
        }
        finishDecoding(callback, bitmap, bitmaps, pageNumber)
        val cache = reflowCache
        if (!bitmaps.isNullOrEmpty() && cache != null && reflowKey != null) {
            cache.save(reflowKey, bitmaps)
        }
    }

    private fun finishDecoding(
        callback: DecodeCallback,
        bitmap: Bitmap?,
        bitmaps: List<Bitmap>?,
        pageNumber: Int
    ) {
        val args = arrayOf<Any?>(bitmaps, pageNumber)
        callback.decodeComplete(bitmap, false, args)
    }

    private fun getTargetWidth(): Int {
        val w = containerView?.getWidth() ?: 0
        return if (w > 0) w else 720
    }

    private fun getTargetHeight(): Int {
        val h = containerView?.getHeight() ?: 0
        return if (h > 0) h else 1280
    }

    fun recycle() {
        if (isRecycled) return
        isRecycled = true
        tasks.values.forEach { it.cancel(false) }
        tasks.clear()
        executor.shutdownNow()
        reflowCache = null
        try {
            decoder.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "DocDecodeService"
    }
}
