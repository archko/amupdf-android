package com.archko.reader.pdf.component
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.AnnotationPath
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.DrawType
import cn.archko.pdf.core.entity.PathConfig
import com.archko.reader.pdf.cache.ImageCache
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.DocQuad
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.util.Logger
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.math.max
import kotlin.math.min

/**
 * 文档视图状态：基础布局（文档空间）+ 视口 + 页内 LOD tile。
 * 缩放只影响 ViewportState，不触发重新布局。
 */
public class PageViewState(
    public val list: MutableList<APage>,
    public val state: ImageDecoder,
    public val annotationManager: AnnotationManager,
    public var orientation: Int = Vertical,
    cropMode: Int,
    public var columnCount: Int = 1,
    public val textSelector: TextSelector? = null,
    private val closeDecoderOnShutdown: Boolean = true,
    private val fitPageToViewport: Boolean = false
) {
    internal val viewport = ViewportState()

    internal var cropMode: Int = cropMode
        private set
    private var cropEnabled: Boolean = CropMode.isEnabled(cropMode)
    private val pendingCropPages = LinkedHashSet<Int>()
    private var cropRelayoutScheduled: Boolean = false

    // 唯一数据源是 viewport.offset：派生读取，避免多个入口手动同步时漏写，
    // 导致 graphicsLayer 的位移和 docRect（可见性判断/解码请求）不一致。
    public val viewOffset: Offset get() = viewport.offset
    public var init: Boolean = false
    public var totalHeight: Float = 0f
    public var totalWidth: Float = 0f
    public var viewSize: IntSize = IntSize.Zero

    internal var pageToRender: List<Page> = emptyList()
    private var activeColorFilter: android.graphics.ColorFilter? = null
    public var pages: List<Page> = createPages()
    public var vZoom: Float = 1f
    public var revision: Int = 0
    public var layoutVersion: Int = 0

    // 覆盖层只在真正需要时重录：捏合过程中不再读取 vZoom 状态，
    // 否则每次缩放事件都会让整张 Canvas 失效，破坏缩放平滑度。
    internal var overlayZoom: Float = 1f
        private set

    internal var isInteracting: Boolean = false
        private set

    /**
     * 交互开始时的回调（每次按下都会触发，包括重复按下）。
     * 视图层用它取消上一次点击遗留的延迟任务（tapDelayJob），
     * 保证所有手势入口在交互开始时都能统一清掉 pending tap。
     */
    internal var onInteractionStart: (() -> Unit)? = null

    /** 内容/覆盖层发生变化时通知 View 重绘 */
    internal var onInvalidate: (() -> Unit)? = null

    private fun invalidateView() {
        revision++
        onInvalidate?.invoke()
    }

    private var visibleUpdateScheduled: Boolean = false
    private var lastScannedVisible: Rect? = null
    private var lastVisibleScanAt: Long = 0L

    private var docWidth: Float = 0f
    private var docHeight: Float = 0f

    // 正在朗读的页面索引，null 表示没有朗读
    public var speakingPageIndex: Int? = null
        private set

    // 搜索高亮状态
    public var searchHighlightQuads: Map<Int, List<DocQuad>> = emptyMap()
        private set
    public var currentSearchPageIndex: Int? = null
        private set
    public var currentSearchResultIndex: Int = -1
        private set
    public var currentSearchQuads: List<DocQuad> = emptyList()
        private set

    private var preloadScreens: Float = 0.6f
    private val scanScratch = ArrayList<Page>(16)
    private val preloadScratch = ArrayList<Page>(16)

    @Volatile
    private var isShutdown = false
    private var lastInteractionAt: Long = 0L

    private val wantedPagesRef = AtomicReference<Set<Int>>(emptySet())
    private val retryScheduled = AtomicBoolean(false)

    /**
     * 解码失败（或刚发布的状态被回收）后，延迟重新扫描可见区域并重试，
     * 避免页面停在 FAILED 后除非用户再次交互否则永远黑屏。
     */
    internal fun scheduleDecodeRetry(delayMs: Long) {
        if (isShutdown) return
        if (!retryScheduled.compareAndSet(false, true)) return
        mainScope.launch {
            delay(delayMs + 32L)
            retryScheduled.set(false)
            if (!isShutdown) {
                updateVisibleNow(true)
            }
        }
    }

    public var onPageLinkClick: ((pageIndex: Int) -> Unit)? = null
    public var onUrlLinkClick: ((url: String) -> Unit)? = null
    public var onDecodeCompleted: (() -> Unit)? = null
    public var onLayoutApplied: (() -> Unit)? = null

    public var decodeService: DecodeService? = null
        private set

    private var decoderAdapter: DecoderAdapter? = null

    // 解码完成回到主线程统一使用的 scope，避免每次解码都新建 CoroutineScope
    internal val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainPostQueue = ConcurrentLinkedQueue<() -> Unit>()
    private val mainPostScheduled = AtomicBoolean(false)
    private val mainPostLock = Any()

    /**
     * 解码回调把发布操作投递到主线程：多个 tile 连续完成时合并到一次主线程调度里，
     * 避免每个 tile 都新建一个协程并单独通知 Compose。
     *
     * 返回 false 表示视图已关闭，block 不会执行，调用方需要自行释放持有的 BitmapState。
     */
    internal fun postToMain(block: () -> Unit): Boolean {
        synchronized(mainPostLock) {
            if (isShutdown) {
                return false
            }
            mainPostQueue.add(block)
        }
        scheduleMainPostDrain()
        return true
    }

    private fun scheduleMainPostDrain() {
        if (!mainPostScheduled.compareAndSet(false, true)) {
            return
        }
        mainScope.launch {
            try {
                while (true) {
                    val action = mainPostQueue.poll() ?: break
                    action()
                }
                if (!isShutdown) {
                    invalidateView()
                }
            } finally {
                mainPostScheduled.set(false)
                if (!isShutdown && mainPostQueue.isNotEmpty()) {
                    scheduleMainPostDrain()
                }
            }
        }
    }

    private fun drainMainPostQueueOnShutdown() {
        val pending = ArrayList<() -> Unit>()
        synchronized(mainPostLock) {
            while (true) {
                val action = mainPostQueue.poll() ?: break
                pending.add(action)
            }
        }
        pending.forEach { action ->
            try {
                action()
            } catch (_: Exception) {
            }
        }
    }

    public var activeDrawingAnno: Pair<Int, AnnotationPath>? = null

    private data class Anchor(
        val index: Int,
        val fx: Float,
        val fy: Float,
        val screen: Offset
    )

    init {
        state.cropMode = cropMode
        initDecodeService()
    }

    private fun createPages(): List<Page> {
        return list.map { aPage ->
            aPage.applyCropMode(cropMode)
            Page(
                this,
                aPage,
                PageGeometry(
                    aPage.width,
                    aPage.height,
                    aPage.cropBounds?.toComponentRect(),
                    cropEnabled
                ),
                Rect(0f, 0f, 1f, 1f)
            ).also { it.setColorFilter(activeColorFilter) }
        }
    }

    internal fun setColorFilter(filter: android.graphics.ColorFilter?) {
        activeColorFilter = filter
        pages.forEach { it.setColorFilter(filter) }
        invalidateView()
    }

    private fun APage.cropComponentRect(): Rect? = cropBounds?.toComponentRect()

    private fun initDecodeService() {
        val decoder = DecoderAdapter(
            imageDecoder = state,
            viewSize = viewSize,
            isAutoCropEnabled = { cropEnabled && cropMode == CropMode.AUTO }
        )
        decoderAdapter = decoder
        decodeService = DecodeService(decoder)
        // 启动后在低优先级的 CROP 队列里补齐所有页面的切边，避免翻到未切边的页面时再闪一次
        submitBackgroundCropTasks()
    }

    /**
     * 提交全量切边任务。CROP 在解码服务里优先级最低，不会和缩略图/tile 抢线程。
     * 已有自动切边结果的页面会被 generateCropTasks 跳过。
     */
    private fun submitBackgroundCropTasks() {
        if (!cropEnabled || cropMode != CropMode.AUTO) {
            return
        }
        val service = decodeService ?: return
        val adapter = decoderAdapter ?: return
        val tasks = adapter.generateCropTasks().mapNotNull { task ->
            val page = pages.getOrNull(task.pageIndex) ?: return@mapNotNull null
            task.copy(callback = object : DecodeCallback {
                override fun onDecodeComplete(
                    bitmap: Bitmap?,
                    isThumb: Boolean,
                    error: Throwable?
                ) {
                }

                override fun shouldRender(pageNumber: Int, isFullPage: Boolean): Boolean {
                    return !isShutdown
                }

                override fun onFinish(pageNumber: Int) {
                    postToMain {
                        if (!isShutdown) {
                            onCropProbeFinished(
                                page,
                                success = page.aPage.autoCropBounds != null,
                                fromThumbnail = false
                            )
                        }
                    }
                }
            })
        }
        if (tasks.isNotEmpty()) {
            service.submitCropTasks(tasks)
        }
        Logger.d("PageViewState.submitBackgroundCropTasks", "${tasks.size} tasks")
    }

    public fun notifyDecodeCompleted() {
    }

    private fun List<Offset>.toEntityOffsets(): List<cn.archko.pdf.core.entity.Offset> {
        return map { cn.archko.pdf.core.entity.Offset(it.x, it.y) }
    }

    public fun updateDrawing(pageIndex: Int, points: List<Offset>, pathConfig: PathConfig) {
        activeDrawingAnno = pageIndex to AnnotationPath(points.toEntityOffsets(), config = pathConfig)
        invalidateView()
    }

    public fun finalizeDrawing(pageIndex: Int, points: List<Offset>, pathConfig: PathConfig) {
        annotationManager.addPath(pageIndex, AnnotationPath(points.toEntityOffsets(), config = pathConfig))
        activeDrawingAnno = null
        invalidateView()
    }

    public fun setCropEnabled(enabled: Boolean) {
        setCropMode(if (enabled) CropMode.AUTO else CropMode.NONE)
    }

    public fun setCropMode(mode: Int) {
        if (cropMode == mode) {
            return
        }
        cropMode = mode
        cropEnabled = CropMode.isEnabled(mode)
        state.cropMode = mode
        pendingCropPages.clear()
        pages.forEach {
            it.aPage.applyCropMode(mode)
            it.prepareForCropChange(mode)
            it.updateGeometry(
                PageGeometry(
                    it.aPage.width,
                    it.aPage.height,
                    it.aPage.cropBounds?.toComponentRect(),
                    cropEnabled
                )
            )
        }
        relayout()
        if (cropMode == CropMode.AUTO) {
            submitBackgroundCropTasks()
        }
    }

    /**
     * 手动切边。
     * @param cropBounds 切边区域（页面像素坐标）
     * @param sameParityPageIndex 不为 null 时只应用到与该页索引同奇偶的页面（不修改其他页的切边）
     */
    public fun applyManualCrop(cropBounds: Rect, sameParityPageIndex: Int? = null) {
        if (cropBounds.width <= 0f || cropBounds.height <= 0f) {
            return
        }
        pendingCropPages.clear()
        val targetParity = sameParityPageIndex?.let { it and 1 }
        pages.forEach { page ->
            val aPage = page.aPage
            if (targetParity != null && (aPage.index and 1) != targetParity) {
                return@forEach
            }
            val left = cropBounds.left.coerceIn(0f, aPage.width)
            val top = cropBounds.top.coerceIn(0f, aPage.height)
            val right = cropBounds.right.coerceIn(left, aPage.width)
            val bottom = cropBounds.bottom.coerceIn(top, aPage.height)
            if (right <= left || bottom <= top) {
                return@forEach
            }
            val bounds = Rect(left, top, right, bottom)
            val androidBounds = android.graphics.Rect(
                left.toInt(),
                top.toInt(),
                right.toInt(),
                bottom.toInt()
            )
            aPage.manualCropBounds = androidBounds
            if (cropMode == CropMode.MANUAL) {
                aPage.setCropBounds(androidBounds)
            }
            page.cropProbed = true
            page.updateGeometry(
                PageGeometry(
                    aPage.width,
                    aPage.height,
                    bounds,
                    CropMode.isEnabled(cropMode)
                ),
                keepThumbnail = false
            )
        }
        relayout()
        invalidateView()
    }

    public fun isCropEnabled(): Boolean = cropEnabled

    public fun getCropMode(): Int = cropMode

    public fun updateColumnCount(columnCount: Int) {
        if (this.columnCount != columnCount) {
            this.columnCount = columnCount
            relayout()
        }
    }

    /**
     * 当前可见区域在文档中的进度（0..1），用于样式重排后近似恢复阅读位置。
     */
    public fun visibleProgress(): Float {
        if (!init || pages.isEmpty()) {
            return 0f
        }
        val rect = viewport.docRect
        return if (orientation == Vertical || columnCount > 1) {
            if (docHeight <= 0f) 0f else (rect.top / docHeight).coerceIn(0f, 1f)
        } else {
            if (docWidth <= 0f) 0f else (rect.left / docWidth).coerceIn(0f, 1f)
        }
    }

    /**
     * 样式重排完成后替换页面列表。
     * 保持 list 实例不变，避免 remember(list) 重建 PageViewState（重建会触发 decoder.close）。
     */
    public fun reloadPages(newPages: List<APage>, progress: Float): Int {
        if (isShutdown) {
            return 0
        }
        decodeService?.cancelPendingTasks()
        pages.forEach { it.recycle() }
        pages = emptyList()
        pageToRender = emptyList()
        wantedPagesRef.set(emptySet())
        lastScannedVisible = null
        pendingCropPages.clear()
        init = false

        // 保持同一个 list 实例，解码线程不会在这个阶段写它
        list.clear()
        list.addAll(newPages)
        // TTS / ReflowDecodeService 读取的是 decoder.aPageList，确保同步
        val decoderPages = state.aPageList
        if (decoderPages != null && decoderPages !== list) {
            decoderPages.clear()
            decoderPages.addAll(newPages)
        }
        if (viewSize.width > 0 && viewSize.height > 0) {
            state.size(viewSize)
        }
        pages = createPages()
        // 旧页面的缩略图/tile 尺寸都基于旧排版，必须丢弃
        ImageCache.clear()

        relayout(notify = false)
        val targetPage = pageIndexForProgress(progress)
        viewport.offset = offsetForPage(targetPage)
        updateTotals()
        updateVisibleNow(true)
        invalidateView()

        if (cropEnabled && cropMode == CropMode.AUTO) {
            submitBackgroundCropTasks()
        }
        return targetPage
    }

    /**
     * 丢弃排队的解码任务（例如样式重排前），正在执行的任务会由 decoder 的锁串行化。
     */
    public fun cancelPendingDecodes() {
        decodeService?.cancelPendingTasks()
    }

    private fun pageIndexForProgress(progress: Float): Int {
        if (pages.isEmpty()) {
            return 0
        }
        val value = progress.coerceIn(0f, 1f)
        if (orientation == Vertical || columnCount > 1) {
            if (docHeight <= 0f) {
                return 0
            }
            val targetY = value * docHeight
            for (page in pages) {
                if (page.baseRect.bottom > targetY) {
                    return page.index
                }
            }
        } else {
            if (docWidth <= 0f) {
                return 0
            }
            val targetX = value * docWidth
            for (page in pages) {
                if (page.baseRect.right > targetX) {
                    return page.index
                }
            }
        }
        return pages.lastIndex
    }

    public fun setPreloadScreens(screens: Float) {
        preloadScreens = screens.coerceAtLeast(0f)
    }

    public fun getPreloadScreens(): Float = preloadScreens

    public fun updateSpeakingPageIndex(pageIndex: Int?) {
        speakingPageIndex = pageIndex
    }

    public fun updateSearchHighlight(
        highlightQuads: Map<Int, List<DocQuad>>,
        currentPageIndex: Int?,
        currentResultIndex: Int = -1,
        currentQuads: List<DocQuad> = emptyList()
    ) {
        searchHighlightQuads = highlightQuads
        currentSearchPageIndex = currentPageIndex
        currentSearchResultIndex = currentResultIndex
        currentSearchQuads = currentQuads
    }

    public fun clearSearchHighlight() {
        searchHighlightQuads = emptyMap()
        currentSearchPageIndex = null
        currentSearchResultIndex = -1
        currentSearchQuads = emptyList()
    }

    public fun isShutdown(): Boolean = isShutdown

    internal fun beginInteraction() {
        // 即使已经处于交互中（例如连续按下）也要取消 pending tap，
        // 否则旧的 300ms 任务会在拖动结束后继续执行翻页/链接逻辑。
        onInteractionStart?.invoke()
        touchInteraction()
        if (isInteracting) {
            return
        }
        isInteracting = true
        invalidateView()
    }

    internal fun endInteraction() {
        if (!isInteracting) {
            return
        }
        isInteracting = false
        updateVisibleNow(true)
        invalidateView()
        touchInteraction()
    }

    /**
     * 记录一次交互活动时间，用于切边重排时避开交互过程。
     */
    private fun touchInteraction() {
        lastInteractionAt = System.currentTimeMillis()
    }

    public fun shutdown() {
        if (isShutdown) {
            return
        }
        isShutdown = true
        lastScannedVisible = null
        pendingCropPages.clear()
        decodeService?.shutdown()
        pages.forEach { it.recycle() }
        pages = emptyList()
        pageToRender = emptyList()
        drainMainPostQueueOnShutdown()
        mainScope.cancel()
        // 多视图共享同一个 decoder（例如连续滚动与单页模式切换）时，
        // 只能由最外层持有者关闭 decoder，否则会关闭其他视图仍在使用的文档。
        if (closeDecoderOnShutdown) {
            state.close()
        }
    }

    /**
     * 兼容旧调用：viewSize/zoom/orientation 变化。
     * 只有 viewSize 或 orientation 变化才重新布局；zoom 只更新视口。
     */
    public fun updateViewSize(
        viewSize: IntSize,
        vZoom: Float,
        orientation: Int = this.orientation
    ) {
        val sizeChanged = this.viewSize != viewSize
        val orientationChanged = this.orientation != orientation
        val zoomChanged = this.vZoom != vZoom

        this.viewSize = viewSize
        this.vZoom = vZoom
        this.orientation = orientation
        viewport.viewSize = viewSize
        viewport.zoom = vZoom

        if (viewSize.width == 0 || viewSize.height == 0 || pages.isEmpty()) {
            updateTotals()
            return
        }

        if (sizeChanged || orientationChanged || !init) {
            relayout()
        } else if (zoomChanged) {
            viewport.setContentSize(docWidth, docHeight)
            viewport.offset = if (fitPageToViewport) {
                centeredViewportOffset()
            } else {
                viewport.clampOffset(viewport.offset)
            }
            updateTotals()
            updateVisibleNow(true)
        }
    }

    public fun invalidatePageSizes() {
        relayout()
    }

    private fun relayout(notify: Boolean = true) {
        if (viewSize.width == 0 || viewSize.height == 0 || pages.isEmpty()) {
            updateTotals()
            return
        }
        val anchor = captureAnchor()
        computeRects()
        if (fitPageToViewport) {
            // 单页模式：整页居中适配视口，不保留锚点
            viewport.offset = centeredViewportOffset()
        } else if (anchor != null) {
            applyAnchor(anchor)
        } else {
            viewport.offset = viewport.clampOffset(viewport.offset)
        }
        updateTotals()
        init = true
        layoutVersion++
        onLayoutApplied?.invoke()
        if (notify) {
            updateVisibleNow(true)
        }
        invalidateView()
    }

    private fun captureAnchor(): Anchor? {
        if (!init || docWidth <= 0f || docHeight <= 0f || pages.isEmpty()) {
            return null
        }
        val rect = viewport.docRect
        var bestPage: Page? = null
        var bestArea = 0f
        for (page in pages) {
            val area = overlapArea(page.baseRect, rect)
            if (area > bestArea) {
                bestArea = area
                bestPage = page
            }
        }
        val page = bestPage ?: pages.first()
        if (page.baseRect.width <= 0f || page.baseRect.height <= 0f) {
            return null
        }
        val fx = ((rect.left - page.baseRect.left) / page.baseRect.width).coerceIn(0f, 1f)
        val fy = ((rect.top - page.baseRect.top) / page.baseRect.height).coerceIn(0f, 1f)
        val docPoint = Offset(
            page.baseRect.left + fx * page.baseRect.width,
            page.baseRect.top + fy * page.baseRect.height
        )
        return Anchor(page.index, fx, fy, viewport.toScreen(docPoint))
    }

    private fun applyAnchor(anchor: Anchor) {
        val page = pages.getOrNull(anchor.index) ?: return
        if (page.baseRect.width <= 0f || page.baseRect.height <= 0f) {
            return
        }
        val docX = page.baseRect.left + anchor.fx * page.baseRect.width
        val docY = page.baseRect.top + anchor.fy * page.baseRect.height
        viewport.offset = viewport.clampOffset(
            Offset(
                anchor.screen.x - docX * viewport.zoom,
                anchor.screen.y - docY * viewport.zoom
            )
        )
    }

    private fun overlapArea(a: Rect, b: Rect): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) {
            return 0f
        }
        return (right - left) * (bottom - top)
    }

    private fun computeRects() {
        val viewWidth = viewSize.width.toFloat()
        val viewHeight = viewSize.height.toFloat()

        if (fitPageToViewport && pages.isNotEmpty()) {
            // 单页模式：等比适配视口并在视口中居中（类似 ViewPager 的 fitCenter）
            for (page in pages) {
                val scale = min(
                    viewWidth / page.geometry.width,
                    viewHeight / page.geometry.height
                )
                val pageWidth = page.geometry.width * scale
                val pageHeight = page.geometry.height * scale
                val left = (viewWidth - pageWidth) / 2f
                val top = (viewHeight - pageHeight) / 2f
                page.updateLayout(Rect(left, top, left + pageWidth, top + pageHeight))
            }
            docWidth = viewWidth
            docHeight = viewHeight
        } else if (columnCount > 1) {
            val columnWidth = viewWidth / columnCount
            var currentY = 0f
            var i = 0
            while (i < pages.size) {
                var rowHeight = 0f
                for (col in 0 until columnCount) {
                    val pageIndex = i + col
                    if (pageIndex >= pages.size) break
                    val page = pages[pageIndex]
                    val pageHeight = columnWidth * page.geometry.height / page.geometry.width
                    page.updateLayout(
                        Rect(
                            col * columnWidth,
                            currentY,
                            (col + 1) * columnWidth,
                            currentY + pageHeight
                        )
                    )
                    if (pageHeight > rowHeight) {
                        rowHeight = pageHeight
                    }
                }
                currentY += rowHeight
                i += columnCount
            }
            docWidth = viewWidth
            docHeight = currentY
        } else if (orientation == Vertical) {
            var currentY = 0f
            for (page in pages) {
                val pageHeight = viewWidth * page.geometry.height / page.geometry.width
                page.updateLayout(Rect(0f, currentY, viewWidth, currentY + pageHeight))
                currentY += pageHeight
            }
            docWidth = viewWidth
            docHeight = currentY
        } else {
            var currentX = 0f
            for (page in pages) {
                val pageWidth = viewHeight * page.geometry.width / page.geometry.height
                page.updateLayout(Rect(currentX, 0f, currentX + pageWidth, viewHeight))
                currentX += pageWidth
            }
            docWidth = currentX
            docHeight = viewHeight
        }

        viewport.viewSize = viewSize
        viewport.zoom = vZoom
        viewport.setContentSize(docWidth, docHeight)
    }

    private fun updateTotals() {
        totalWidth = docWidth * vZoom
        totalHeight = docHeight * vZoom
    }

    /**
     * 单页适配模式下，让缩放中心保持在视口中心所需的视口偏移。
     */
    private fun centeredViewportOffset(): Offset {
        return viewport.clampOffset(
            Offset(
                viewSize.width * (1f - vZoom) / 2f,
                viewSize.height * (1f - vZoom) / 2f
            )
        )
    }

    /**
     * 兼容旧调用：更新视口偏移（点击翻页/跳转）。
     * 统一委托给 [updateViewport]，与手势路径共用 clamp、totals、交互态与可见性刷新。
     */
    public fun updateOffset(newOffset: Offset) {
        if (!init) {
            // 还没布局时没有文档尺寸，clamp 会把偏移压成 0，先原样记录
            viewport.offset = newOffset
            return
        }
        updateViewport(vZoom, newOffset, request = true)
    }

    internal fun updateViewport(zoom: Float, offset: Offset, request: Boolean) {
        this.vZoom = zoom
        viewport.viewSize = viewSize
        viewport.zoom = zoom
        viewport.setContentSize(docWidth, docHeight)
        viewport.offset = viewport.clampOffset(offset)
        updateTotals()
        touchInteraction()

        if (request) {
            scheduleVisibleUpdate()
            return
        }
        // 每个 pointer event 不重复扫描：最多每 16ms 检查一次，且可见区域没有超出上次范围时直接跳过
        val now = System.currentTimeMillis()
        if (now - lastVisibleScanAt < 16L) {
            return
        }
        val visible = viewport.docRect
        val scanned = lastScannedVisible
        if (scanned == null ||
            visible.left < scanned.left || visible.top < scanned.top ||
            visible.right > scanned.right || visible.bottom > scanned.bottom
        ) {
            lastVisibleScanAt = now
            updateVisibleNow(false)
        }
    }

    private fun scheduleVisibleUpdate() {
        if (visibleUpdateScheduled || isShutdown) {
            return
        }
        visibleUpdateScheduled = true
        mainScope.launch {
            // 合并同一帧内的多次请求，避免在事件回调里同步做完整可见性/解码请求
            yield()
            visibleUpdateScheduled = false
            if (!isShutdown) {
                updateVisibleNow(true)
            }
        }
    }

    private fun updateVisibleNow(request: Boolean) {
        if (viewSize.width == 0 || viewSize.height == 0 || pages.isEmpty() || !init) {
            pageToRender = emptyList()
            wantedPagesRef.set(emptySet())
            lastScannedVisible = null
            return
        }
        if (request) {
            overlayZoom = vZoom
        }
        val visible = viewport.docRect
        lastScannedVisible = visible
        scanPages(visible, scanScratch)
        val pagesChanged = !samePages(scanScratch, pageToRender)

        // 捏合过程中页集合没变：只靠图层变换，不做额外工作
        if (!pagesChanged && !request) {
            return
        }

        // 预加载范围只在页集合变化时重算：避免每个 100ms tick 都分配集合、重建预取页
        if (pagesChanged || wantedPagesRef.get().isEmpty()) {
            // 预加载范围：可见区域按屏幕尺寸向四周扩展，保证翻页前相邻页的缩略图（底图）已就绪
            val preload = preloadRect(visible)
            scanPages(preload, preloadScratch)
            val retain = HashSet<Int>(preloadScratch.size)
            for (page in preloadScratch) {
                retain.add(page.index)
            }
            // 只有彻底离开预加载范围的页面才释放 tile 与缩略图
            val previousWanted = wantedPagesRef.get()
            if (previousWanted.isNotEmpty()) {
                for (index in previousWanted) {
                    if (!retain.contains(index)) {
                        pages.getOrNull(index)?.clearVisibleTiles()
                    }
                }
            }
            wantedPagesRef.set(retain)
        }

        // 预加载页先准备缩略图，翻页时能立刻作为底图显示，避免白屏。
        // requestThumbnail 内部有幂等判断，每次刷新都确认一次，切边重排后也能补上缩略图。
        for (page in preloadScratch) {
            page.requestThumbnail()
        }

        if (pagesChanged) {
            pageToRender = ArrayList(scanScratch)
            invalidateView()
        }

        // 只有真正可见的页面才请求分块解码与裁剪探测；平移中页集合变化时也需要补齐
        if (request || pagesChanged) {
            var tilesChanged = false
            for (page in scanScratch) {
                // 新增 tile 时仍要重录一次：新节点 bitmap 为 null，需要让 draw 先观察它，
                // 否则解码完成写 bitmap 时没有任何观察者，tile 不会出现。
                if (page.updateVisibleTiles(visible, vZoom, true)) {
                    tilesChanged = true
                }
                // 可见页提前加载链接，避免打开文档或刚翻到时链接不显示
                page.ensureLinks()
            }
            if (tilesChanged) {
                invalidateView()
            }
        }
    }

    /**
     * 以可见区域为中心，按预加载屏数向四周扩展，得到预加载范围（文档空间）。
     */
    private fun preloadRect(visible: Rect): Rect {
        if (preloadScreens <= 0f || vZoom <= 0f) {
            return visible
        }
        val marginX = viewSize.width / vZoom * preloadScreens
        val marginY = viewSize.height / vZoom * preloadScreens
        return Rect(
            visible.left - marginX,
            visible.top - marginY,
            visible.right + marginX,
            visible.bottom + marginY
        )
    }

    private fun samePages(scanned: List<Page>, current: List<Page>): Boolean {
        if (scanned.size != current.size) {
            return false
        }
        for (i in scanned.indices) {
            if (scanned[i].index != current[i].index) {
                return false
            }
        }
        return true
    }

    internal fun isPageWanted(pageIndex: Int): Boolean {
        return wantedPagesRef.get().contains(pageIndex)
    }

    private fun scanPages(rect: Rect, out: MutableList<Page>) {
        out.clear()
        if (pages.isEmpty()) {
            return
        }
        if (columnCount > 1) {
            for (page in pages) {
                val base = page.baseRect
                if (base.right > rect.left && base.left < rect.right &&
                    base.bottom > rect.top && base.top < rect.bottom
                ) {
                    out.add(page)
                }
            }
            return
        }
        val vertical = orientation == Vertical
        var low = 0
        var high = pages.size - 1
        var first = pages.size
        if (vertical) {
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (pages[mid].baseRect.top >= rect.top) {
                    first = mid
                    high = mid - 1
                } else {
                    low = mid + 1
                }
            }
            if (first >= pages.size) {
                first = pages.size - 1
            }
            var i = first
            while (i > 0 && pages[i - 1].baseRect.bottom > rect.top) {
                i--
            }
            while (i < pages.size && pages[i].baseRect.top < rect.bottom) {
                val page = pages[i]
                val base = page.baseRect
                if (base.bottom > rect.top && base.right > rect.left && base.left < rect.right) {
                    out.add(page)
                }
                i++
            }
            return
        }

        while (low <= high) {
            val mid = (low + high) ushr 1
            if (pages[mid].baseRect.left >= rect.left) {
                first = mid
                high = mid - 1
            } else {
                low = mid + 1
            }
        }
        if (first >= pages.size) {
            first = pages.size - 1
        }
        var i = first
        while (i > 0 && pages[i - 1].baseRect.right > rect.left) {
            i--
        }
        while (i < pages.size && pages[i].baseRect.left < rect.right) {
            val page = pages[i]
            val base = page.baseRect
            if (base.right > rect.left && base.bottom > rect.top && base.top < rect.bottom) {
                out.add(page)
            }
            i++
        }
    }

    public fun firstVisiblePageIndex(): Int {
        return pageToRender.firstOrNull()?.index ?: 0
    }

    public fun offsetForDoc(doc: Offset): Offset {
        viewport.setContentSize(docWidth, docHeight)
        return viewport.clampOffset(
            Offset(-doc.x * viewport.zoom, -doc.y * viewport.zoom)
        )
    }

    /**
     * 根据候选视口偏移计算该状态下首个可见页面的索引（与 [firstVisiblePageIndex] 语义一致）。
     *
     * 恢复阅读进度时用来校验"偏移量换算出的页码"是否和保存的页码一致：
     * 偏移量是文档坐标系下的绝对像素，依赖视口尺寸、屏幕方向、缩放、列数、切边等，
     * 只要其中任一条件与保存时不同，换算出的页码就可能与保存的页码不符。
     */
    public fun pageIndexAtViewportOffset(offset: Offset): Int {
        if (pages.isEmpty()) {
            return 0
        }
        val zoom = if (viewport.zoom > 0f) viewport.zoom else 1f
        val docLeft = -offset.x / zoom
        val docTop = -offset.y / zoom
        val docRight = docLeft + viewport.viewSize.width / zoom
        val docBottom = docTop + viewport.viewSize.height / zoom
        for (page in pages) {
            val base = page.baseRect
            if (base.right > docLeft && base.left < docRight &&
                base.bottom > docTop && base.top < docBottom
            ) {
                return page.index
            }
        }
        return 0
    }

    /**
     * 以页面为基准恢复位置：先定位到页面左上角，再叠加页面内偏移量。
     * 页面内偏移量是文档空间下相对页面左上角的像素偏移，恢复时随页面布局一起适配。
     */
    public fun offsetForPageAt(pageIndex: Int, pageOffsetX: Long, pageOffsetY: Long): Offset {
        val page = pages.getOrNull(pageIndex) ?: return viewport.offset
        viewport.setContentSize(docWidth, docHeight)
        val docX = page.baseRect.left + pageOffsetX
        val docY = page.baseRect.top + pageOffsetY
        return viewport.clampOffset(
            Offset(-docX * viewport.zoom, -docY * viewport.zoom)
        )
    }

    public fun offsetForPage(pageIndex: Int, originalY: Float? = null): Offset {
        val page = pages.getOrNull(pageIndex) ?: return viewport.offset
        viewport.setContentSize(docWidth, docHeight)
        val vertical = orientation == Vertical || columnCount > 1
        val docX: Float
        val docY: Float
        if (vertical) {
            docX = if (columnCount > 1) page.baseRect.left else 0f
            docY = if (originalY != null) {
                page.geometry.originalToDocY(originalY, page.baseRect)
            } else {
                page.baseRect.top
            }
        } else {
            docX = page.baseRect.left
            docY = 0f
        }
        return viewport.clampOffset(
            Offset(-docX * viewport.zoom, -docY * viewport.zoom)
        )
    }

    public fun drawVisiblePages(canvas: Canvas) {
        val list = pageToRender
        for (page in list) {
            page.drawTiles(canvas)
        }
    }

    /**
     * 切边探测完成。缩略图解码会顺带探测切边，启动后的后台批量任务也走这里。
     */
    internal fun onCropProbeFinished(page: Page, success: Boolean, fromThumbnail: Boolean) {
        if (isShutdown || !cropEnabled || cropMode != CropMode.AUTO || !success) {
            return
        }
        page.cropProbed = true
        page.aPage.applyCropMode(cropMode)
        val newGeometry = PageGeometry(
            page.aPage.width,
            page.aPage.height,
            page.aPage.cropBounds?.toComponentRect(),
            cropEnabled
        )
        if (newGeometry != page.geometry) {
            // 缩略图已经按新切边渲染好了（可能还在解码中），更新几何时保留它，避免再白屏一次
            page.updateGeometry(newGeometry, keepThumbnail = true)
            if (fromThumbnail) {
                // 可见页的缩略图已经解码完，立即重排，避免先用旧矩形短暂拉伸
                relayout()
            } else {
                pendingCropPages.add(page.index)
                scheduleCropRelayout()
            }
            return
        }
        if (isPageWanted(page.index)) {
            // 没有切边需求：几何没变，但之前挂起的 tile 现在可以请求了
            if (page.updateVisibleTiles(viewport.docRect, vZoom, true)) {
                invalidateView()
            }
        }
    }

    private fun scheduleCropRelayout() {
        if (cropRelayoutScheduled) {
            return
        }
        cropRelayoutScheduled = true
        mainScope.launch {
            delay(50)
            cropRelayoutScheduled = false
            applyPendingCropResults()
        }
    }

    private fun applyPendingCropResults() {
        if (isShutdown) {
            pendingCropPages.clear()
            return
        }
        if (System.currentTimeMillis() - lastInteractionAt < INTERACTION_HOLD_MS) {
            if (!cropRelayoutScheduled) {
                cropRelayoutScheduled = true
                mainScope.launch {
                    delay(120)
                    cropRelayoutScheduled = false
                    applyPendingCropResults()
                }
            }
            return
        }
        val hadPending = pendingCropPages.isNotEmpty()
        var changed = false
        for (index in pendingCropPages) {
            val page = pages.getOrNull(index) ?: continue
            page.aPage.applyCropMode(cropMode)
            val geometry = PageGeometry(
                page.aPage.width,
                page.aPage.height,
                page.aPage.cropBounds?.toComponentRect(),
                cropEnabled
            )
            if (geometry != page.geometry) {
                page.updateGeometry(geometry)
                changed = true
            }
        }
        pendingCropPages.clear()
        if (changed || hadPending) {
            relayout()
        }
    }

    /**
     * 覆盖层与内容层共用同一个缩放图层，坐标全部是文档空间。
     */
    public fun drawOverlay(canvas: Canvas) {
        fillPaint.style = Paint.Style.FILL
        for (page in pageToRender) {
            drawLinks(canvas, page)
            drawTextSelection(canvas, page)
            drawSearchHighlight(canvas, page)
            drawSpeakingIndicator(canvas, page)
            drawAnnotations(canvas, page)
            drawSeparator(canvas, page)
        }
    }

    private fun drawColorRect(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        fillPaint.color = color
        canvas.drawRect(left, top, right, bottom, fillPaint)
    }

    private fun drawLinks(canvas: Canvas, page: Page) {
        if (page.links.isEmpty()) return
        val geometry = page.geometry
        for (link in page.links) {
            val bbox = link.bbox ?: continue
            if (bbox.right <= geometry.left || bbox.left >= geometry.left + geometry.width ||
                bbox.bottom <= geometry.top || bbox.top >= geometry.top + geometry.height
            ) {
                continue
            }
            val rect = geometry.originalRectToDoc(bbox, page.baseRect)
            val linkColor = if (link.linkType == Hyperlink.LINKTYPE_URL) {
                0x66336EE5
            } else {
                0x40FFA500
            }
            drawColorRect(canvas, rect.left, rect.top, rect.right, rect.bottom, linkColor)
        }
    }

    private fun drawTextSelection(canvas: Canvas, page: Page) {
        val selection = page.currentSelection ?: return
        val selector = textSelector ?: return
        fillPaint.color = 0x6633B5E5
        selection.quads.forEach { quad ->
            val docQuad = selector.quadToScreenQuad(quad) { x, y ->
                page.geometry.originalToDoc(x, y, page.baseRect)
            }
            val path = Path().apply {
                moveTo(docQuad.ul.x, docQuad.ul.y)
                lineTo(docQuad.ur.x, docQuad.ur.y)
                lineTo(docQuad.lr.x, docQuad.lr.y)
                lineTo(docQuad.ll.x, docQuad.ll.y)
                close()
            }
            canvas.drawPath(path, fillPaint)
        }
    }

    private fun drawSearchHighlight(canvas: Canvas, page: Page) {
        val quads = searchHighlightQuads[page.index] ?: return
        val normalColor = 0x55FFFF00
        quads.forEach { quad ->
            drawScreenQuad(canvas, page, quad, normalColor)
        }
        if (currentSearchPageIndex == page.index) {
            val current = currentSearchQuads.ifEmpty { quads.take(1) }
            current.forEach { quad ->
                drawScreenQuad(canvas, page, quad, 0x88FFA500.toInt())
            }
        }
    }

    private fun drawScreenQuad(canvas: Canvas, page: Page, quad: DocQuad, color: Int) {
        val geometry = page.geometry
        val base = page.baseRect
        val ul = geometry.originalToDoc(quad.ul.x, quad.ul.y, base)
        val ur = geometry.originalToDoc(quad.ur.x, quad.ur.y, base)
        val ll = geometry.originalToDoc(quad.ll.x, quad.ll.y, base)
        val lr = geometry.originalToDoc(quad.lr.x, quad.lr.y, base)
        val left = minOf(ul.x, ur.x, ll.x, lr.x)
        val top = minOf(ul.y, ur.y, ll.y, lr.y)
        val right = maxOf(ul.x, ur.x, ll.x, lr.x)
        val bottom = maxOf(ul.y, ur.y, ll.y, lr.y)
        drawColorRect(canvas, left, top, right, bottom, color)
    }

    private fun drawSpeakingIndicator(canvas: Canvas, page: Page) {
        val speakingPage = speakingPageIndex
        if (speakingPage != null && speakingPage == page.index) {
            strokePaint.color = Color.RED
            strokePaint.strokeWidth = 8f / overlayZoom
            canvas.drawRect(
                page.baseRect.left,
                page.baseRect.top,
                page.baseRect.right,
                page.baseRect.bottom,
                strokePaint
            )
        }
    }

    private fun drawAnnotations(canvas: Canvas, page: Page) {
        annotationManager.annotations[page.index]?.forEach { anno ->
            drawAnnotationPath(canvas, page, anno)
        }
        activeDrawingAnno?.let { (index, anno) ->
            if (index == page.index) {
                drawAnnotationPath(canvas, page, anno)
            }
        }
    }

    private fun drawAnnotationPath(canvas: Canvas, page: Page, anno: AnnotationPath) {
        if (anno.points.size < 2) return
        strokePaint.color = anno.config.color
        strokePaint.strokeWidth = anno.config.strokeWidth / overlayZoom
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(docPathFor(page, anno), strokePaint)
    }

    private fun docPathFor(page: Page, anno: AnnotationPath): Path {
        val base = page.baseRect
        val path = Path()
        anno.points.forEachIndexed { i, rel ->
            val x = base.left + rel.x * base.width
            val y = base.top + rel.y * base.height
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        return path
    }

    private fun drawSeparator(canvas: Canvas, page: Page) {
        val color = 0xFF999999.toInt()
        val thickness = 2f / overlayZoom
        val base = page.baseRect
        if (orientation == Vertical || columnCount > 1) {
            drawColorRect(canvas, base.left, base.bottom - thickness, base.left + base.width / 4, base.bottom, color)
        } else {
            drawColorRect(canvas, base.right - thickness, base.top, base.right, base.top + base.height / 4, color)
        }
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    public fun handleClick(docX: Float, docY: Float): Boolean {
        val point = Offset(docX, docY)
        for (page in pageToRender) {
            if (!page.baseRect.contains(point)) {
                continue
            }
            page.ensureLinks()
            val link = page.findLinkAtPoint(docX, docY)
            return if (link != null) handleLink(link) else false
        }
        return false
    }

    private fun handleLink(link: Hyperlink): Boolean {
        return when (link.linkType) {
            Hyperlink.LINKTYPE_PAGE -> {
                if (link.page >= 0 && link.page < pages.size) {
                    onPageLinkClick?.invoke(link.page)
                    true
                } else {
                    false
                }
            }

            Hyperlink.LINKTYPE_URL -> {
                if (!link.url.isNullOrEmpty()) {
                    onUrlLinkClick?.invoke(link.url!!)
                    true
                } else {
                    false
                }
            }

            else -> false
        }
    }

    public companion object {
        // 最后一次交互后，切边重排延迟的时长，避开拖动/缩放手势
        private const val INTERACTION_HOLD_MS: Long = 300L

        public fun isVisible(viewSize: IntSize, offset: Offset, bounds: Rect, page: Int): Boolean {
            val visibleRect = Rect(
                left = -offset.x,
                top = -offset.y,
                right = viewSize.width - offset.x,
                bottom = viewSize.height - offset.y
            )
            return bounds.overlaps(visibleRect)
        }
    }
}
