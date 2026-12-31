package com.archko.reader.pdf.decoder
import com.archko.reader.pdf.util.Logger
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.core.entity.ReflowStyle
import cn.archko.pdf.core.entity.ReflowStyleReceiver
import cn.archko.pdf.core.entity.ReflowStyleResult
import cn.archko.pdf.core.utils.FontCSSGenerator
import com.archko.reader.pdf.PdfApp
import com.archko.reader.pdf.cache.APageSizeLoader
import cn.archko.pdf.core.cache.BitmapPool
import com.archko.reader.pdf.cache.CustomImageFetcher
import com.archko.reader.pdf.cache.ImageCache
import com.archko.reader.pdf.component.DecodeTask
import com.archko.reader.pdf.component.IntSize
import com.archko.reader.pdf.component.Offset
import com.archko.reader.pdf.component.Rect
import com.archko.reader.pdf.component.SearchResult
import com.archko.reader.pdf.component.Size
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.DocQuad
import com.archko.reader.pdf.entity.DocumentInfo
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.entity.Item
import com.archko.reader.pdf.entity.PageSizeBean
import com.archko.reader.pdf.entity.ReflowCacheBean
import com.archko.reader.pdf.util.FileTypeUtils
import com.archko.reader.pdf.util.PFDSeekableInputStream
import com.archko.reader.pdf.util.SmartCropUtils
import com.archko.reader.pdf.util.Utils
import com.archko.reader.pdf.util.loadOutlineItems
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

/**
 * @author: archko 2025/4/11 :11:26
 */
