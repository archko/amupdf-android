package com.archko.reader.pdf.component

import android.graphics.Bitmap
import cn.archko.pdf.core.cache.BitmapPool
import cn.archko.pdf.core.utils.SmartCropUtils
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.util.Logger

/**
 * 将现有的ImageDecoder适配到新的Decoder接口
 * @author: archko 2025/1/10
 */
class DecoderAdapter(
    private val imageDecoder: ImageDecoder,
    private val viewSize: IntSize,
    private val isAutoCropEnabled: () -> Boolean
) : Decoder {

    companion object {

        /**
         * 计算缩略图尺寸：根据宽高比选择基准边
         */
        fun calculateThumbnailSize(
            pageWidth: Int,
            pageHeight: Int,
            baseSize: Int = 360
        ): Pair<Int, Int> {
            var size = baseSize
            if (pageWidth > 100_000 || pageHeight > 100_000) {
                size = 60
            } else if (pageWidth > 30_000 || pageHeight > 30_000) {
                size = 80
            } else if (pageWidth > 20_000 || pageHeight > 20_000) {
                size = 120
            } else if (pageWidth > 10_000 || pageHeight > 10_000) {
                size = 180
            }
            val aspectRatio = pageWidth.toFloat() / pageHeight.toFloat()
            return when {
                aspectRatio <= 0.5f -> {
                    val width = size
                    val height = (size / aspectRatio).toInt()
                    Pair(width, height)
                }

                aspectRatio >= 2.0f -> {
                    val height = size
                    val width = (size * aspectRatio).toInt()
                    Pair(width, height)
                }

                else -> {
                    val width = size
                    val height = (size / aspectRatio).toInt()
                    Pair(width, height)
                }
            }
        }
    }

    override suspend fun decodePage(task: DecodeTask): Bitmap? {
        return try {
            val aPage = task.aPage
            val (thumbWidth, thumbHeight) = calculateThumbnailSize(aPage.width.toInt(), aPage.height.toInt())

            synchronized(imageDecoder) {
                imageDecoder.renderPage(
                    aPage = aPage,
                    viewSize = viewSize,
                    outWidth = thumbWidth,
                    outHeight = thumbHeight,
                    crop = task.crop
                )
            }
        } catch (e: Exception) {
            Logger.d("PdfDecoderAdapter.decodePage error", "${e.message}")
            null
        }
    }

    override suspend fun decodeNode(task: DecodeTask): Bitmap? {
        return try {
            synchronized(imageDecoder) {
                imageDecoder.renderPageRegion(
                    task.pageSliceBounds,
                    task.pageIndex,
                    task.zoom,
                    IntSize.Zero,
                    task.width,
                    task.height
                )
            }
        } catch (e: Exception) {
            Logger.d("PdfDecoderAdapter.decodeNode error", "${e.message}")
            null
        }
    }

    override suspend fun processCrop(task: DecodeTask): CropResult? {
        return try {
            val aPage = task.aPage

            if (!isAutoCropEnabled()) {
                return CropResult(task.pageIndex, aPage.autoCropBounds?.toComponentRect())
            }

            if (aPage.autoCropBounds != null) {
                return CropResult(task.pageIndex, aPage.autoCropBounds?.toComponentRect())
            }

            val thumbWidth = 300
            val ratio: Float = 1f * aPage.width / thumbWidth
            val thumbHeight = (aPage.height / ratio).toInt()

            val thumbBitmap = synchronized(imageDecoder) {
                imageDecoder.renderPage(
                    aPage = aPage,
                    viewSize = viewSize,
                    outWidth = thumbWidth,
                    outHeight = thumbHeight,
                    crop = false
                )
            }

            val cropBounds = SmartCropUtils.detectSmartCropBounds(thumbBitmap)
            BitmapPool.getInstance().release(thumbBitmap)

            val finalCropBounds = Rect(
                left = cropBounds.left * ratio,
                top = cropBounds.top * ratio,
                right = cropBounds.right * ratio,
                bottom = cropBounds.bottom * ratio
            )

            aPage.autoCropBounds = android.graphics.Rect(
                finalCropBounds.left.toInt(),
                finalCropBounds.top.toInt(),
                finalCropBounds.right.toInt(),
                finalCropBounds.bottom.toInt()
            )
            Logger.d("PdfDecoderAdapter.processCrop", "page=${task.pageIndex}, cropBounds=$finalCropBounds")

            CropResult(task.pageIndex, finalCropBounds)
        } catch (e: Exception) {
            Logger.d("PdfDecoderAdapter.processCrop error", "${e.message}")
            CropResult(task.pageIndex, null)
        }
    }

    override fun generateCropTasks(): List<DecodeTask> {
        val tasks = mutableListOf<DecodeTask>()

        if (!isAutoCropEnabled()) {
            return tasks
        }

        imageDecoder.aPageList?.forEachIndexed { index, aPage ->
            if (aPage.autoCropBounds == null) {
                val task = DecodeTask(
                    type = TaskType.CROP,
                    pageIndex = index,
                    key = "crop-$index",
                    aPage = aPage,
                    zoom = 1f,
                    pageSliceBounds = Rect(0f, 0f, 1f, 1f),
                    width = 1,
                    height = 1,
                    crop = true
                )
                tasks.add(task)
            }
        }

        Logger.d("PdfDecoderAdapter.generateCropTasks", "generated ${tasks.size} crop tasks")
        return tasks
    }
}

internal fun android.graphics.Rect.toComponentRect(): Rect {
    return Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
}
