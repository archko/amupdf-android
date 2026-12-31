package com.archko.reader.pdf.decoder
import com.archko.reader.pdf.util.Logger
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.ReflowBean
import com.archko.reader.image.DjvuLoader
import com.archko.reader.pdf.cache.APageSizeLoader
import cn.archko.pdf.core.cache.BitmapPool
import com.archko.reader.pdf.cache.CustomImageFetcher
import com.archko.reader.pdf.cache.ImageCache
import com.archko.reader.pdf.component.DecodeTask
import com.archko.reader.pdf.component.IntSize
import com.archko.reader.pdf.component.Offset
import com.archko.reader.pdf.component.Rect
import com.archko.reader.pdf.component.Size
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.DocumentInfo
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.entity.Item
import com.archko.reader.pdf.entity.PageSizeBean
import com.archko.reader.pdf.entity.ReflowCacheBean
import com.archko.reader.pdf.util.SmartCropUtils
import com.archko.reader.pdf.util.convertDjvuOutlinesToItems
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round

private fun decodeDjvuRegionToBitmap(
    loader: DjvuLoader,
    pageIndex: Int,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    scale: Float,
    pageWidth: Int,
    pageHeight: Int
): Bitmap? {
    val patchX = x.coerceAtLeast(0)
    val patchY = y.coerceAtLeast(0)
    val clippedWidth = width.coerceAtMost((pageWidth - patchX).coerceAtLeast(1))
    val clippedHeight = height.coerceAtMost((pageHeight - patchY).coerceAtLeast(1))
    val outWidth = (clippedWidth * scale).toInt().coerceAtLeast(1)
    val outHeight = (clippedHeight * scale).toInt().coerceAtLeast(1)

    val bitmap = BitmapPool.getInstance().acquire(outWidth, outHeight)
    val success = loader.decodeRegionToBitmap(
        pageIndex,
        patchX,
        patchY,
        clippedWidth,
        clippedHeight,
        scale,
        bitmap
    )
    if (!success) {
        BitmapPool.getInstance().release(bitmap)
        return null
    }
    return bitmap
}

/**
 * @author: archko 2025/11/9 :6:26
 */