public class PdfDecoder(
    public val documentInfo: DocumentInfo,
    private val contentResolver: ContentResolver? = null
) : ImageDecoder, ReflowStyleReceiver {

    private val initialStyle: ReflowStyle by lazy { FontCSSGenerator.getReflowStyle() }
    private var currentStyleKey: String? = null

    private var document: Document? = null

    public val nativeDocument: Document?
        get() = document
    public override var pageCount: Int = 0
    public override var cropMode: Int = CropMode.NONE

    // 私有变量存储原始页面尺寸
    public override var originalPageSizes: List<Size> = listOf()

    // 对外提供的缩放后页面尺寸
    public override var pageSizes: List<Size> = listOf()

    public override var outlineItems: List<Item>? = listOf()

    public override var imageSize: IntSize = IntSize.Zero

    public var viewSize: IntSize = IntSize.Zero

    // 密码相关状态
    public var needsPassword: Boolean = false
    public var isAuthenticated: Boolean = false

    // 页面缓存，最多缓存8页，按访问顺序淘汰
    private val maxPageCache = 8
    private val pageCache = Collections.synchronizedMap(
        object : LinkedHashMap<Int, Page>(maxPageCache, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Page>): Boolean {
                if (size > maxPageCache) {
                    try {
                        eldest.value.destroy()
                    } catch (e: Exception) {
                        Logger.d("Error destroying cached page", "$e")
                    }
                    return true
                }
                return false
            }
        }
    )

    // DisplayList 缓存，避免同一页多个 tile 重复解释 content stream
    private val maxDisplayListCache = 12
    private val displayListCache = object : LinkedHashMap<Int, DisplayList>(
        maxDisplayListCache,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, DisplayList>): Boolean {
            if (size > maxDisplayListCache) {
                try {
                    eldest.value.destroy()
                } catch (e: Exception) {
                    Logger.d("Error destroying cached display list", "$e")
                }
                return true
            }
            return false
        }
    }

    public override val aPageList: MutableList<APage>? = ArrayList()
    private var pageSizeBean: PageSizeBean? = null
    private var cachePage = true
    public override var cacheBean: ReflowCacheBean? = null

    // 链接缓存，避免重复解析
    private val linksCache = ConcurrentHashMap<Int, List<Hyperlink>>()

    private var inputStream: PFDSeekableInputStream? = null
    private var pfdContainer: ParcelFileDescriptor? = null

    public companion object {
        /**
         * 渲染封面页面，根据高宽比进行特殊处理
         */
        public fun renderCoverPage(
            path: String,
            page: Page,
            targetWidth: Int = 160,
            targetHeight: Int = 200
        ): Bitmap? {
            val pWidth = page.bounds.x1 - page.bounds.x0
            val pHeight = page.bounds.y1 - page.bounds.y0

            // 检查是否为极端长宽比的图片（某边大于8000）
            return if (pWidth > 8000 || pHeight > 8000) {
                // 对于极端长宽比，先缩放到目标尺寸之一，再截取
                val scale = if (pWidth > pHeight) {
                    targetWidth.toFloat() / pWidth
                } else {
                    targetHeight.toFloat() / pHeight
                }

                val scaledWidth = (pWidth * scale).toInt()
                val scaledHeight = (pHeight * scale).toInt()

                val cropWidth = maxOf(targetWidth, scaledWidth)
                val cropHeight = maxOf(targetHeight, scaledHeight)
                Logger.d("decode.thumb", "$path, large.width-height:$cropWidth-$cropHeight")
                val cropBitmap = BitmapPool.getInstance().acquire(cropWidth, cropHeight)
                val cropDev = AndroidDrawDevice(cropBitmap, 0, 0, 0, 0, cropWidth, cropHeight)
                val cropCtm = Matrix()
                cropCtm.scale(scale, scale)
                page.run(cropDev, cropCtm, null)
                cropDev.close()
                cropDev.destroy()
                cropBitmap
            } else if (pWidth > pHeight) {
                // 对于宽大于高的页面，按最大比例缩放后截取
                val scale = maxOf(targetWidth.toFloat() / pWidth, targetHeight.toFloat() / pHeight)

                val scaledWidth = (pWidth * scale).toInt()
                val scaledHeight = (pHeight * scale).toInt()

                // 确保裁剪区域不超过目标尺寸
                val cropWidth = maxOf(targetWidth, scaledWidth)
                val cropHeight = maxOf(targetHeight, scaledHeight)

                Logger.d("decode.thumb", "$path, wide.width-height:$cropWidth-$cropHeight")
                val cropBitmap = BitmapPool.getInstance().acquire(cropWidth, cropHeight)
                val cropDev = AndroidDrawDevice(cropBitmap, 0, 0, 0, 0, cropWidth, cropHeight)
                val cropCtm = Matrix()
                cropCtm.scale(scale, scale)
                page.run(cropDev, cropCtm, null)
                cropDev.close()
                cropDev.destroy()
                cropBitmap
            } else {
                // 原始逻辑处理其他情况
                val xscale = targetWidth.toFloat() / pWidth
                val yscale = targetHeight.toFloat() / pHeight

                // 使用最大比例以确保填充整个目标区域
                val scale = maxOf(xscale, yscale)

                val scaledWidth = (pWidth * scale).toInt()
                val scaledHeight = (pHeight * scale).toInt()

                // 确保裁剪区域不超过目标尺寸
                val cropWidth = maxOf(targetWidth, scaledWidth)
                val cropHeight = maxOf(targetHeight, scaledHeight)

                Logger.d("decode.thumb", "$path, width-height:$cropWidth-$cropHeight")
                val cropBitmap = BitmapPool.getInstance().acquire(cropWidth, cropHeight)
                val cropDev = AndroidDrawDevice(cropBitmap, 0, 0, 0, 0, cropWidth, cropHeight)
                val cropCtm = Matrix()
                cropCtm.scale(scale, scale)
                page.run(cropDev, cropCtm, null)
                cropDev.close()
                cropDev.destroy()
                cropBitmap
            }
        }
    }

    init {
        val docPath = documentInfo.path
        if (contentResolver != null && documentInfo.hasUri()) {
            try {
                val uri = Uri.parse(documentInfo.uri)
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    inputStream = PFDSeekableInputStream(pfd)
                    pfdContainer = pfd
                    try {
                        document = Document.openDocument(inputStream!!, "")
                    } catch (e: Exception) {
                        inputStream?.close()
                        pfdContainer?.close()
                        inputStream = null
                        pfdContainer = null
                        throw e
                    }
                    needsPassword = document?.needsPassword() == true
                    if (!needsPassword) {
                        isAuthenticated = true
                        initializeDocument()
                    }
                } else {
                    throw RuntimeException("无法打开URI: ${documentInfo.uri}")
                }
            } catch (e: Exception) {
                throw RuntimeException("无法打开文档: $docPath, 错误: ${e.message}", e)
            }
        } else if (docPath != null) {
            val file = File(docPath)
            if (!file.exists()) {
                throw IllegalArgumentException("文档文件不存在: $docPath")
            }
            if (!file.canRead()) {
                throw SecurityException("无法读取文档文件: $docPath")
            }
            try {
                document = Document.openDocument(docPath)
                needsPassword = document?.needsPassword() == true
                if (!needsPassword) {
                    isAuthenticated = true
                    initializeDocument()
                }
            } catch (e: Exception) {
                throw RuntimeException("无法打开文档: $docPath, 错误: ${e.message}", e)
            }
        } else {
            throw IllegalArgumentException("文档信息不完整: 无路径和URI")
        }
    }

    /**
     * 使用密码认证文档
     * @param password 密码
     * @return 认证是否成功
     */
    public fun authenticatePassword(password: String): Boolean {
        return try {
            val success = document?.authenticatePassword(password) == true
            if (success) {
                isAuthenticated = true
                needsPassword = false
                initializeDocument()
            }
            success
        } catch (e: Exception) {
            Logger.d("密码认证失败", "${e.message}")
            false
        }
    }

    /**
     * 初始化文档（在认证成功后调用）
     */
    private fun initializeDocument() {
        document?.let { doc ->
            val docPath = documentInfo.path ?: documentInfo.uri ?: ""
            if (FileTypeUtils.isReflowable(docPath)) {
                currentStyleKey = FontCSSGenerator.getStyleFingerprint(initialStyle)
                val css = FontCSSGenerator.generateReflowCSS(initialStyle)
                Logger.d("应用自定义CSS", "$css")
                doc.style(true, css)
                val fontSize = initialStyle.fontSize.takeIf { it > 0f }
                    ?: FontCSSGenerator.getDefFontSize()
                layoutDocument(doc, fontSize)
            }
            pageCount = doc.countPages()

            initPageSizeBean()

            if (originalPageSizes.isEmpty()) {
                originalPageSizes = prepareSizes()
            }

            outlineItems = prepareOutlines()
            cacheCoverIfNeeded()
        }
    }

    override fun supportsReflowStyle(): Boolean {
        val path = documentInfo.path ?: documentInfo.uri ?: ""
        return document != null &&
                FileTypeUtils.isReflowable(path) &&
                (isAuthenticated || !needsPassword)
    }

    /**
     * 应用新的流式排版样式。
     *
     * 流式文档（epub/mobi/docx 等）通过 Document.style + Document.layout 重新排版，
     * 不重建 Document，因此不影响密码状态和输入流。
     * aPageList 由调用方在主线程替换，这里只返回独立的新页面列表，避免解码线程改到
     * 正在被 Compose 读取的共享列表。
     */
    override fun applyReflowStyle(style: ReflowStyle): ReflowStyleResult? {
        val docPath = documentInfo.path ?: documentInfo.uri ?: ""
        if (!FileTypeUtils.isReflowable(docPath)) {
            return null
        }
        synchronized(this) {
            val doc = document ?: return null
            try {
                val fontSize = style.fontSize.takeIf { it > 0f }
                    ?: FontCSSGenerator.getDefFontSize()
                // 旧排版下的 Page/DisplayList 不能跨 layout 复用
                clearRenderCaches()
                // fz_style_document：设置 publisher_css + user_css，下一次 layout 会重新解析 HTML/CSS
                doc.style(true, FontCSSGenerator.generateReflowCSS(style))
                layoutDocument(doc, fontSize)
                val newCount = doc.countPages()
                if (newCount <= 0) {
                    return null
                }
                val newSizes = buildPageSizes(
                    doc = doc,
                    fillAPageList = false,
                    saveCache = false
                )
                if (newSizes.isEmpty()) {
                    return null
                }
                val newPages = newSizes.map { APage(it.page, it.width.toFloat(), it.height.toFloat(), 1f) }

                pageCount = newCount
                originalPageSizes = newSizes
                pageSizes = emptyList()
                imageSize = IntSize.Zero
                pageSizeBean = null
                cacheBean = null
                currentStyleKey = FontCSSGenerator.getStyleFingerprint(style)
                outlineItems = prepareOutlines(doc)
                try {
                    if (viewSize.width > 0 && viewSize.height > 0) {
                        calculateSize(viewSize)
                    }
                } catch (e: Exception) {
                    Logger.d("PdfDecoder.applyReflowStyle", "calculateSize failed: ${e.message}")
                }
                Logger.d(
                    "PdfDecoder.applyReflowStyle",
                    "style=$style, pages=$newCount, pagesizes=${newPages.size}"
                )
                return ReflowStyleResult(newPages, newCount)
            } catch (e: Exception) {
                Logger.d("PdfDecoder.applyReflowStyle error", "${e.message}")
                return null
            }
        }
    }

    private fun clearRenderCaches() {
        displayListCache.values.forEach { displayList ->
            try {
                displayList.destroy()
            } catch (e: Exception) {
                Logger.d("Error destroying cached display list", "$e")
            }
        }
        displayListCache.clear()
        pageCache.values.forEach { page ->
            try {
                page.destroy()
            } catch (e: Exception) {
                Logger.d("Error destroying cached page", "$e")
            }
        }
        pageCache.clear()
        linksCache.clear()
    }

    private fun layoutDocument(doc: Document, fontSize: Float) {
        val docPath = documentInfo.path ?: documentInfo.uri ?: ""
        val w: Float =
            Utils.getScreenWidthPixelWithOrientation(PdfApp.app as Context).toFloat()
        val h: Float =
            Utils.getScreenHeightPixelWithOrientation(PdfApp.app as Context).toFloat()
        System.out.printf(
            "width:%s, height:%s, font:%s, open:%s\n",
            w,
            h,
            fontSize,
            docPath
        )
        doc.layout(w, h, fontSize)
    }

    private fun initPageSizeBean() {
        try {
            val count: Int = pageCount
            val psb: PageSizeBean? = APageSizeLoader.loadPageSizeFromFile(
                count,
                documentInfo.path ?: documentInfo.uri ?: "",
                documentInfo.fileSize,
                currentStyleKey
            )
            Logger.d("PdfDecoder.initPageSizeBean", "$psb")

            if (null != psb && psb.list != null && psb.list!!.size == count) {
                // 缓存存在且完整，直接使用
                pageSizeBean = psb
                aPageList!!.addAll(psb.list!!)

                // 从缓存构建 originalPageSizes，避免重复加载页面
                val list = mutableListOf<Size>()
                var totalHeight = 0
                for (aPage in psb.list!!) {
                    val size = Size(
                        aPage.width.toInt(),
                        aPage.height.toInt(),
                        aPage.index,
                        scale = 1.0f,
                        totalHeight,
                    )
                    totalHeight += size.height
                    list.add(size)
                }
                originalPageSizes = list
                Logger.d("PdfDecoder.initPageSizeBean", "从缓存加载了 ${list.size} 个页面尺寸")
                return
            }

            // 缓存不存在或不完整，需要从文档加载
            pageSizeBean = PageSizeBean()
            pageSizeBean!!.list = aPageList
        } catch (e: Exception) {
            Logger.d("PdfDecoder.initPageSizeBean error", "${e.message}")
            aPageList!!.clear()
        }
    }

    /**
     * 检查并缓存封面图片
     */
    private fun cacheCoverIfNeeded() {
        val path = documentInfo.path ?: documentInfo.uri ?: return
        if (pageCount <= 0 || CustomImageFetcher.hasCache(path)) {
            return
        }
        try {
            val page = getPage(0)
            val bitmap = renderCoverPage(path, page)
            CustomImageFetcher.cacheBitmap(bitmap, path)
            if (bitmap != null) {
                BitmapPool.getInstance().release(bitmap)
            }
        } catch (e: Exception) {
            Logger.d("缓存封面失败", "${e.message}")
        }
    }

    override fun size(viewportSize: IntSize): IntSize {
        if ((imageSize == IntSize.Zero || viewSize != viewportSize)
            && viewportSize.width > 0 && viewportSize.height > 0
            && document != null && (isAuthenticated || !needsPassword)
        ) {
            viewSize = viewportSize
            calculateSize(viewportSize)
        }
        return imageSize
    }

    private fun calculateSize(viewportSize: IntSize) {
        if (originalPageSizes.isNotEmpty()) {
            // 文档宽度直接使用viewportSize.width
            val documentWidth = viewportSize.width
            var totalHeight = 0

            // 计算缩放后的页面尺寸
            val scaledPageSizes = mutableListOf<Size>()

            for (i in originalPageSizes.indices) {
                val originalPage = originalPageSizes[i]
                // 计算每页的缩放比例，使宽度等于viewportSize.width
                val scale = 1f * documentWidth / originalPage.width
                val scaledWidth = documentWidth
                val scaledHeight = (originalPage.height * scale).toInt()

                // 创建缩放后的页面尺寸
                val scaledPage = Size(scaledWidth, scaledHeight, i, scale, totalHeight)
                scaledPageSizes.add(scaledPage)
                totalHeight += scaledHeight

                //Logger.d("PdfDecoder.caculateSize", "page $i - original: ${originalPage.width}x${originalPage.height}, scale: $scale, scaled: ${scaledWidth}x${scaledHeight}")
            }

            // 更新对外提供的页面尺寸
            pageSizes = scaledPageSizes

            imageSize = IntSize(documentWidth, totalHeight)
            Logger.d("PdfDecoder.caculateSize", "documentWidth=$documentWidth, totalHeight=$totalHeight, pageCount=${originalPageSizes.size}")
        }
    }

    /**
     * 获取原始页面尺寸
     */
    public fun getOriginalPageSize(index: Int): Size {
        return originalPageSizes[index]
    }

    override fun close() {
        val docPath = documentInfo.path ?: documentInfo.uri ?: ""
        val currentPages = aPageList
        if (cachePage && currentPages != null && currentPages.isNotEmpty() &&
            currentPages.size == pageCount
        ) {
            Logger.d("PdfDecoder.close", "${currentPages.size}")
            try {
                APageSizeLoader.savePageSizeToFile(
                    cropMode,
                    docPath,
                    documentInfo.fileSize,
                    currentPages,
                    currentStyleKey
                )
            } catch (e: Exception) {
                Logger.d("PdfDecoder.close", "保存缓存失败: ${e.message}")
            }
        }

        // 清理 DisplayList 缓存
        displayListCache.values.forEach { displayList ->
            try {
                displayList.destroy()
            } catch (e: Exception) {
                Logger.d("Error destroying cached display list", "$e")
            }
        }
        displayListCache.clear()

        // 清理页面缓存
        pageCache.values.forEach { page ->
            try {
                page.destroy()
            } catch (e: Exception) {
                Logger.d("Error destroying cached page", "$e")
            }
        }
        pageCache.clear()

        // 清理链接缓存
        linksCache.clear()

        document?.destroy()
        document = null

        inputStream?.close()
        pfdContainer?.close()
        inputStream = null
        pfdContainer = null

        // 关闭文档时同步清理全局缓存与位图池，先清 ImageCache 再清 BitmapPool。
        ImageCache.clear()
        BitmapPool.getInstance().clear()
    }

    private fun prepareSizes(): List<Size> {
        return buildPageSizes(document, fillAPageList = true, saveCache = true)
    }

    /**
     * 从指定文档读取全部页面尺寸。
     * 样式重排时传入新文档并关闭 aPageList/缓存写入，构建一份独立列表返回。
     */
    private fun buildPageSizes(
        doc: Document?,
        fillAPageList: Boolean,
        saveCache: Boolean,
    ): List<Size> {
        val list = mutableListOf<Size>()
        var totalHeight = 0
        doc?.let { d ->
            val count = d.countPages()
            for (i in 0 until count) {
                val page = d.loadPage(i)
                val bounds = page.bounds
                val width = bounds.x1.toInt() - bounds.x0.toInt()
                val height = bounds.y1.toInt() - bounds.y0.toInt()
                val size = Size(
                    width,
                    height,
                    i,
                    scale = 1.0f,
                    totalHeight,
                )
                totalHeight += size.height
                page.destroy()
                list.add(size)

                if (fillAPageList) {
                    aPageList!!.add(APage(i, width.toFloat(), height.toFloat(), 1f))
                }
            }

            val docPath = documentInfo.path ?: documentInfo.uri ?: ""
            val currentPages = aPageList
            if (saveCache && fillAPageList && cachePage && currentPages != null && currentPages.isNotEmpty()) {
                try {
                    APageSizeLoader.savePageSizeToFile(
                        cropMode,
                        docPath,
                        documentInfo.fileSize,
                        currentPages,
                        currentStyleKey
                    )
                } catch (e: Exception) {
                    Logger.d("PdfDecoder", "缓存页面尺寸失败: ${e.message}")
                }
            }
        }
        Logger.d("PdfDecoder.buildPageSizes", "从文档加载了 ${list.size} 个页面尺寸")
        return list
    }

    private fun prepareOutlines(): List<Item> {
        return prepareOutlines(document)
    }

    private fun prepareOutlines(doc: Document?): List<Item> {
        return doc?.loadOutlineItems() ?: emptyList()
    }

    /**
     * 获取页面上的链接
     * @param pageIndex 页面索引
     * @return 链接列表
     */
    public override fun getPageLinks(pageIndex: Int): List<Hyperlink> {
        // 只读缓存，不在主线程触碰 MuPDF document/page；
        // 链接由解码线程在渲染缩略图时通过 parseLinksIfNeeded() 解析并写入缓存。
        return linksCache[pageIndex] ?: emptyList()
    }

    private fun decodePageLinks(pageIndex: Int): List<Hyperlink> {
        // 先检查缓存
        if (linksCache.containsKey(pageIndex)) {
            return linksCache[pageIndex]!!
        }

        if (document == null || (!isAuthenticated && needsPassword)) {
            return emptyList()
        }

        return try {
            val page = getPage(pageIndex)
            val links = page.links ?: return emptyList()

            val hyperlinks = mutableListOf<Hyperlink>()

            for (link in links) {
                val hyperlink = Hyperlink()
                hyperlink.bbox = Rect(
                    link.bounds.x0,
                    link.bounds.y0,
                    link.bounds.x1,
                    link.bounds.y1
                )

                val location = document!!.resolveLink(link)
                val targetPage = document!!.pageNumberFromLocation(location)

                if (targetPage >= 0) {
                    // 页面链接
                    hyperlink.linkType = Hyperlink.LINKTYPE_PAGE
                    hyperlink.page = targetPage
                    hyperlink.url = null
                } else {
                    // URL链接
                    hyperlink.linkType = Hyperlink.LINKTYPE_URL
                    hyperlink.url = link.uri
                    hyperlink.page = -1
                }

                hyperlinks.add(hyperlink)
            }

            // 缓存结果
            linksCache[pageIndex] = hyperlinks
            Logger.d("PdfDecoder.getPageLinks", "page=$pageIndex, links=${hyperlinks.size}")

            hyperlinks
        } catch (e: Exception) {
            Logger.d("获取页面链接失败", "$e")
            emptyList()
        }
    }

    private fun decode(
        index: Int,
        scale: Float,
        bitmap: Bitmap,
        patchX: Int,
        patchY: Int,
        decodeLink: Boolean,
        pageOffsetX: Float = 0f,
        pageOffsetY: Float = 0f,
        scaleX: Float = scale,
        scaleY: Float = scale
    ) {
        val ctm = Matrix(scaleX, scaleY)
        // 页内小数偏移直接在页面坐标里平移，比整数 patch 更精确，切边缩略图不会偏一像素
        if (pageOffsetX != 0f || pageOffsetY != 0f) {
            ctm.translate(pageOffsetX, pageOffsetY)
        }
        val dev = AndroidDrawDevice(bitmap, patchX, patchY, 0, 0, bitmap.width, bitmap.height)

        try {
            // 缩略图和 tile 共用同一份 DisplayList，避免页面内容流被重复解析
            val displayList = getDisplayList(index)
            displayList.run(dev, ctm, null)

            // 在解码缩略图时同时解析链接
            parseLinksIfNeeded(index, false, decodeLink)
        } finally {
            dev.close()
            dev.destroy()
        }
    }

    private fun getDisplayList(index: Int): DisplayList {
        displayListCache[index]?.let { return it }

        val displayList = getPage(index).toDisplayList()
        displayListCache[index] = displayList
        return displayList
    }

    private fun emptyBitmap(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(
            width.coerceAtLeast(1),
            height.coerceAtLeast(1),
            Bitmap.Config.RGB_565
        )
        bitmap.eraseColor(Color.WHITE)
        return bitmap
    }

    public override fun renderPage(
        aPage: APage,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int,
        crop: Boolean
    ): Bitmap {
        if (document == null || (!isAuthenticated && needsPassword)) {
            return emptyBitmap(outWidth, outHeight)
        }

        var acquiredBitmap: Bitmap? = null
        try {
            val index = aPage.index
            if (aPage.cropBounds != null && crop) {
                val start = System.currentTimeMillis()
                val cropBounds = aPage.cropBounds!!
                val cropWidth = cropBounds.width().toFloat()
                val cropHeight = cropBounds.height().toFloat()

                val scaleX = outWidth.toFloat() / cropWidth
                val scaleY = outHeight.toFloat() / cropHeight
                val scale = minOf(scaleX, scaleY)

                // 缩略图按整像素落位，但页面坐标里的小数偏移直接进 CTM：
                // 这样切边区域正好铺满缩略图，不会像整数 patch 那样整体偏左。
                val bitmapWidth = round(scale * cropWidth).toInt().coerceAtLeast(1)
                val bitmapHeight = round(scale * cropHeight).toInt().coerceAtLeast(1)
                val bitmap = acquireReusableBitmap(bitmapWidth, bitmapHeight)
                acquiredBitmap = bitmap

                decode(
                    index, scale, bitmap, 0, 0, true,
                    pageOffsetX = -cropBounds.left.toFloat(),
                    pageOffsetY = -cropBounds.top.toFloat(),
                    scaleX = bitmapWidth / cropWidth,
                    scaleY = bitmapHeight / cropHeight
                )
                Logger.d("PdfDecoder.renderPage", "croped page=$index, cos:${System.currentTimeMillis() - start}, $outWidth-$outHeight, 切边后尺寸=${bitmap.width}x${bitmap.height}, offset:${cropBounds.left}-${cropBounds.top}, bounds=$cropBounds")
                return bitmap
            } else {
                val start = System.currentTimeMillis()
                val cropBounds = Rect(0f, 0f, aPage.width, aPage.height)

                val patchX = cropBounds.left.toInt()
                val patchY = cropBounds.top.toInt()
                // 根据输出尺寸计算合适的缩放比例
                val originalSize = originalPageSizes[index]
                val scaleX = outWidth.toFloat() / originalSize.width
                val scaleY = outHeight.toFloat() / originalSize.height
                val scale = minOf(scaleX, scaleY)
                val height = scale * aPage.getHeight(crop)
                val bitmap = acquireReusableBitmap(outWidth, height.toInt())
                acquiredBitmap = bitmap

                decode(index, scale, bitmap, patchX, patchY, true)
                Logger.d("PdfDecoder.renderPage", "page=$index, cos:${System.currentTimeMillis() - start}, 目标尺寸=$outWidth-$outHeight, patch:$patchX-$patchY, bounds=$cropBounds")
                // 如果启用了切边功能但没有cropBounds，检测并设置
                if (crop && cropMode == CropMode.AUTO) {
                    val cropBounds = SmartCropUtils.detectSmartCropBounds(bitmap)
                    // 将缩略图坐标转换为原始PDF坐标
                    val originalPage = originalPageSizes[index]
                    val ratio = originalPage.width.toFloat() / outWidth

                    // 使用宽度比例转换左右边界，使用高度比例转换上下边界
                    val leftBound = (cropBounds.left * ratio)
                    val topBound = (cropBounds.top * ratio)
                    val rightBound = (cropBounds.right * ratio)
                    val bottomBound = (cropBounds.bottom * ratio)
                    val pdfCropBounds = Rect(
                        leftBound,
                        topBound,
                        rightBound,
                        bottomBound
                    )

                    Logger.d("PdfDecoder.cropBounds", "$index, 原始尺寸=${originalPage.width}x${originalPage.height}, 切边区域=($cropBounds), 切边后尺寸=${pdfCropBounds}")
                    if (pdfCropBounds.width < 0 || pdfCropBounds.height < 0) {
                        aPage.autoCropBounds = android.graphics.Rect(
                            0,
                            0,
                            bitmap.width,
                            bitmap.height
                        )
                        return bitmap
                    }
                    aPage.autoCropBounds = android.graphics.Rect(
                        pdfCropBounds.left.toInt(),
                        pdfCropBounds.top.toInt(),
                        pdfCropBounds.right.toInt(),
                        pdfCropBounds.bottom.toInt()
                    )

                    // 真正对图片进行切边处理
                    val croppedBitmap = cropImageBitmap(index, bitmap, cropBounds)
                    if (croppedBitmap !== bitmap) {
                        BitmapPool.getInstance().release(bitmap)
                    }
                    return croppedBitmap
                }
                return bitmap
            }
        } catch (e: Exception) {
            Logger.d("PdfDecoder.renderPage error", "$e")
            acquiredBitmap?.let {
                try {
                    BitmapPool.getInstance().release(it)
                } catch (_: Exception) {
                }
            }
            throw RuntimeException("renderPage failed, index:${aPage.index}", e)
        }
    }

    /**
     * 在解码缩略图时同时解析链接
     * @param pageIndex 页面索引
     * @param forceParse 是否强制解析（即使已缓存）
     */
    private fun parseLinksIfNeeded(
        pageIndex: Int,
        forceParse: Boolean = false,
        decodeLink: Boolean
    ) {
        if (!decodeLink) {
            return
        }
        if (!forceParse && linksCache.containsKey(pageIndex)) {
            return
        }

        decodePageLinks(pageIndex)
    }

    /**
     * 对图片进行切边处理
     */
    private fun cropImageBitmap(
        index: Int,
        originalBitmap: Bitmap,
        cropBounds: Rect
    ): Bitmap {
        val cropX = cropBounds.left.toInt()
        val cropY = cropBounds.top.toInt()
        val cropWidth = (cropBounds.right - cropX).toInt()
        val cropHeight = (cropBounds.bottom - cropY).toInt()

        // 确保切边区域在图片范围内
        val safeX = cropX.coerceIn(0, originalBitmap.width - 1)
        val safeY = cropY.coerceIn(0, originalBitmap.height - 1)
        val safeWidth = cropWidth.coerceIn(1, originalBitmap.width - safeX)
        val safeHeight = cropHeight.coerceIn(1, originalBitmap.height - safeY)

        val croppedBitmap = Bitmap.createBitmap(
            originalBitmap,
            safeX,
            safeY,
            safeWidth,
            safeHeight
        )

        Logger.d("PdfDecoder.cropImageBitmap", "$index, 原始尺寸=${originalBitmap.width}x${originalBitmap.height}, 切边区域=($safeX,$safeY,$safeWidth,$safeHeight), 切边后尺寸=${croppedBitmap.width}x${croppedBitmap.height}")

        return croppedBitmap
    }

    public override fun renderPageRegion(
        region: Rect,
        index: Int,
        scale: Float,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        if (document == null || (!isAuthenticated && needsPassword)) {
            return emptyBitmap(outWidth, outHeight)
        }

        // 与 Page 的整数纹理边界一致：相邻 tile 的补丁原点首尾相接，不重叠
        val patchX = round(region.left).toInt()
        val patchY = round(region.top).toInt()
        val start = System.currentTimeMillis()
        val bitmap = acquireReusableBitmap(outWidth, outHeight)
        try {
            decode(index, scale, bitmap, patchX, patchY, false)
            Logger.d("PdfDecoder.renderPageRegion", "index:$index, cos:${System.currentTimeMillis() - start}, scale:$scale, w-h:$outWidth-$outHeight, offset:$patchX-$patchY, bounds:$region")
            return bitmap
        } catch (e: Exception) {
            Logger.d("PdfDecoder.renderPageRegion error", "$e")
            try {
                BitmapPool.getInstance().release(bitmap)
            } catch (_: Exception) {
            }
            throw RuntimeException("renderPageRegion failed, index:$index", e)
        }
    }

    public override fun renderPageRegion(
        task: DecodeTask,
        totalScale: Float
    ): Bitmap {
        // 1. 从对象池获取 Bitmap 并清空
        val bitmap: Bitmap = BitmapPool.getInstance().acquire(task.width, task.height)
        //bitmap.eraseColor(android.graphics.Color.WHITE)

        decode(
            task.pageIndex,
            totalScale,
            bitmap,
            task.pageSliceBounds.left.toInt(),
            task.pageSliceBounds.top.toInt(),
            false
        )

        return bitmap
    }

    public override fun getStructuredText(index: Int): Any? {
        if (document == null || (!isAuthenticated && needsPassword)) {
            return null
        }
        val page = getPage(index)
        return page.toStructuredText()
    }

    /**
     * 解析PDF页面为reflow内容（文本和图片）
     * 注意：此方法必须在主线程调用，MuPDF不支持多线程
     */
    public fun decodeReflowItem(pageIndex: Int): List<ReflowBean> {
        val reflowBeans = mutableListOf<ReflowBean>()

        if (document == null || (!isAuthenticated && needsPassword)) {
            return reflowBeans
        }

        try {
            val page = getPage(pageIndex)

            // 提取文本内容
            val result = page.textAsText("preserve-whitespace,inhibit-spaces,preserve-images")
            val text = if (null != result) {
                ParseTextMain.parseAsHtmlList(result, pageIndex)
            } else null

            if (text != null && text.isNotEmpty()) {
                reflowBeans.addAll(text)
            }

            // 注意：这里不调用page.destroy()，因为页面被缓存了
        } catch (e: Exception) {
            Logger.d("decodeReflow error for page $pageIndex", "$e")
            // 如果解析失败，返回空列表
        }

        return reflowBeans
    }

    /**
     * 解析单个页面的文本内容（用于TTS快速启动）
     */
    public override fun decodeReflowSinglePage(pageIndex: Int): ReflowBean? {
        if (document == null || (!isAuthenticated && needsPassword)) {
            return null
        }

        if (pageIndex < 0 || pageIndex >= originalPageSizes.size) {
            return null
        }

        return try {
            val page = getPage(pageIndex)
            val result = page.textAsText("preserve-whitespace,inhibit-spaces")
            val text = if (null != result) {
                ParseTextMain.parseAsText(result)
            } else null

            if (null != text && text.isNotEmpty() && text.isNotBlank()) {
                val pageText = text.trim()
                if (pageText.length > 10) {
                    ReflowBean(
                        data = pageText,
                        type = ReflowBean.TYPE_STRING,
                        page = pageIndex.toString()
                    )
                } else {
                    null
                }
            } else {
                null
            }
        } catch (e: Exception) {
            Logger.d("TTS", "解码第${pageIndex + 1}页失败: ${e.message}")
            null
        }
    }

    /**
     * 解析所有页面的文本内容（用于TTS后台缓存）
     */
    public override fun decodeReflowAllPages(): List<ReflowBean> {
        if (document == null || (!isAuthenticated && needsPassword)) {
            return emptyList()
        }

        val totalPages = originalPageSizes.size
        Logger.d("TTS", "开始解析所有页面，共${totalPages}页")
        val allTexts = mutableListOf<ReflowBean>()

        var addedPages = 0
        var skippedPages = 0

        for (currentPage in 0 until totalPages) {
            try {
                val page = getPage(currentPage)
                val result = page.textAsText("preserve-whitespace,inhibit-spaces")
                val text = if (null != result) {
                    ParseTextMain.parseAsText(result)
                } else null

                if (null != text && text.isNotEmpty() && text.isNotBlank()) {
                    val pageText = text.trim()
                    if (pageText.length > 10) { // 只添加有意义的文本
                        allTexts.add(
                            ReflowBean(
                                data = pageText,
                                type = ReflowBean.TYPE_STRING,
                                page = currentPage.toString()
                            )
                        )
                        addedPages++
                    } else {
                        Logger.d("TTS", "第${currentPage + 1}页文本太短: ${pageText.length}")
                        skippedPages++
                    }
                } else {
                    Logger.d("TTS", "第${currentPage + 1}页无文本内容")
                    skippedPages++
                }
            } catch (e: Exception) {
                Logger.d("TTS", "解码第${currentPage + 1}页失败: ${e.message}")
                skippedPages++
            }
        }

        Logger.d("TTS", "解析完成，有效页数=$addedPages，跳过页数=$skippedPages")
        return allTexts
    }

    /**
     * 获取或创建页面，支持缓存
     */
    private fun getPage(index: Int): Page {
        return pageCache.getOrPut(index) {
            document!!.loadPage(index)
        }
    }

    /**
     * 优先尝试从ImageCache/BitmapPool复用Bitmap
     */
    private fun acquireReusableBitmap(width: Int, height: Int): Bitmap {
        // 优先从BitmapPool获取，这样可以复用已回收的bitmap
        return BitmapPool.getInstance().acquire(width, height)
    }

    // ========== 切边相关方法 ==========

    /**
     * 在文档中搜索文本
     */
    override fun search(
        query: String,
        caseSensitive: Boolean
    ): List<SearchResult> {
        if (query.isBlank() || document == null) {
            return emptyList()
        }

        val results = mutableListOf<SearchResult>()

        try {
            for (pageIndex in 0 until pageCount) {
                val page = getPage(pageIndex)

                // 使用MuPDF的search功能 - 返回 Quad[][]（二维数组）
                val searchQuery = if (caseSensitive) query else query.lowercase()
                val quadArrays = page.search(searchQuery)

                if (quadArrays.isNotEmpty()) {
                    // 获取页面文本用于上下文
                    val structuredText =
                        getStructuredText(pageIndex) as? com.artifex.mupdf.fitz.StructuredText
                    val pageText = structuredText?.asText() ?: ""

                    // 为每个匹配创建结果 - quadArrays是二维数组，每个匹配可能有多个quad
                    quadArrays.forEach { quadArray ->
                        if (quadArray.isNotEmpty()) {
                            // 提取上下文（匹配文本前后各30个字符）
                            val matchIndex = if (caseSensitive && pageText.isNotEmpty()) {
                                pageText.indexOf(query)
                            } else if (pageText.isNotEmpty()) {
                                pageText.lowercase().indexOf(searchQuery)
                            } else {
                                -1
                            }

                            val contextStart = (matchIndex - 30).coerceAtLeast(0)
                            val contextEnd =
                                (matchIndex + query.length + 30).coerceAtMost(pageText.length)
                            val context = if (matchIndex >= 0 && pageText.isNotEmpty()) {
                                pageText.substring(contextStart, contextEnd).trim()
                            } else {
                                query
                            }

                            // 转换所有quad到我们的MuPdfQuad格式
                            val convertedQuads = quadArray.map { quad ->
                                DocQuad(
                                    ul = Offset(quad.ul_x, quad.ul_y),
                                    ur = Offset(quad.ur_x, quad.ur_y),
                                    ll = Offset(quad.ll_x, quad.ll_y),
                                    lr = Offset(quad.lr_x, quad.lr_y)
                                )
                            }

                            results.add(
                                SearchResult(
                                    pageIndex = pageIndex,
                                    text = query,
                                    quads = convertedQuads,
                                    context = context
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Logger.d("PdfDecoder.search error", "${e.message}")
            e.printStackTrace()
        }

        Logger.d("PdfDecoder", "search: query='$query', found ${results.size} results")
        return results
    }
}