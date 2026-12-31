package com.archko.reader.pdf.component

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import cn.archko.pdf.core.cache.BitmapPool
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import com.archko.reader.pdf.cache.BitmapState
import com.archko.reader.pdf.cache.ImageCache
import com.archko.reader.pdf.entity.Hyperlink
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round

/**
 * 页面：
 *
 * 1. thumbnail 在当前 LOD tile 未全部就绪时作为页面底图
 * 2. 当前 LOD tile 覆盖 thumbnail
 * 3. 只有发生 LOD 切换时，旧 LOD tile 才进入 fallback
 * 4. 普通平移只增加/删除当前 LOD 的可见 tile，不产生 fallback
 *
 * thumbnail 与 fallback 都只用于过渡，当前 LOD 全部就绪后不再绘制。
 */
public class Page internal constructor(
    private val pageViewState: PageViewState,
    internal var aPage: APage,
    internal var geometry: PageGeometry,
    initialRect: Rect
) {
    public var baseRect: Rect = initialRect
        internal set

    public val index: Int get() = aPage.index
    public val width: Float get() = baseRect.width
    public val height: Float get() = baseRect.height
    public val bounds: Rect get() = baseRect
    public val xOffset: Float get() = baseRect.left
    public val yOffset: Float get() = baseRect.top

    // =========================================================
    // LOD
    // =========================================================
    private var currentLevel: Int = Int.MIN_VALUE

    /**
     * 当前页面所有已经创建的 tile。
     *
     * key = tileKey(level,row,col)
     */
    private val tileNodes = HashMap<Long, PageNode>()

    /**
     * 当前 viewport 真正需要绘制的 tile。
     */
    private var visibleTiles: List<PageNode> = emptyList()

    /**
     * 只有 LOD 切换时才存在。
     *
     * 例如：
     *
     * level 3 -> level 5
     * level 3 的已解码 tile 保留在这里，
     * 等 level 5 的 tile 完成后再释放。
     */
    private var fallbackTiles: List<PageNode> = emptyList()

    // =========================================================
    // 当前可见 tile 范围缓存
    // =========================================================
    private var lastColStart: Int = -1
    private var lastColEnd: Int = -1
    private var lastRowStart: Int = -1
    private var lastRowEnd: Int = -1

    // =========================================================
    // Thumbnail
    // =========================================================

    /**
     * 当前 LOD 未全部就绪时的页面底图。
     */
    private var thumbBitmap: BitmapState? = null
    private val thumbLoading: AtomicBoolean = AtomicBoolean(false)
    private var thumbKey: String? = null

    // =========================================================
    // Crop
    // =========================================================
    internal var cropProbed: Boolean =
        !pageViewState.isCropEnabled() ||
            pageViewState.cropMode != CropMode.AUTO ||
            aPage.autoCropBounds != null

    internal val isCropPending: Boolean
        get() = pageViewState.isCropEnabled() && !cropProbed

    // =========================================================
    // Links
    // =========================================================
    public var links: List<Hyperlink> = emptyList()
    private var linksLoaded = false

    // =========================================================
    // Text selection
    // =========================================================
    private var structuredText: StructuredText? = null
    private var textLoaded = false
    public var currentSelection: TextSelection? = null
    private var isSelecting = false
    private var selectionStartPoint: Offset? = null

    // =========================================================
    // Layout
    // =========================================================
    internal fun updateLayout(rect: Rect) {
        baseRect = rect
        resetVisibleRange()
    }

    private fun resetVisibleRange() {
        lastColStart = -1
        lastColEnd = -1
        lastRowStart = -1
        lastRowEnd = -1
    }

    // =========================================================
    // Geometry
    // =========================================================
    internal fun updateGeometry(newGeometry: PageGeometry, keepThumbnail: Boolean = false) {
        if (newGeometry == geometry) {
            return
        }

        releaseAllContent(releaseThumb = !keepThumbnail)
        geometry = newGeometry
        currentSelection = null
    }

    /**
     * 切边开关变化。
     * 没有切边数据时需要重新探测。
     */
    internal fun prepareForCropChange(mode: Int) {
        if (mode == CropMode.AUTO && aPage.autoCropBounds == null) {
            cropProbed = false
            releaseAllContent(releaseThumb = true)
        } else {
            cropProbed = true
        }
    }

    // =========================================================
    // Tile geometry
    // =========================================================
    private fun colsAt(zoom: Float): Int {
        val displayWidth = baseRect.width * tileZoom(zoom)
        return ceil(displayWidth / TILE_MAX_PX).toInt().coerceAtLeast(1)
    }

    private fun rowsAt(zoom: Float): Int {
        val displayHeight = baseRect.height * tileZoom(zoom)
        return ceil(displayHeight / TILE_MAX_PX).toInt().coerceAtLeast(1)
    }

    private fun zoomBucket(zoom: Float): Int {
        if (zoom <= 0f) {
            return 0
        }
        return round(log2(zoom.toDouble()) * ZOOM_BUCKET_STEPS_PER_OCTAVE).toInt()
    }

    /**
     * 同一 zoomBucket 内 tile 会被复用,按该档位上界解码,
     * 保证档位内放大时 tile 不会被拉伸发虚。
     */
    private fun tileZoom(zoom: Float): Float {
        val upperZoom = 2.0.pow(
            (zoomBucket(zoom) + 0.5) / ZOOM_BUCKET_STEPS_PER_OCTAVE
        ).toFloat()
        return maxOf(zoom, upperZoom)
    }

    /**
     * level 打包 zoomBucket / cols / rows：
     * 三者任一变化都会触发新的 LOD，缓存 key 也随之一致。
     */
    private fun packLevel(bucket: Int, cols: Int, rows: Int): Int {
        val b = (bucket + 64).coerceIn(0, 254)
        return (b shl 16) or
            (cols.coerceIn(1, 0xFF) shl 8) or
            rows.coerceIn(1, 0xFF)
    }

    private fun colsOf(level: Int): Int = (level ushr 8) and 0xFF

    private fun rowsOf(level: Int): Int = level and 0xFF

    internal fun levelFor(zoom: Float): Int {
        val safeZoom = if (zoom > 0f) zoom else 1f
        return packLevel(zoomBucket(safeZoom), colsAt(safeZoom), rowsAt(safeZoom))
    }

    /**
     * tile 渲染缩放按当前 zoom 所在档位的上界计算（屏幕像素 / 内容单位），
     * 保证档位内缩放时 tile 分辨率不低于显示分辨率。
     */
    private fun renderScale(zoom: Float): Float {
        val vertical = pageViewState.orientation == Vertical || pageViewState.columnCount > 1
        val baseMain = if (vertical) baseRect.width else baseRect.height
        val contentMain = if (vertical) geometry.width else geometry.height

        if (baseMain <= 0f || contentMain <= 0f || zoom <= 0f) {
            return 1f
        }

        return baseMain * tileZoom(zoom) / contentMain
    }

    // =========================================================
    // Visible tiles
    // =========================================================

    /**
     * 更新当前页面可见 tile。
     *
     * 普通平移：
     *      level 不变
     *      ↓
     *      只计算新的 row/col
     *      ↓
     *      不产生 fallback
     *      不释放当前 LOD
     *
     * 缩放：
     *      level 改变
     *      ↓
     *      当前已解码 tile -> fallback
     *      ↓
     *      创建新的 LOD
     */
    internal fun updateVisibleTiles(visibleDoc: Rect, zoom: Float, request: Boolean): Boolean {
        // -----------------------------------------------------
        // Crop 尚未完成
        // -----------------------------------------------------
        if (isCropPending) {
            val hadTiles = visibleTiles.isNotEmpty()

            if (hadTiles) {
                releaseAllContent(releaseThumb = false)
            }

            return hadTiles
        }

        // -----------------------------------------------------
        // 页面不在 viewport
        // -----------------------------------------------------
        if (baseRect.width <= 0f ||
            baseRect.height <= 0f ||
            visibleDoc.left >= baseRect.right ||
            visibleDoc.right <= baseRect.left ||
            visibleDoc.top >= baseRect.bottom ||
            visibleDoc.bottom <= baseRect.top
        ) {
            val hadTiles = visibleTiles.isNotEmpty()
            clearVisibleTiles()
            return hadTiles
        }

        val previousVisible = visibleTiles

        // =====================================================
        // 1. 判断 LOD
        // =====================================================

        /*
         * request == false：
         * 普通拖动过程中不要因为每一帧 zoom 浮点变化就重新计算 LOD。
         * request == true：
         * 才允许根据 zoom 检查是否需要切换 LOD。
         */
        val level = if (request || currentLevel == Int.MIN_VALUE) {
            levelFor(zoom)
        } else {
            currentLevel
        }

        val levelChanged = level != currentLevel

        // =====================================================
        // 2. LOD 改变
        // =====================================================
        if (levelChanged) {
            /*
             * 只有这里产生 fallback。
             */
            releaseFallbackTiles()

            val retained = ArrayList<PageNode>(tileNodes.size)

            /*
             * 当前所有已经成功解码的 tile 都可以成为旧 LOD fallback。
             *
             * 未解码的 node 没必要留下。
             */
            for (node in tileNodes.values) {
                val bitmap = node.bitmap

                if (bitmap != null && !bitmap.isRecycled() && !node.removed.get()) {
                    retained.add(node)
                } else {
                    node.release()
                }
            }
            fallbackTiles = retained

            /*
             * 新 LOD 使用新的 tileNodes。
             *
             * 旧 node 仍然被 fallbackTiles 持有，
             * 所以不会被释放。
             */
            tileNodes.clear()
            visibleTiles = emptyList()
            currentLevel = level
            resetVisibleRange()
        }

        // =====================================================
        // 3. 当前 LOD 的 tile 范围
        // =====================================================
        val cols = colsOf(level)
        val rows = rowsOf(level)

        val localLeft = ((visibleDoc.left - baseRect.left) / baseRect.width).coerceIn(0f, 1f)
        val localRight = ((visibleDoc.right - baseRect.left) / baseRect.width).coerceIn(0f, 1f)
        val localTop = ((visibleDoc.top - baseRect.top) / baseRect.height).coerceIn(0f, 1f)
        val localBottom = ((visibleDoc.bottom - baseRect.top) / baseRect.height).coerceIn(0f, 1f)

        val colStart = floor(localLeft * cols).toInt().coerceIn(0, cols - 1)
        val colEnd = (ceil(localRight * cols).toInt() - 1).coerceIn(0, cols - 1)
        val rowStart = floor(localTop * rows).toInt().coerceIn(0, rows - 1)
        val rowEnd = (ceil(localBottom * rows).toInt() - 1).coerceIn(0, rows - 1)

        // =====================================================
        // 4. 最重要的平移优化
        // =====================================================

        /*
         * 如果 viewport 只是移动，
         * 但仍然处于完全相同的 tile row/col 范围：
         *
         *      不创建 node
         *      不重建 visibleTiles
         *      不重新计算 geometry
         *
         * 唯一需要做的就是检查：
         *
         *      是否有 bitmap 被回收
         *
         * 如果没有，直接 return。
         *
         * 这是纯平移路径最重要的优化。
         */
        if (colStart == lastColStart &&
            colEnd == lastColEnd &&
            rowStart == lastRowStart &&
            rowEnd == lastRowEnd
        ) {
            /*
             * requestPendingDecodes() 本身只处理：
             * bitmap == null
             * 且状态允许重新提交的 node。
             * 不会重新创建 tile。
             */
            return if (request) {
                requestPendingDecodes(visibleTiles)
            } else {
                false
            }
        }

        // =====================================================
        // 5. viewport 跨越了新的 tile
        // =====================================================
        lastColStart = colStart
        lastColEnd = colEnd
        lastRowStart = rowStart
        lastRowEnd = rowEnd

        val scale = renderScale(zoom)
        val nodes = ArrayList<PageNode>((colEnd - colStart + 1) * (rowEnd - rowStart + 1))

        // =====================================================
        // 6. 创建 / 复用 tile
        // =====================================================
        for (row in rowStart..rowEnd) {
            var col = colStart
            while (col <= colEnd) {
                val key = tileKey(level, row, col)
                val existing = findNode(key)
                val node = existing ?: createNode(
                    key,
                    level,
                    row,
                    col,
                    Rect(
                        col.toFloat() / cols,
                        row.toFloat() / rows,
                        (col + 1).toFloat() / cols,
                        (row + 1).toFloat() / rows
                    ),
                    scale
                )?.also { tileNodes[it.key] = it }

                if (node != null) {
                    nodes.add(node)
                }
                col++
            }
        }

        // =====================================================
        // 7. 清理离屏 tile
        // =====================================================
        var retainedOffscreen = tileNodes.size - nodes.size
        val iterator = tileNodes.values.iterator()

        while (iterator.hasNext()) {
            val node = iterator.next()
            val inRange = node.level == level &&
                node.row >= rowStart && node.row <= rowEnd &&
                node.col >= colStart && node.col <= colEnd

            if (!inRange && (node.bitmap == null || retainedOffscreen > MAX_RETAINED_TILES)) {
                node.release()
                iterator.remove()
                retainedOffscreen--
            }
        }

        visibleTiles = nodes

        // =====================================================
        // 8. 判断可见 tile 集合是否真的改变
        // =====================================================
        var changed = levelChanged || previousVisible.size != nodes.size

        if (!changed) {
            for (i in nodes.indices) {
                if (previousVisible[i] !== nodes[i]) {
                    changed = true
                    break
                }
            }
        }

        // =====================================================
        // 9. 请求 bitmap
        // =====================================================
        if (request && requestPendingDecodes(nodes)) {
            changed = true
        }

        // =====================================================
        // 10. 当前 LOD 全部 READY
        // =====================================================

        // 这里允许释放 fallback。
        if (fallbackTiles.isNotEmpty() && nodes.isNotEmpty() &&
            nodes.all {
                val bitmap = it.bitmap
                bitmap != null && !bitmap.isRecycled()
            }
        ) {
            releaseFallbackTiles()
        }

        return changed
    }

    // =========================================================
    // Decode request
    // =========================================================

    /**
     * 检查当前可见 tile。
     * 已经：
     *      READY
     *      QUEUED
     *      RUNNING
     * 都不能重复提交。
     */
    private fun requestPendingDecodes(nodes: List<PageNode>): Boolean {
        var changed = false
        val now = System.currentTimeMillis()

        for (node in nodes) {
            if (node.removed.get()) {
                continue
            }

            // -------------------------------------------------
            // Bitmap 已经正常存在
            // -------------------------------------------------
            val current = node.bitmap

            if (current != null && !current.isRecycled()) {
                if (node.decodeStatus.get() != DecodeStatus.READY) {
                    node.decodeStatus.set(DecodeStatus.READY)
                }
                continue
            }

            // -------------------------------------------------
            // Bitmap 已经被回收
            // -------------------------------------------------
            if (current != null && current.isRecycled()) {
                node.bitmap = null
                node.decodeStatus.set(DecodeStatus.IDLE)
                changed = true
            }

            when (node.decodeStatus.get()) {
                DecodeStatus.IDLE -> {
                    requestDecode(node)
                }

                DecodeStatus.QUEUED -> {
                    /*
                     * 已经进入 DecodeService。
                     *
                     * 不要重新提交。
                     */
                }

                DecodeStatus.RUNNING -> {
                    /*
                     * MuPDF 正在执行。
                     *
                     * 即使已经超过 3 秒，
                     * 也绝对不能在这里重新提交。
                     */
                }

                DecodeStatus.DECODED -> {
                    /*
                     * bitmap 已经从 native 解码完成，
                     * 正在等待主线程发布。
                     *
                     * 不能重新提交。
                     */
                }

                DecodeStatus.READY -> {
                    /*
                     * 正常情况下上面的 bitmap
                     * 已经 continue。
                     */
                }

                DecodeStatus.FAILED -> {
                    /*
                     * 只有明确失败，
                     * 并且冷却时间到了，
                     * 才允许重新提交。
                     */
                    if (now >= node.retryAfter) {
                        if (node.decodeStatus.compareAndSet(DecodeStatus.FAILED, DecodeStatus.IDLE)) {
                            requestDecode(node)
                        }
                    }
                }
            }
        }

        return changed
    }

    private fun findNode(key: Long): PageNode? {
        return tileNodes[key]
    }

    // =========================================================
    // Create node
    // =========================================================

    /**
     * 创建一个 LOD tile。
     *
     * 解码区域按纹理像素整数边界切分，绘制矩形再由同一纹理边界反算回文档空间：
     * 相邻 tile 共享同一纹理边界，也共享同一文档边界。
     * 不能再用整数化的 page fraction 去绘制，否则解码区域与绘制矩形之间
     * 会相差半个纹理像素，放大倍数高时在 tile 接缝处被放大成明显错位。
     */
    private fun createNode(
        key: Long,
        level: Int,
        row: Int,
        col: Int,
        fraction: Rect,
        scale: Float
    ): PageNode? {
        // -----------------------------------------------------
        // 文档空间目标矩形取整
        // -----------------------------------------------------
        val dstLeft = round(baseRect.left + fraction.left * baseRect.width)
        val dstTop = round(baseRect.top + fraction.top * baseRect.height)
        val dstRight = round(baseRect.left + fraction.right * baseRect.width)
        val dstBottom = round(baseRect.top + fraction.bottom * baseRect.height)

        if (dstRight <= dstLeft || dstBottom <= dstTop) {
            return null
        }

        // -----------------------------------------------------
        // 由目标矩形反算内容区域
        // -----------------------------------------------------
        val contentLeft = if (fraction.left <= 0f) {
            geometry.left
        } else {
            geometry.left + (dstLeft - baseRect.left) / baseRect.width * geometry.width
        }

        val contentTop = if (fraction.top <= 0f) {
            geometry.top
        } else {
            geometry.top + (dstTop - baseRect.top) / baseRect.height * geometry.height
        }

        val contentRight = if (fraction.right >= 1f) {
            geometry.left + geometry.width
        } else {
            geometry.left + (dstRight - baseRect.left) / baseRect.width * geometry.width
        }

        val contentBottom = if (fraction.bottom >= 1f) {
            geometry.top + geometry.height
        } else {
            geometry.top + (dstBottom - baseRect.top) / baseRect.height * geometry.height
        }

        // -----------------------------------------------------
        // 纹理像素边界
        // 注意：
        // 这里不要再增加 bleed。
        // -----------------------------------------------------
        val tx = round(contentLeft * scale)
        val ty = round(contentTop * scale)
        val tx2 = round(contentRight * scale)
        val ty2 = round(contentBottom * scale)
        val outWidth = (tx2 - tx).toInt().coerceAtLeast(1)
        val outHeight = (ty2 - ty).toInt().coerceAtLeast(1)

        if (outWidth > 4096 || outHeight > 4096) {
            return null
        }

        // -----------------------------------------------------
        // 归一化绘制矩形
        // 由实际解码的纹理边界反推，保证每个 tile 的绘制位置和解码内容一致。
        // 页面边缘固定贴住 page 边界，避免 tx 的整数取整在页边留下亚像素空隙。
        // -----------------------------------------------------
        val snappedFraction = Rect(
            if (fraction.left <= 0f) {
                0f
            } else {
                ((tx / scale - geometry.left) / geometry.width).coerceIn(0f, 1f)
            },
            if (fraction.top <= 0f) {
                0f
            } else {
                ((ty / scale - geometry.top) / geometry.height).coerceIn(0f, 1f)
            },
            if (fraction.right >= 1f) {
                1f
            } else {
                ((tx2 / scale - geometry.left) / geometry.width).coerceIn(0f, 1f)
            },
            if (fraction.bottom >= 1f) {
                1f
            } else {
                ((ty2 / scale - geometry.top) / geometry.height).coerceIn(0f, 1f)
            }
        )

        return PageNode(
            key = key,
            cacheKey = "tile/$index/${geometry.id}/$level/$row/$col",
            level = level,
            row = row,
            col = col,
            fraction = snappedFraction,
            srcRect = Rect(tx, ty, tx2, ty2),
            outWidth = outWidth,
            outHeight = outHeight,
            textureScale = scale,
            crop = pageViewState.isCropEnabled()
        )
    }

    // =========================================================
    // Thumbnail
    // =========================================================

    internal fun requestThumbnail() {
        if (thumbBitmap?.isRecycled() == true) {
            releaseThumbnail()
        }

        val service = pageViewState.decodeService ?: return

        val (thumbWidth, thumbHeight) = DecoderAdapter.calculateThumbnailSize(aPage.width.toInt(), aPage.height.toInt())

        val geometryId = geometry.id

        val key = "thumb-$index-" +
            "${thumbWidth}x${thumbHeight}-" +
            "$geometryId-" +
            "${pageViewState.isCropEnabled()}"

        // -----------------------------------------------------
        // geometry 已改变
        // -----------------------------------------------------
        if (thumbBitmap != null && thumbKey != key) {
            releaseThumbnail()
        }

        if (thumbBitmap != null || thumbLoading.get()) {
            return
        }

        // -----------------------------------------------------
        // Cache
        // -----------------------------------------------------
        val cached = ImageCache.acquirePage(key)

        if (cached != null) {
            if (!cached.isRecycled() && !isCropPending) {
                thumbBitmap = cached
                thumbKey = key
                return
            }

            /*
             * crop 尚未完成。
             *
             * 缓存里的 thumbnail 可能是不切边版本，
             * 不能直接显示。
             */
            ImageCache.releasePage(cached)
        }

        thumbKey = key
        thumbLoading.set(true)
        val cacheGeneration = ImageCache.pageGeneration()

        val task = DecodeTask(
            type = TaskType.PAGE,
            pageIndex = index,
            key = key,
            aPage = aPage,
            zoom = 1f,
            pageSliceBounds = Rect(0f, 0f, 1f, 1f),
            width = thumbWidth,
            height = thumbHeight,
            crop = pageViewState.isCropEnabled(),
            callback = object : DecodeCallback {
                override fun onDecodeComplete(
                    bitmap: Bitmap?,
                    isThumb: Boolean,
                    error: Throwable?
                ) {
                    if (bitmap == null || pageViewState.isShutdown()) {
                        recycleStaleBitmap(bitmap)
                        thumbLoading.set(false)
                        if (!pageViewState.isShutdown()) {
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }
                        return
                    }

                    // 入缓存时已经持有引用，避免 put 与 acquire 之间被其他线程 clear/evict
                    val newState = ImageCache.putPageAcquired(key, bitmap, cacheGeneration)
                    if (newState == null) {
                        thumbLoading.set(false)
                        if (!pageViewState.isShutdown()) {
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }
                        return
                    }
                    val acquired = !newState.isRecycled()

                    val posted = pageViewState.postToMain {
                        thumbLoading.set(false)

                        if (acquired &&
                            !pageViewState.isShutdown() &&
                            thumbKey == key &&
                            thumbBitmap == null
                        ) {
                            thumbBitmap = newState
                        } else if (acquired) {
                            ImageCache.releasePage(newState)
                        }

                        if (!acquired && !pageViewState.isShutdown()) {
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }

                        if (!pageViewState.isShutdown()) {
                            loadLinks()
                        }

                        if (!pageViewState.isShutdown() &&
                            thumbKey == key &&
                            pageViewState.isCropEnabled()
                        ) {
                            pageViewState.onCropProbeFinished(
                                this@Page,
                                success = true,
                                fromThumbnail = true
                            )
                        }
                    }
                    if (!posted && acquired) {
                        ImageCache.releasePage(newState)
                    }
                }

                override fun shouldRender(pageNumber: Int, isFullPage: Boolean): Boolean {
                    return thumbKey == key &&
                        !pageViewState.isShutdown() &&
                        pageViewState.isPageWanted(pageNumber)
                }

                override fun onFinish(pageNumber: Int) {
                    thumbLoading.set(false)
                }
            }
        )

        service.submitTask(task)
    }

    // =========================================================
    // Release
    // =========================================================

    internal fun clearVisibleTiles() {
        releaseAllContent(releaseThumb = true)
    }

    private fun releaseAllContent(releaseThumb: Boolean) {
        releaseTileNodes()
        releaseFallbackTiles()
        if (releaseThumb) {
            releaseThumbnail()
        }

        currentLevel = Int.MIN_VALUE
        resetVisibleRange()
    }

    private fun releaseFallbackTiles() {
        for (node in fallbackTiles) {
            node.release()
        }

        fallbackTiles = emptyList()
    }

    private fun releaseTileNodes() {
        for (node in tileNodes.values) {
            node.release()
        }

        tileNodes.clear()
        visibleTiles = emptyList()
    }

    private fun releaseThumbnail() {
        thumbBitmap?.let {
            ImageCache.releasePage(it)
        }

        thumbBitmap = null
        thumbLoading.set(false)
        thumbKey = null
    }

    // =========================================================
    // Decode
    // =========================================================

    private fun requestDecode(node: PageNode) {
        if (pageViewState.isShutdown()) {
            return
        }

        val service = pageViewState.decodeService ?: return
        // -----------------------------------------------------
        // 只有 IDLE 才允许提交。
        //
        // 这一步解决：
        //
        // updateVisibleTiles()
        // 多次调用
        // ->
        // 同一个 node 重复 submit
        // -----------------------------------------------------
        if (!node.decodeStatus.compareAndSet(DecodeStatus.IDLE, DecodeStatus.QUEUED)) {
            return
        }

        // 每一次真正的请求都有独立 generation。
        //
        // 如果 node 后来被 release，
        // 老任务即使已经在 MuPDF 里执行，
        // 回来之后也不能写回这个 node。
        val generation = node.requestGeneration.incrementAndGet()
        val cacheGeneration = ImageCache.nodeGeneration()

        node.retryAfter = 0L

        // -----------------------------------------------------
        // 先查 Cache
        // -----------------------------------------------------
        val cached = ImageCache.acquireNode(node.cacheKey)
        if (cached != null) {
            if (!cached.isRecycled()) {
                node.bitmap = cached
                node.decodeStatus.set(DecodeStatus.READY)
            } else {
                ImageCache.releaseNode(cached)
                node.decodeStatus.set(DecodeStatus.IDLE)
            }

            return
        }

        // -----------------------------------------------------
        // 创建 DecodeTask
        // -----------------------------------------------------
        val task = DecodeTask(
            type = TaskType.NODE,
            pageIndex = index,
            key = node.cacheKey,
            aPage = aPage,
            zoom = node.textureScale,
            pageSliceBounds = node.srcRect,
            width = node.outWidth,
            height = node.outHeight,
            crop = node.crop,
            callback = object : DecodeCallback {
                private fun isCurrentRequest(): Boolean {
                    return generation == node.requestGeneration.get() &&
                        !node.removed.get() &&
                        !pageViewState.isShutdown()
                }

                override fun onStart(pageNumber: Int) {
                    if (isCurrentRequest()) {
                        node.decodeStatus.compareAndSet(DecodeStatus.QUEUED, DecodeStatus.RUNNING)
                    }
                }

                override fun onDecodeComplete(
                    bitmap: Bitmap?,
                    isThumb: Boolean,
                    error: Throwable?
                ) {
                    if (!isCurrentRequest()) {
                        recycleStaleBitmap(bitmap)
                        return
                    }

                    // -------------------------------------------------
                    // 解码失败
                    // -------------------------------------------------
                    if (bitmap == null || error != null) {
                        recycleStaleBitmap(bitmap)
                        node.retryAfter = System.currentTimeMillis() + DECODE_RETRY_DELAY_MS
                        node.decodeStatus.set(DecodeStatus.FAILED)
                        if (!pageViewState.isShutdown()) {
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }
                        return
                    }

                    /*
                     * Native decode 已经完成。
                     *
                     * 此时不要直接 READY。
                     *
                     * 因为 bitmap 还没有正式发布到 node.bitmap。
                     */
                    node.decodeStatus.set(DecodeStatus.DECODED)

                    // put 时即持有一个引用：避免刚入缓存、尚未发布时被 clear 立即回收
                    val newState = ImageCache.putNodeAcquired(
                        node.cacheKey,
                        bitmap,
                        cacheGeneration
                    )
                    if (newState == null) {
                        node.retryAfter = System.currentTimeMillis() + DECODE_RETRY_DELAY_MS
                        node.decodeStatus.set(DecodeStatus.FAILED)
                        if (!pageViewState.isShutdown()) {
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }
                        return
                    }
                    val acquired = !newState.isRecycled()

                    val posted = pageViewState.postToMain {
                        // ---------------------------------------------
                        // 老任务已经失效
                        // ---------------------------------------------
                        if (generation != node.requestGeneration.get() ||
                            node.removed.get() ||
                            pageViewState.isShutdown()
                        ) {
                            if (acquired) {
                                ImageCache.releaseNode(newState)
                            }
                            return@postToMain
                        }

                        // ---------------------------------------------
                        // 发布 bitmap
                        // ---------------------------------------------
                        if (acquired && !newState.isRecycled()) {
                            node.bitmap?.let {
                                ImageCache.releaseNode(it)
                            }

                            node.bitmap = newState
                            node.decodeStatus.set(DecodeStatus.READY)
                        } else {
                            if (acquired) {
                                ImageCache.releaseNode(newState)
                            }

                            node.retryAfter = System.currentTimeMillis() + DECODE_RETRY_DELAY_MS
                            node.decodeStatus.set(DecodeStatus.FAILED)
                            pageViewState.scheduleDecodeRetry(DECODE_RETRY_DELAY_MS)
                        }

                        /*
                         * 当前 LOD 全部 READY 后，
                         * fallback 可以释放。
                         */
                        if (fallbackTiles.isNotEmpty() &&
                            visibleTiles.isNotEmpty() &&
                            visibleTiles.all {
                                val state = it.bitmap
                                state != null && !state.isRecycled()
                            }
                        ) {
                            releaseFallbackTiles()
                        }
                    }
                    if (!posted && acquired) {
                        ImageCache.releaseNode(newState)
                    }
                }

                override fun shouldRender(pageNumber: Int, isFullPage: Boolean): Boolean {
                    return isCurrentRequest() && pageViewState.isPageWanted(pageNumber)
                }

                override fun onFinish(pageNumber: Int) {
                    if (!isCurrentRequest()) {
                        return
                    }

                    /*
                     * 如果 onDecodeComplete() 已经把状态推进到
                     * DECODED / READY / FAILED，
                     * 这里绝对不能再改回 IDLE。
                     *
                     * 否则就会出现：
                     *
                     * RUNNING
                     * -> DECODED
                     * -> onFinish
                     * -> IDLE
                     *
                     * 下一次刷新又提交一次。
                     */
                    val status = node.decodeStatus.get()
                    if (status == DecodeStatus.QUEUED || status == DecodeStatus.RUNNING) {
                        node.decodeStatus.set(DecodeStatus.IDLE)
                    }
                }
            }
        )

        service.submitTask(task)
    }

    // =========================================================
    // Draw
    // =========================================================

    /**
     * 页面最终绘制顺序：
     *      1. thumbnail      当前 LOD 未全部就绪时的底图
     *      2. fallback       只有 LOD 切换存在
     *      3. visibleTiles   当前 LOD
     *
     * thumbnail 只在 tile 未全部 READY 时绘制，
     * 避免 tile 已覆盖页面时每帧重复绘制整页缩略图。
     */
    internal fun drawTiles(canvas: Canvas) {
        if (baseRect.width <= 0f || baseRect.height <= 0f) {
            return
        }

        var allTilesReady = visibleTiles.isNotEmpty()

        if (allTilesReady) {
            for (node in visibleTiles) {
                val state = node.bitmap

                if (state == null || state.isRecycled()) {
                    allTilesReady = false
                    break
                }
            }
        }

        // =====================================================
        // LAYER 0 Thumbnail
        // 当前 LOD 未全部就绪时作为底图。
        // tile 全部就绪后不再绘制，代码保留以便后续做开关。
        // =====================================================
        if (!allTilesReady) {
            thumbBitmap?.let { state ->
                if (!state.isRecycled()) {
                    drawBitmap(canvas, state, baseRect)
                }
            }
        }

        // =====================================================
        // LAYER 1 Fallback
        // 只有当前 LOD 尚未全部完成时才需要。
        // 如果当前 LOD 已经全部 READY，
        // 旧 LOD 没必要继续 overdraw。
        // =====================================================
        if (!allTilesReady && fallbackTiles.isNotEmpty()) {
            for (node in fallbackTiles) {
                val state = node.bitmap

                if (state != null && !state.isRecycled()) {
                    drawBitmap(canvas, state, node.docRect(baseRect))
                }
            }
        }

        // =====================================================
        // LAYER 2 Current LOD
        // 当前已经解码成功的 tile 永远绘制。
        // =====================================================
        for (node in visibleTiles) {
            val state = node.bitmap

            if (state != null && !state.isRecycled()) {
                drawBitmap(canvas, state, node.docRect(baseRect))
            }
        }
    }

    /**
     * 精确按节点文档矩形绘制。
     *
     * 之前为了补 1px 接缝把右/下边界加 1 个文档像素，但 drawBitmap 是整张
     * 位图缩放到目标矩形，等于把整块 tile 拉伸了 1 个文档像素；
     * zoom 越大拉伸越明显，越到 tile 边缘偏移越大，和相邻 tile 拼不上。
     *
     * 相邻节点的解码边界与文档边界都来自同一组共享边界，直接精确绘制即可对齐。
     */
    private fun drawBitmap(
        canvas: Canvas,
        state: BitmapState,
        rect: Rect
    ) {
        val dst = android.graphics.RectF(
            rect.left,
            rect.top,
            rect.right.coerceAtLeast(rect.left + 1f),
            rect.bottom.coerceAtLeast(rect.top + 1f)
        )
        canvas.drawBitmap(state.bitmap, null, dst, bitmapPaint)
    }

    // =========================================================
    // Text
    // =========================================================

    public fun loadText() {
        if (textLoaded || pageViewState.textSelector == null) {
            return
        }

        structuredText = pageViewState.textSelector.getStructuredText(index)
        textLoaded = true
    }

    public fun clearTextSelection() {
        currentSelection = null
        isSelecting = false
        selectionStartPoint = null
    }

    // =========================================================
    // Links
    // =========================================================

    public fun loadLinks() {
        if (linksLoaded) {
            return
        }

        val loaded = pageViewState.state.getPageLinks(index)

        if (loaded.isNotEmpty()) {
            links = loaded
            linksLoaded = true
        }
    }

    internal fun ensureLinks() {
        loadLinks()
    }

    public fun findLinkAtPoint(docX: Float, docY: Float): Hyperlink? {
        if (links.isEmpty() || !baseRect.contains(Offset(docX, docY))) {
            return null
        }

        val point = geometry.docToOriginal(docX, docY, baseRect)
        return Hyperlink.findLinkAtPoint(links, point.x, point.y)
    }

    // =========================================================
    // Text selection
    // =========================================================

    public fun startTextSelection(docX: Float, docY: Float): Boolean {
        if (structuredText == null) {
            loadText()
        }

        val original = geometry.docToOriginal(docX, docY, baseRect)
        val startPoint = PagePoint(original.x, original.y)

        if (structuredText == null) {
            return false
        }

        isSelecting = true
        selectionStartPoint = Offset(docX, docY)
        currentSelection = TextSelection(
            startPoint = startPoint,
            endPoint = startPoint,
            text = "",
            quads = emptyArray()
        )
        return true
    }

    private fun applyTextSelection(startPoint: PagePoint, endPoint: PagePoint) {
        if (startPoint == endPoint) {
            currentSelection = TextSelection(
                startPoint = startPoint,
                endPoint = endPoint,
                text = "",
                quads = emptyArray()
            )
            return
        }

        val structText = structuredText ?: return
        val quads = structText.highlight(startPoint, endPoint)
        val selectedText = structText.selectText(index, startPoint, endPoint)
        currentSelection = TextSelection(
            startPoint = startPoint,
            endPoint = endPoint,
            text = selectedText,
            quads = quads
        )
    }

    public fun updateTextSelection(docX: Float, docY: Float) {
        if (!isSelecting || selectionStartPoint == null) {
            return
        }

        val selection = currentSelection ?: return
        val original = geometry.docToOriginal(docX, docY, baseRect)
        applyTextSelection(selection.startPoint, PagePoint(original.x, original.y))
    }

    public fun updateTextSelectionStart(docX: Float, docY: Float) {
        val selection = currentSelection ?: return
        val original = geometry.docToOriginal(docX, docY, baseRect)
        applyTextSelection(PagePoint(original.x, original.y), selection.endPoint)
    }

    public fun updateTextSelectionEnd(docX: Float, docY: Float) {
        val selection = currentSelection ?: return
        val original = geometry.docToOriginal(docX, docY, baseRect)
        applyTextSelection(selection.startPoint, PagePoint(original.x, original.y))
    }

    public fun endTextSelection(): TextSelection? {
        isSelecting = false
        selectionStartPoint = null
        val selection = currentSelection
        return if (selection != null && selection.text.isNotBlank() && selection.quads.isNotEmpty()) {
            selection
        } else {
            null
        }
    }

    // =========================================================
    // Recycle
    // =========================================================

    private fun recycleStaleBitmap(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) {
            return
        }
        try {
            if (pageViewState.isShutdown()) {
                bitmap.recycle()
            } else {
                BitmapPool.getInstance().release(bitmap)
            }
        } catch (_: Exception) {
        }
    }

    internal fun recycle() {
        clearVisibleTiles()
        clearTextSelection()

        links = emptyList()
        linksLoaded = false
        structuredText = null
        textLoaded = false
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }

        if (other == null || this::class != other::class) {
            return false
        }

        return index == (other as Page).index
    }

    override fun hashCode(): Int {
        return index
    }

    override fun toString(): String {
        return "Page(" +
            "page=$index, " +
            "base=$baseRect, " +
            "geometry=$geometry" +
            ")"
    }

    private companion object {

        /**
         * 已解码的离屏 tile。
         *
         * 注意：
         * 这些只是当前 Page 内的少量保留。
         * 真正长期缓存由 ImageCache 管理。
         */
        const val MAX_RETAINED_TILES = 4

        /**
         * 明确失败后的重试间隔。
         *
         * 注意：
         * 这是 FAILED -> IDLE 的 cooldown，
         * 不是 RUNNING 超时。
         *
         * 正在 MuPDF 中执行超过这个时间也绝不会重试。
         */
        const val DECODE_RETRY_DELAY_MS = 500L
    }

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    internal fun setColorFilter(filter: android.graphics.ColorFilter?) {
        bitmapPaint.colorFilter = filter
    }
}
