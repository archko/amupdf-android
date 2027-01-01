package com.archko.reader.pdf.decoder
import com.archko.reader.pdf.util.Logger
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.core.cache.BitmapPool
import com.archko.reader.pdf.cache.CustomImageFetcher
import com.archko.reader.pdf.cache.ImageCache
import com.archko.reader.pdf.component.DecodeTask
import com.archko.reader.pdf.component.IntSize
import com.archko.reader.pdf.component.Rect
import com.archko.reader.pdf.component.Size
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.DocumentInfo
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.entity.Item
import com.archko.reader.pdf.entity.ReflowCacheBean
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Collections
import java.util.LinkedHashMap
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 图片文件解码器，支持多个图片文件
 * @author: archko 2025/1/20
 */
public class ImagesDecoder(
    private val documents: List<DocumentInfo>,
    private val contentResolver: ContentResolver? = null,
    private val coverPath: String? = null
) : ImageDecoder {

    public override var pageCount: Int = documents.size
    public override var cropMode: Int = CropMode.NONE

    // 私有变量存储原始页面尺寸
    public override var originalPageSizes: List<Size> = listOf()

    // 对外提供的缩放后页面尺寸
    public override var pageSizes: List<Size> = listOf()

    public override var outlineItems: List<Item>? = emptyList()

    public override var imageSize: IntSize = IntSize.Zero

    public var viewSize: IntSize = IntSize.Zero
    public override val aPageList: MutableList<APage> = ArrayList()

    // 缓存BitmapRegionDecoder，避免重复创建，按访问顺序淘汰
    private val maxRegionDecoders = 5
    private val regionDecoders = Collections.synchronizedMap(
        object : LinkedHashMap<Int, BitmapRegionDecoder>(maxRegionDecoders, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Int, BitmapRegionDecoder>
            ): Boolean {
                if (size > maxRegionDecoders) {
                    try {
                        eldest.value.recycle()
                    } catch (e: Exception) {
                        Logger.d("Error closing BitmapRegionDecoder", "$e")
                    }
                    return true
                }
                return false
            }
        }
    )
    public override var cacheBean: ReflowCacheBean? = null

    private val regionPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    init {
        if (documents.isEmpty()) {
            throw IllegalArgumentException("图片文件列表不能为空")
        }

        // 检查所有文件（仅路径模式下）
        if (contentResolver == null) {
            documents.forEach { doc ->
                val path = doc.path
                if (path != null) {
                    val file = File(path)
                    if (!file.exists()) {
                        throw IllegalArgumentException("图片文件不存在: $path")
                    }
                    if (!file.canRead()) {
                        throw SecurityException("无法读取图片文件: $path")
                    }
                }
            }
        }

        // 初始化原始页面尺寸
        originalPageSizes = prepareSizes()
        cacheCoverIfNeeded()
    }

    private fun cacheCoverIfNeeded() {
        val path = coverPath?.takeIf { it.isNotEmpty() }
            ?: documents.firstOrNull()?.path
            ?: documents.firstOrNull()?.uri
            ?: return
        if (originalPageSizes.isEmpty() || CustomImageFetcher.hasCache(path)) {
            return
        }
        try {
            val originalSize = originalPageSizes[0]
            if (originalSize.width <= 0 || originalSize.height <= 0) {
                return
            }
            val scale = maxOf(160f / originalSize.width, 200f / originalSize.height)
            val outWidth = ceil(originalSize.width * scale).toInt().coerceAtLeast(1)
            val outHeight = ceil(originalSize.height * scale).toInt().coerceAtLeast(1)
            val options = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(
                    originalSize.width,
                    originalSize.height,
                    outWidth,
                    outHeight
                )
            }
            val decoded = decodeImage(0, options) ?: return
            val cover = if (decoded.width == outWidth && decoded.height == outHeight) {
                decoded
            } else {
                val scaled = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(scaled)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(
                    decoded,
                    null,
                    android.graphics.Rect(0, 0, outWidth, outHeight),
                    paint
                )
                decoded.recycle()
                scaled
            }
            CustomImageFetcher.cacheBitmap(cover, path)
        } catch (e: Exception) {
            Logger.d("ImagesDecoder", "缓存封面失败: ${e.message}")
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

    override fun getPageLinks(pageIndex: Int): List<Hyperlink> {
        return emptyList()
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
            }

            // 更新对外提供的页面尺寸
            pageSizes = scaledPageSizes
            imageSize = IntSize(documentWidth, totalHeight)
        }
    }

    /**
     * 获取原始页面尺寸
     */
    public fun getOriginalPageSize(index: Int): Size {
        return originalPageSizes[index]
    }

    private fun getImageBounds(index: Int): Pair<Int, Int> {
        val doc = documents[index]
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        if (contentResolver != null && doc.hasUri()) {
            try {
                val uri = Uri.parse(doc.uri)
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    BitmapFactory.decodeStream(inputStream, null, options)
                }
            } catch (e: Exception) {
                Logger.d("Failed to decode bounds for ${doc.uri}", "$e")
            }
        } else if (doc.path != null) {
            BitmapFactory.decodeFile(doc.path, options)
        }
        return Pair(options.outWidth, options.outHeight)
    }

    private fun prepareSizes(): List<Size> {
        val list = mutableListOf<Size>()
        var totalHeight = 0

        for (i in documents.indices) {
            val (width, height) = getImageBounds(i)
            val size = Size(
                width,
                height,
                i,
                scale = 1.0f,
                totalHeight,
            )
            totalHeight += size.height
            list.add(size)
            aPageList.add(APage(i, width.toFloat(), height.toFloat(), 1f))
        }
        return list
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
        if (index < 0 || index >= documents.size || scale <= 0f || outWidth <= 0 || outHeight <= 0) {
            return emptyBitmap(outWidth, outHeight)
        }

        return try {
            // 部分区域：使用BitmapRegionDecoder
            val regionDecoder = getRegionDecoder(index)
            if (regionDecoder != null) {
                val originalSize = originalPageSizes[index]
                // region 是纹理像素坐标，连续内容范围是 region / scale。
                // 不能把区域四舍五入到整数源像素后直接返回：相邻 tile 的源像素
                // 取整误差会被放大到屏幕像素上，放大倍数高时就是一圈可见的接缝/错切。
                val srcLeft = region.left / scale
                val srcTop = region.top / scale
                val srcRight = region.right / scale
                val srcBottom = region.bottom / scale
                val spanX = srcRight - srcLeft
                val spanY = srcBottom - srcTop
                if (spanX <= 0f || spanY <= 0f) {
                    return emptyBitmap(outWidth, outHeight)
                }

                // 多解码一圈源像素作为双线性采样的边缘余量，并保证重采样后的输出
                // 始终完整覆盖请求的连续区域。
                val margin = ceil(1f / scale).toInt().coerceAtLeast(1)
                val decodeLeft = (floor(srcLeft).toInt() - margin).coerceIn(0, originalSize.width)
                val decodeTop = (floor(srcTop).toInt() - margin).coerceIn(0, originalSize.height)
                val decodeRight = (ceil(srcRight).toInt() + margin).coerceIn(0, originalSize.width)
                val decodeBottom = (ceil(srcBottom).toInt() + margin).coerceIn(0, originalSize.height)
                val sourceRect = android.graphics.Rect(decodeLeft, decodeTop, decodeRight, decodeBottom)

                if (sourceRect.width() > 0 && sourceRect.height() > 0) {
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = calculateInSampleSizeForRegion(sourceRect, outWidth, outHeight)
                    }

                    val regionBitmap = regionDecoder.decodeRegion(sourceRect, options)
                    if (regionBitmap == null) {
                        emptyBitmap(outWidth, outHeight)
                    } else {
                        // 输出分辨率不超过纹理分辨率，放大时保持源图原生分辨率，
                        // 同时让位图严格代表 [srcLeft, srcRight] x [srcTop, srcBottom]。
                        val renderWidth = minOf(
                            outWidth,
                            ceil(spanX).toInt().coerceAtLeast(1)
                        ).coerceAtLeast(1)
                        val renderHeight = minOf(
                            outHeight,
                            ceil(spanY).toInt().coerceAtLeast(1)
                        ).coerceAtLeast(1)
                        val output = Bitmap.createBitmap(
                            renderWidth,
                            renderHeight,
                            regionBitmap.config ?: Bitmap.Config.ARGB_8888
                        )
                        val canvas = Canvas(output)
                        val dst = RectF(
                            minOf(
                                0f,
                                (decodeLeft - srcLeft) / spanX * renderWidth
                            ),
                            minOf(
                                0f,
                                (decodeTop - srcTop) / spanY * renderHeight
                            ),
                            maxOf(
                                (decodeRight - srcLeft) / spanX * renderWidth,
                                renderWidth.toFloat()
                            ),
                            maxOf(
                                (decodeBottom - srcTop) / spanY * renderHeight,
                                renderHeight.toFloat()
                            )
                        )
                        canvas.drawBitmap(regionBitmap, null, dst, regionPaint)
                        regionBitmap.recycle()
                        output
                    }
                } else {
                    emptyBitmap(outWidth, outHeight)
                }
            } else {
                emptyBitmap(outWidth, outHeight)
            }
        } catch (e: Exception) {
            Logger.d("renderPageRegion error for index $index", "$e")
            throw RuntimeException("renderPageRegion failed, index:$index", e)
        }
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
        val originalSize = originalPageSizes[aPage.index]
        val scale = if (aPage.width > 0) {
            outWidth.toFloat() / aPage.getWidth(crop)
        } else {
            1f
        }

        val targetWidth = (originalSize.width * scale).toInt()
        val targetHeight = (originalSize.height * scale).toInt()

        // 关键更改：计算 Sampling 时结合图片的原始尺寸与 View 请求的 targetWidth/targetHeight
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(originalSize.width, originalSize.height, targetWidth, targetHeight)
        }

        Logger.d("ImagesDecoder.renderPage", "原始=${originalSize.width}x${originalSize.height}, 输出=${outWidth}x${outHeight}, 目标=$targetWidth-$targetHeight, inSampleSize=${options.inSampleSize}")

        val bitmap = decodeImage(aPage.index, options)
        if (bitmap != null) {
            return bitmap
        } else {
            return emptyBitmap(targetWidth, targetHeight)
        }
    }

    /**
     * 获取或创建BitmapRegionDecoder，按访问顺序淘汰，最多缓存5个
     */
    @Suppress("DEPRECATION")
    private fun createRegionDecoder(inputStream: InputStream): BitmapRegionDecoder? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(inputStream)
        } else {
            BitmapRegionDecoder.newInstance(inputStream, false)
        }
    }

    private fun getRegionDecoder(index: Int): BitmapRegionDecoder? {
        if (index >= documents.size) return null

        return regionDecoders.getOrPut(index) {
            try {
                val doc = documents[index]
                if (contentResolver != null && doc.hasUri()) {
                    val uri = Uri.parse(doc.uri)
                    val pfd = contentResolver.openFileDescriptor(uri, "r")
                    if (pfd != null) {
                        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { inputStream ->
                            createRegionDecoder(inputStream)
                        }
                    } else {
                        null
                    }
                } else if (doc.path != null) {
                    FileInputStream(File(doc.path)).use { inputStream ->
                        createRegionDecoder(inputStream)
                    }
                } else {
                    null
                }
            } catch (e: Exception) {
                Logger.d("Failed to create BitmapRegionDecoder for index $index", "$e")
                null
            } ?: throw RuntimeException("Cannot create BitmapRegionDecoder")
        }
    }

    private fun decodeImage(index: Int, options: BitmapFactory.Options): Bitmap? {
        val doc = documents[index]
        return if (contentResolver != null && doc.hasUri()) {
            try {
                val uri = Uri.parse(doc.uri)
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    BitmapFactory.decodeStream(inputStream, null, options)
                }
            } catch (e: Exception) {
                Logger.d("Failed to decode image from URI ${doc.uri}", "$e")
                null
            }
        } else if (doc.path != null) {
            BitmapFactory.decodeFile(doc.path, options)
        } else {
            null
        }
    }

    /**
     * 计算采样大小以优化内存使用
     */
    private fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        var inSampleSize = 1
        if (reqHeight <= 0 || reqWidth <= 0 || srcWidth <= 0 || srcHeight <= 0) return inSampleSize

        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfHeight = srcHeight / 2
            val halfWidth = srcWidth / 2

            // 选择能保证采样后的尺寸仍然大于等于目标尺寸的最大的 2 的幂次方
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /**
     * 为区域解码计算采样大小
     */
    private fun calculateInSampleSizeForRegion(
        region: android.graphics.Rect,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val regionWidth = region.width()
        val regionHeight = region.height()
        var inSampleSize = 1

        if (reqHeight <= 0 || reqWidth <= 0 || regionWidth <= 0 || regionHeight <= 0) return inSampleSize

        if (regionHeight > reqHeight || regionWidth > reqWidth) {
            val halfHeight = regionHeight / 2
            val halfWidth = regionWidth / 2

            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }

        return inSampleSize
    }

    override fun close() {
        // 关闭所有region decoders
        regionDecoders.values.forEach { decoder ->
            try {
                decoder.recycle()
            } catch (e: Exception) {
                Logger.d("Error closing BitmapRegionDecoder", "$e")
            }
        }
        regionDecoders.clear()

        // 关闭文档时同步清理全局缓存与位图池，先清 ImageCache 再清 BitmapPool。
        ImageCache.clear()
        BitmapPool.getInstance().clear()
    }

    override fun getStructuredText(index: Int): Any? {
        return null
    }

    override fun decodeReflowSinglePage(pageIndex: Int): ReflowBean? {
        return null
    }

    override fun decodeReflowAllPages(): List<ReflowBean> {
        return emptyList()
    }
}