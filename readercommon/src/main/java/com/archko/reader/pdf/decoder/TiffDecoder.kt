package com.archko.reader.pdf.decoder
import com.archko.reader.pdf.util.Logger
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import cn.archko.pdf.core.cache.BitmapPool
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.ReflowBean
import com.archko.reader.image.TiffLoader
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
import kotlin.math.ceil
import kotlin.math.floor

/**
 * @author: archko 2025/8/9 :6:26
 */
public class TiffDecoder(
    public val documentInfo: DocumentInfo,
    private val contentResolver: ContentResolver? = null
) : ImageDecoder {

    public override var pageCount: Int = 1
    public override var cropMode: Int = CropMode.NONE

    // 私有变量存储原始页面尺寸
    public override var originalPageSizes: List<Size> = listOf()

    // 对外提供的缩放后页面尺寸
    public override var pageSizes: List<Size> = listOf()

    public override var outlineItems: List<Item>? = emptyList()

    public override var imageSize: IntSize = IntSize.Zero

    public var viewSize: IntSize = IntSize.Zero
    public override val aPageList: MutableList<APage>? = ArrayList()
    private var tiffLoader: TiffLoader? = null
    public override var cacheBean: ReflowCacheBean? = null
    private val regionPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    init {
        val docPath = documentInfo.path
        tiffLoader = TiffLoader()

        if (contentResolver != null && documentInfo.hasUri()) {
            try {
                val uri = Uri.parse(documentInfo.uri)
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val fd = pfd.detachFd()
                    tiffLoader!!.openTiffFd(fd)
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
            tiffLoader!!.openTiff(docPath)
        } else {
            throw IllegalArgumentException("文档信息不完整: 无路径和URI")
        }

        originalPageSizes = prepareSizes()

        cacheCoverIfNeeded()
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
        }
    }

    /**
     * 获取原始页面尺寸
     */
    public fun getOriginalPageSize(index: Int): Size {
        return originalPageSizes[index]
    }

    private fun prepareSizes(): List<Size> {
        val list = mutableListOf<Size>()

        val tiffInfo = tiffLoader!!.tiffInfo
        val width = tiffInfo!!.width
        val height = tiffInfo.height

        val size = Size(
            width,
            height,
            0,
            scale = 1.0f,
            0,
        )
        list.add(size)
        aPageList?.add(APage(0, width.toFloat(), height.toFloat(), 1f))
        return list
    }

    private fun createOutputBitmap(width: Int, height: Int): Bitmap {
        val info = tiffLoader?.tiffInfo
        val useRgb565 = info != null && info.bitsPerSample == 8 &&
                info.photometricInterpretation != 3 &&
                ((info.photometricInterpretation == 2 && info.samplesPerPixel <= 3) ||
                        ((info.photometricInterpretation == 0 || info.photometricInterpretation == 1) &&
                                info.samplesPerPixel == 1))
        val config = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        return BitmapPool.getInstance().acquire(width.coerceAtLeast(1), height.coerceAtLeast(1), config)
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

    private fun decodeRegionToImageBitmap(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        scale: Float,
        outWidth: Int,
        outHeight: Int
    ): Bitmap {
        val bitmap = createOutputBitmap(outWidth, outHeight)
        val success = tiffLoader!!.decodeRegionToBitmap(x, y, width, height, scale, bitmap)
        if (!success) {
            BitmapPool.getInstance().release(bitmap)
            return emptyBitmap(outWidth, outHeight)
        }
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
        return try {
            if (index < 0 || index >= originalPageSizes.size ||
                scale <= 0f || outWidth <= 0 || outHeight <= 0
            ) {
                return emptyBitmap(outWidth, outHeight)
            }
            val originalSize = originalPageSizes[index]
            val srcLeft = region.left / scale
            val srcTop = region.top / scale
            val srcRight = region.right / scale
            val srcBottom = region.bottom / scale
            if (srcRight <= srcLeft || srcBottom <= srcTop) {
                return emptyBitmap(outWidth, outHeight)
            }

            // jni 只接受整数源区域，先向四周多解一圈，再把解码结果重采样/裁回
            // 请求的连续纹理区域，避免相邻 tile 各自四舍五入到不同源像素后接不上。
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

            val decoded = decodeRegionToImageBitmap(
                patchX,
                patchY,
                pageWidth,
                pageHeight,
                scale,
                ceil(pageWidth * scale).toInt().coerceAtLeast(1),
                ceil(pageHeight * scale).toInt().coerceAtLeast(1)
            )
            val output = BitmapPool.getInstance().acquire(
                outWidth,
                outHeight,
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
            Logger.e("TiffDecoder", "renderPageRegion error: $documentInfo, $e", e)
            emptyBitmap(outWidth, outHeight)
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
        try {
            val originalSize = originalPageSizes[aPage.index]

            // 根据输出尺寸计算合适的缩放比例
            // 选择能够完全适应输出尺寸的缩放比例
            val scaleX = outWidth.toFloat() / originalSize.width
            val scaleY = outHeight.toFloat() / originalSize.height
            val scale = minOf(scaleX, scaleY)

            Logger.d("TiffDecoder.renderPage", "原始=${originalSize.width}x${originalSize.height}, 输出=${outWidth}x${outHeight}, 缩放=$scale (scaleX=$scaleX, scaleY=$scaleY)")

            return decodeRegionToImageBitmap(
                0,
                0,
                originalSize.width,
                originalSize.height,
                scale,
                ceil(originalSize.width * scale).toInt(),
                ceil(originalSize.height * scale).toInt()
            )
        } catch (e: Exception) {
            Logger.d("renderPage error", "$e")
            return emptyBitmap(outWidth, outHeight)
        }
    }

    override fun close() {
        tiffLoader?.close()

        // 关闭文档时同步清理全局缓存与位图池，先清 ImageCache 再清 BitmapPool。
        ImageCache.clear()
        BitmapPool.getInstance().clear()
    }

    private fun cacheCoverIfNeeded() {
        val path = documentInfo.path ?: documentInfo.uri ?: return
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
            val bitmap = decodeRegionToImageBitmap(
                0,
                0,
                originalSize.width,
                originalSize.height,
                scale,
                outWidth,
                outHeight
            )
            CustomImageFetcher.cacheBitmap(bitmap, path)
            BitmapPool.getInstance().release(bitmap)
        } catch (e: Exception) {
            Logger.d("TiffDecoder", "缓存封面失败: ${e.message}")
        }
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