public class DjvuDecoder(
    public val documentInfo: DocumentInfo,
    private val contentResolver: ContentResolver? = null
) : ImageDecoder {

    public override var pageCount: Int = 0
    public override var cropMode: Int = CropMode.NONE

    // 私有变量存储原始页面尺寸
    public override var originalPageSizes: List<Size> = listOf()

    // 对外提供的缩放后页面尺寸
    public override var pageSizes: List<Size> = listOf()

    public override var outlineItems: List<Item>? = listOf()

    public override var imageSize: IntSize = IntSize.Zero

    public var viewSize: IntSize = IntSize.Zero

    public override val aPageList: MutableList<APage> = ArrayList()
    private var pageSizeBean: PageSizeBean? = null
    private var cachePage = true
    public override var cacheBean: ReflowCacheBean? = null

    private val linksCache = mutableMapOf<Int, List<Hyperlink>>()
    private var djvuLoader: DjvuLoader? = null
    private val regionPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    // 当前页整页位图缓存，避免同一页多个 tile 重复 ddjvu_page_render
    private val maxFullPageCacheBytes = 24L * 1024 * 1024
    private var fullPageCacheIndex = -1
    private var fullPageCacheScale = 0f
    private var fullPageCacheBitmap: Bitmap? = null

    public companion object {
        /**
         * 渲染封面页面，根据高宽比进行特殊处理
         */
        public fun renderCoverPage(
            djvuLoader: DjvuLoader,
            outWidth: Int,
            outHeight: Int,
        ): Bitmap? {
            try {
                if (!djvuLoader.isOpened || djvuLoader.djvuInfo?.pages == 0) {
                    return null
                }

                val pageInfo = djvuLoader.getPageInfo(0) ?: return null
                val pageWidth = pageInfo.width
                val pageHeight = pageInfo.height
                val scaleX = outWidth.toFloat() / pageWidth
                val scaleY = outHeight.toFloat() / pageHeight
                val scale = minOf(scaleX, scaleY)

                Logger.d("renderDjvuPage", "目标尺寸=$outWidth-$outHeight, 原始=${pageWidth}x${pageHeight}, 缩放=$scale")

                val bitmap = decodeDjvuRegionToBitmap(
                    djvuLoader,
                    0,
                    0,
                    0,
                    pageWidth,
                    pageHeight,
                    scale,
                    pageWidth,
                    pageHeight
                )

                return bitmap
            } catch (e: Exception) {
                Logger.d("DjvuDecoder.renderPage error", "$e")
                return null
            }
        }
    }

    init {
        val docPath = documentInfo.path
        djvuLoader = DjvuLoader()

        if (contentResolver != null && documentInfo.hasUri()) {
            try {
                val uri = Uri.parse(documentInfo.uri)
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val fd = pfd.detachFd()
                    djvuLoader!!.openDjvuFd(fd)
                    pfd.close()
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
            djvuLoader!!.openDjvu(docPath)
        } else {
            throw IllegalArgumentException("文档信息不完整: 无路径和URI")
        }

        val djvuInfo = djvuLoader!!.djvuInfo
        if (djvuInfo != null) {
            pageCount = djvuInfo.pages
        }

        initPageSizeBean()

        if (originalPageSizes.isEmpty()) {
            originalPageSizes = prepareSizes()
        }

        outlineItems = prepareOutlines()
        cacheCoverIfNeeded()
    }

    private fun initPageSizeBean() {
        try {
            val count: Int = pageCount
            val psb: PageSizeBean? = APageSizeLoader.loadPageSizeFromFile(count, documentInfo.path ?: documentInfo.uri ?: "", documentInfo.fileSize)
            Logger.d("DjvuDecoder.initPageSizeBean", "$psb")

            if (null != psb && psb.list != null && psb.list!!.size == count) {
                // 缓存存在且完整，直接使用
                pageSizeBean = psb
                psb.list?.let { aPageList.addAll(it) }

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
                Logger.d("DjvuDecoder.initPageSizeBean", "从缓存加载了 ${list.size} 个页面尺寸")
                return
            }

            // 缓存不存在或不完整，需要从文档加载
            pageSizeBean = PageSizeBean()
            pageSizeBean!!.list = aPageList
        } catch (e: Exception) {
            Logger.d("DjvuDecoder.initPageSizeBean error", "${e.message}")
            aPageList.clear()
        }
    }

    /**
     * 检查并缓存封面图片
     */
    private fun cacheCoverIfNeeded() {
        val path = documentInfo.path ?: documentInfo.uri ?: return
        if (null == djvuLoader || pageCount <= 0 || CustomImageFetcher.hasCache(path)) {
            return
        }
        try {
            val bitmap = renderCoverPage(djvuLoader!!, 160, 200)
            CustomImageFetcher.cacheBitmap(bitmap, path)
            bitmap?.let { BitmapPool.getInstance().release(it) }
        } catch (e: Exception) {
            Logger.d("缓存封面失败", "${e.message}")
        }
    }

    override fun size(viewportSize: IntSize): IntSize {
        if ((imageSize == IntSize.Zero || viewSize != viewportSize)
            && viewportSize.width > 0 && viewportSize.height > 0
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
            var totalHeight = 0f  // 使用浮点数累积，避免舍入误差

            // 计算缩放后的页面尺寸
            val scaledPageSizes = mutableListOf<Size>()

            for (i in originalPageSizes.indices) {
                val originalPage = originalPageSizes[i]
                // 计算每页的缩放比例，使宽度等于viewportSize.width
                val scale = 1f * documentWidth / originalPage.width
                val scaledWidth = documentWidth
                val scaledHeight = originalPage.height * scale  // 保持浮点数精度

                // 创建缩放后的页面尺寸，yOffset使用当前累积的浮点数值转换为整数
                val scaledPage =
                    Size(scaledWidth, scaledHeight.toInt(), i, scale, totalHeight.toInt())
                scaledPageSizes.add(scaledPage)
                totalHeight += scaledHeight  // 浮点数累积
            }

            // 更新对外提供的页面尺寸
            pageSizes = scaledPageSizes
            imageSize = IntSize(documentWidth, totalHeight.toInt())
            Logger.d("DjvuDecoder.caculateSize", "documentWidth=$documentWidth, totalHeight=$totalHeight, pageCount=${originalPageSizes.size}")
        }
    }

    /**
     * 获取原始页面尺寸
     */
    public fun getOriginalPageSize(index: Int): Size {
        return originalPageSizes[index]
    }

    override fun close() {
        fullPageCacheBitmap = null
        fullPageCacheIndex = -1
        fullPageCacheScale = 0f
        djvuLoader?.close()
        if (cachePage && aPageList.isNotEmpty()) {
            Logger.d("DjvuDecoder.close", "${aPageList.size}")
            try {
                APageSizeLoader.savePageSizeToFile(cropMode, documentInfo.path ?: documentInfo.uri ?: "", documentInfo.fileSize, aPageList)
            } catch (e: Exception) {
                Logger.d("DjvuDecoder.close", "保存缓存失败: ${e.message}")
            }
        }

        linksCache.clear()

        // 关闭文档时同步清理全局缓存与位图池，先清 ImageCache 再清 BitmapPool。
        ImageCache.clear()
        BitmapPool.getInstance().clear()
    }

    private fun prepareSizes(): List<Size> {
        val list = mutableListOf<Size>()

        if (djvuLoader == null || !djvuLoader!!.isOpened) {
            Logger.d("DjvuDecoder", "DjvuLoader not opened")
            return list
        }

        var totalHeight = 0
        Logger.d("App", "DjVu document has $pageCount pages")

        for (i in 0 until pageCount) {
            val pageInfo = djvuLoader!!.getPageInfo(i)
            if (pageInfo != null) {
                val width = pageInfo.width
                val height = pageInfo.height
                val size = Size(
                    width,
                    height,
                    i,
                    scale = 1.0f,
                    totalHeight,
                )
                totalHeight += size.height
                list.add(size)

                // 同时填充 aPageList
                val aPage = APage(i, width.toFloat(), height.toFloat(), 1f)
                aPageList.add(aPage)
            }
        }

        // 保存到缓存
        if (cachePage && aPageList.isNotEmpty()) {
            try {
                APageSizeLoader.savePageSizeToFile(cropMode, documentInfo.path ?: documentInfo.uri ?: "", documentInfo.fileSize, aPageList)
            } catch (e: Exception) {
                Logger.d("DjvuDecoder", "缓存页面尺寸失败: ${e.message}")
            }
        }

        Logger.d("DjvuDecoder.prepareSizes", "从文档加载了 ${list.size} 个页面尺寸")
        return list
    }

    private fun prepareOutlines(): List<Item> {
        if (djvuLoader == null || !djvuLoader!!.isOpened) {
            return emptyList()
        }

        try {
            val djvuOutlines = djvuLoader!!.getOutline()
            return convertDjvuOutlinesToItems(djvuOutlines)
        } catch (e: Exception) {
            Logger.d("Failed to load DjVu outlines", "${e.message}")
            return emptyList()
        }
    }

    /**
     * 获取页面上的链接
     * @param pageIndex 页面索引
     * @return 链接列表
     */
    public override fun getPageLinks(pageIndex: Int): List<Hyperlink> {
        if (linksCache.containsKey(pageIndex)) {
            return linksCache[pageIndex]!!
        }

        if (djvuLoader == null) {
            return emptyList()
        }

        return decodePageLinks(pageIndex)
    }

    private fun decodePageLinks(pageIndex: Int): List<Hyperlink> {
        if (linksCache.containsKey(pageIndex)) {
            return linksCache[pageIndex]!!
        }
        return try {
            val links = djvuLoader!!.getPageLinks(pageIndex)

            if (links == null) {
                linksCache[pageIndex] = emptyList()
                return emptyList()
            }

            val hyperlinks = mutableListOf<Hyperlink>()

            for (link in links) {
                val hyperlink = Hyperlink()
                hyperlink.bbox = Rect(
                    link.x.toFloat(),
                    link.y.toFloat(),
                    (link.x + link.width).toFloat(),
                    (link.y + link.height).toFloat()
                )

                if (link.page >= 0) {
                    // 页面链接
                    hyperlink.linkType = Hyperlink.LINKTYPE_PAGE
                    hyperlink.page = link.page
                    hyperlink.url = null
                } else if (link.url != null) {
                    // URL链接
                    hyperlink.linkType = Hyperlink.LINKTYPE_URL
                    hyperlink.url = link.url
                    hyperlink.page = -1
                } else {
                    // 无效链接，跳过
                    continue
                }

                hyperlinks.add(hyperlink)
            }

            linksCache[pageIndex] = hyperlinks
            //Logger.d("DjvuDecoder.decodePageLinks", "page=$pageIndex, links=${hyperlinks.size}")

            hyperlinks
        } catch (e: Exception) {
            Logger.d("获取页面链接失败", "$e")
            emptyList()
        }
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

    public override fun renderPageRegion(
        region: Rect,
        index: Int,
        scale: Float,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        val loader = djvuLoader
        if (loader == null || !loader.isOpened || index !in originalPageSizes.indices || scale <= 0f) {
            return emptyBitmap(outWidth, outHeight)
        }

        return try {
            val originalSize = originalPageSizes[index]
            val pageOutWidth = ceil(originalSize.width * scale).toInt()
            val pageOutHeight = ceil(originalSize.height * scale).toInt()

            // 页面被切成多个 tile 时，先渲染整页再裁剪，避免重复渲染
            if (pageOutWidth > outWidth + 1 || pageOutHeight > outHeight + 1) {
                val fullBitmap = getFullPageBitmap(index, scale, pageOutWidth, pageOutHeight)
                if (fullBitmap != null) {
                    // region 已是纹理像素，直接四舍五入取整，相邻 tile 边界完全一致
                    val left = round(region.left).toInt().coerceIn(0, fullBitmap.width)
                    val top = round(region.top).toInt().coerceIn(0, fullBitmap.height)
                    val right = round(region.right).toInt().coerceIn(left, fullBitmap.width)
                    val bottom = round(region.bottom).toInt().coerceIn(top, fullBitmap.height)

                    if (right > left && bottom > top) {
                        return Bitmap.createBitmap(
                            fullBitmap,
                            left,
                            top,
                            right - left,
                            bottom - top
                        )
                    }
                }
            }

            // jni 只接受整数源区域：多解一圈后把结果映射回请求的连续纹理区域，
            // 不能让相邻 tile 各自四舍五入源边界后直接绘制，否则高倍放大时接缝错位。
            val srcLeft = region.left / scale
            val srcTop = region.top / scale
            val srcRight = region.right / scale
            val srcBottom = region.bottom / scale
            if (srcRight <= srcLeft || srcBottom <= srcTop) {
                return emptyBitmap(outWidth, outHeight)
            }
            val margin = ceil(2f / scale).toInt().coerceAtLeast(1)
            val patchX = (floor(srcLeft).toInt() - margin).coerceIn(0, originalSize.width)
            val patchY = (floor(srcTop).toInt() - margin).coerceIn(0, originalSize.height)
            val patchRight = (ceil(srcRight).toInt() + margin).coerceIn(0, originalSize.width)
            val patchBottom = (ceil(srcBottom).toInt() + margin).coerceIn(0, originalSize.height)
            val pageWidth = patchRight - patchX
            val pageHeight = patchBottom - patchY
            if (pageWidth <= 0 || pageHeight <= 0) {
                return emptyBitmap(outWidth, outHeight)
            }

            val decoded = decodeDjvuRegionToBitmap(
                loader,
                index,
                patchX,
                patchY,
                pageWidth,
                pageHeight,
                scale,
                originalSize.width,
                originalSize.height
            ) ?: return emptyBitmap(outWidth, outHeight)

            val output = BitmapPool.getInstance().acquire(
                outWidth.coerceAtLeast(1),
                outHeight.coerceAtLeast(1),
                decoded.config ?: Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(output)
            val dstLeft = patchX * scale - region.left
            val dstTop = patchY * scale - region.top
            val dst = RectF(
                minOf(0f, dstLeft),
                minOf(0f, dstTop),
                maxOf(dstLeft + decoded.width, outWidth.toFloat()),
                maxOf(dstTop + decoded.height, outHeight.toFloat())
            )
            canvas.drawBitmap(decoded, null, dst, regionPaint)
            BitmapPool.getInstance().release(decoded)
            output
        } catch (e: Exception) {
            Logger.d("DjvuDecoder.renderPageRegion error", "${documentInfo.path ?: documentInfo.uri ?: ""}, $e")
            emptyBitmap(outWidth, outHeight)
        }
    }

    private fun getFullPageBitmap(
        index: Int,
        scale: Float,
        pageOutWidth: Int,
        pageOutHeight: Int
    ): Bitmap? {
        fullPageCacheBitmap?.let { bitmap ->
            if (fullPageCacheIndex == index && fullPageCacheScale == scale && !bitmap.isRecycled) {
                return bitmap
            }
        }

        val bytes = pageOutWidth.toLong() * pageOutHeight * 4
        if (bytes > maxFullPageCacheBytes) {
            fullPageCacheBitmap = null
            return null
        }

        val originalSize = originalPageSizes[index]
        val loader = djvuLoader ?: return null
        val bitmap = decodeDjvuRegionToBitmap(
            loader,
            index,
            0,
            0,
            originalSize.width,
            originalSize.height,
            scale,
            originalSize.width,
            originalSize.height
        ) ?: return null

        fullPageCacheIndex = index
        fullPageCacheScale = scale
        fullPageCacheBitmap = bitmap
        return bitmap
    }

    public override fun renderPageRegion(
        task: DecodeTask,
        totalScale: Float
    ): Bitmap {
        return renderPageRegion(
            task.pageSliceBounds,
            task.pageIndex,
            totalScale,
            IntSize.Zero,
            task.width,
            task.height
        )
    }

    override fun renderPage(
        aPage: APage,
        viewSize: IntSize,
        outWidth: Int,
        outHeight: Int,
        crop: Boolean
    ): Bitmap {
        try {
            val index = aPage.index
            val originalSize = originalPageSizes[index]

            if (aPage.cropBounds != null && crop) {
                // 有切边信息且启用切边
                val cropBounds = aPage.cropBounds!!
                val cropWidth = cropBounds.width().toFloat()
                val cropHeight = cropBounds.height().toFloat()

                val scaleX = outWidth.toFloat() / cropWidth
                val scaleY = outHeight.toFloat() / cropHeight
                val scale = minOf(scaleX, scaleY)

                Logger.d("DjvuDecoder.renderPage", "croped page=$index, $outWidth-$outHeight, 切边后尺寸=${(scale * cropWidth).toInt()}x${(scale * cropHeight).toInt()}, bounds=$cropBounds")

                val bitmap = decodeDjvuRegionToBitmap(
                    djvuLoader!!,
                    index,
                    cropBounds.left,
                    cropBounds.top,
                    cropWidth.toInt(),
                    cropHeight.toInt(),
                    scale,
                    originalSize.width,
                    originalSize.height
                )

                // 在解码缩略图时同时解析链接
                parseLinksIfNeeded(index, false, true)

                return bitmap ?: emptyBitmap(outWidth, outHeight)
            } else {
                // 没有切边信息或未启用切边
                val scaleX = outWidth.toFloat() / originalSize.width
                val scaleY = outHeight.toFloat() / originalSize.height
                val scale = minOf(scaleX, scaleY)

                Logger.d("DjvuDecoder.renderPage", "page=$index, 目标尺寸=$outWidth-$outHeight, 原始=${originalSize.width}x${originalSize.height}, 缩放=$scale")

                val bitmap = decodeDjvuRegionToBitmap(
                    djvuLoader!!,
                    index,
                    0,
                    0,
                    originalSize.width,
                    originalSize.height,
                    scale,
                    originalSize.width,
                    originalSize.height
                )

                val imageBitmap = bitmap ?: emptyBitmap(outWidth, outHeight)

                // 在解码缩略图时同时解析链接
                parseLinksIfNeeded(index, false, true)

                // 如果启用了切边功能但没有cropBounds，检测并设置
                if (crop && bitmap != null && cropMode == CropMode.AUTO) {
                    val cropBounds = SmartCropUtils.detectSmartCropBounds(imageBitmap)
                    // 将缩略图坐标转换为原始DjVu坐标
                    val ratio = originalSize.width.toFloat() / imageBitmap.width

                    val leftBound = (cropBounds.left * ratio)
                    val topBound = (cropBounds.top * ratio)
                    val rightBound = (cropBounds.right * ratio)
                    val bottomBound = (cropBounds.bottom * ratio)
                    val djvuCropBounds = Rect(
                        leftBound,
                        topBound,
                        rightBound,
                        bottomBound
                    )

                    Logger.d("DjvuDecoder.cropBounds", "$index, 原始尺寸=${originalSize.width}x${originalSize.height}, 切边区域=($cropBounds), 切边后尺寸=${djvuCropBounds}")

                    if (djvuCropBounds.width < 0 || djvuCropBounds.height < 0) {
                        aPage.autoCropBounds = android.graphics.Rect(
                            0,
                            0,
                            imageBitmap.width,
                            imageBitmap.height
                        )
                        return imageBitmap
                    }
                    aPage.autoCropBounds = android.graphics.Rect(
                        djvuCropBounds.left.toInt(),
                        djvuCropBounds.top.toInt(),
                        djvuCropBounds.right.toInt(),
                        djvuCropBounds.bottom.toInt()
                    )

                    // 真正对图片进行切边处理
                    val croppedBitmap = cropImageBitmap(index, imageBitmap, cropBounds)
                    BitmapPool.getInstance().release(bitmap)
                    return croppedBitmap
                }

                return imageBitmap
            }

        } catch (e: Exception) {
            Logger.d("DjvuDecoder.renderPage error", "$e")
            return emptyBitmap(outWidth, outHeight)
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

        Logger.d("DjvuDecoder.cropImageBitmap", "$index, 原始尺寸=${originalBitmap.width}x${originalBitmap.height}, 切边区域=($safeX,$safeY,$safeWidth,$safeHeight), 切边后尺寸=${croppedBitmap.width}x${croppedBitmap.height}")

        return croppedBitmap
    }

    override fun getStructuredText(index: Int): Any? {
        return djvuLoader
    }

    /**
     * 解析单个页面的文本内容（用于TTS快速启动）
     */
    public override fun decodeReflowSinglePage(pageIndex: Int): ReflowBean? {
        if (djvuLoader == null || !djvuLoader!!.isOpened) {
            return null
        }

        if (pageIndex < 0 || pageIndex >= originalPageSizes.size) {
            return null
        }

        return try {
            val text = djvuLoader!!.getPageText(pageIndex)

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
        if (djvuLoader == null || !djvuLoader!!.isOpened) {
            return emptyList()
        }

        val totalPages = originalPageSizes.size
        Logger.d("TTS", "开始解析所有页面，共${totalPages}页")
        val allTexts = mutableListOf<ReflowBean>()

        var addedPages = 0
        var skippedPages = 0

        for (currentPage in 0 until totalPages) {
            try {
                val text = djvuLoader!!.getPageText(currentPage)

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
     * 在文档中搜索文本
     */
    override fun search(query: String, caseSensitive: Boolean): List<com.archko.reader.pdf.component.SearchResult> {
        if (query.isBlank() || djvuLoader == null || !djvuLoader!!.isOpened) {
            return emptyList()
        }

        val results = mutableListOf<com.archko.reader.pdf.component.SearchResult>()
        
        try {
            for (pageIndex in 0 until pageCount) {
                // 使用DjvuLoader的searchText功能
                val searchResults = djvuLoader!!.searchText(pageIndex, query)
                
                if (searchResults != null && searchResults.isNotEmpty()) {
                    // 获取页面文本用于上下文
                    val pageText = djvuLoader!!.getPageText(pageIndex) ?: ""
                    
                    // 为每个匹配创建结果
                    searchResults.forEach { searchResult ->
                        // 提取上下文（匹配文本前后各30个字符）
                        val matchIndex = if (caseSensitive && pageText.isNotEmpty()) {
                            pageText.indexOf(query)
                        } else if (pageText.isNotEmpty()) {
                            pageText.lowercase().indexOf(query.lowercase())
                        } else {
                            -1
                        }
                        
                        val contextStart = (matchIndex - 30).coerceAtLeast(0)
                        val contextEnd = (matchIndex + query.length + 30).coerceAtMost(pageText.length)
                        val context = if (matchIndex >= 0 && pageText.isNotEmpty()) {
                            pageText.substring(contextStart, contextEnd).trim()
                        } else {
                            query
                        }
                        
                        // 转换搜索结果到MuPdfQuad
                        val x = searchResult.x.toFloat()
                        val y = searchResult.y.toFloat()
                        val width = searchResult.width.toFloat()
                        val height = searchResult.height.toFloat()
                        
                        val quad = com.archko.reader.pdf.entity.DocQuad(
                            ul = Offset(x, y),
                            ur = Offset(x + width, y),
                            ll = Offset(x, y + height),
                            lr = Offset(x + width, y + height)
                        )
                        
                        results.add(
                            com.archko.reader.pdf.component.SearchResult(
                                pageIndex = pageIndex,
                                text = query,
                                quads = listOf(quad),
                                context = context
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Logger.d("DjvuDecoder.search error", "${e.message}")
            e.printStackTrace()
        }
        
        println("DjvuDecoder.search: query='$query', found ${results.size} results")
        return results
    }
}