package com.archko.reader.pdf.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.DrawType
import cn.archko.pdf.core.entity.PathConfig
import cn.archko.pdf.core.utils.ColorUtil
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.Hyperlink
import com.archko.reader.pdf.util.HyperLinkUtils
import com.archko.reader.pdf.util.Logger
import com.archko.reader.pdf.util.ViewUtils
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val MAX_ZOOM = 30f
private const val TILE_REFRESH_INTERVAL_MS = 32L

// OverScroller 默认摩擦系数约为 0.015，降低后 fling 滑行更久、惯性更强
private const val FLING_FRICTION = 0.005f
// 适当放大 fling 初速度，让长距离滚动更接近 iOS 的惯性手感
private const val FLING_VELOCITY_SCALE = 1.15f

/**
 * Android View 实现的文档视图
 */
class DocumentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val VERTICAL = Vertical
        const val HORIZONTAL = Horizontal
        const val DOUBLE_PAGE = DoublePage
    }

    private var pageViewState: PageViewState? = null
    private var decoder: ImageDecoder? = null
    private var textSelector: TextSelector? = null
    private var annotationManager: AnnotationManager? = null
    private var currentPath: String = ""

    private var vZoom = 1f
    private var orientation = Vertical
    private var columnCount = 1
    private var gestureMode = GestureMode.VIEW
    private var pathConfig: PathConfig = PathConfig()
    private var colorFilter: ColorFilter? = null

    private var selectedPage: Page? = null
    private var activeHandle: SelectedHandle? = null
    private var isSelectingNew = false
    private var downScreen = Offset.Zero
    private var downDoc = Offset.Zero
    private var downPage: Page? = null

    private var drawingPageIndex = -1
    private val drawingPoints = ArrayList<Offset>()
    private var isDrawing = false

    private val overScroller = OverScroller(context).apply {
        setFriction(FLING_FRICTION)
    }
    private var lastTileRefreshAt = 0L
    private var dragging = false
    private var flinging = false
    private var lastNotifiedPage = -1

    private var pendingPosition = false
    private var pendingPage: Int? = null
    private var pendingPageOffsetX: Long? = null
    private var pendingPageOffsetY: Long? = null
    private var pendingScrollX: Long = 0L
    private var pendingScrollY: Long = 0L
    private var pendingZoom = 1f
    private var pendingOrientation = Vertical
    private var pendingCropMode = CropMode.NONE
    private var pendingReflow = 0L

    private var selectionPopup: PopupWindow? = null
    private var selectedText = ""

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val tapPageKeepPx = 16f * density

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2F80ED.toInt()
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = 0xCCFFFFFF.toInt()
    }
    private val handleLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        color = 0xFF2F80ED.toInt()
    }

    var onPageChanged: ((page: Int) -> Unit)? = null
    var onSingleTap: ((MotionEvent) -> Boolean)? = null
    var onDoubleTapToolbar: (() -> Unit)? = null
    var onTapNonPageArea: ((pageIndex: Int) -> Unit)? = null
    var onSaveDocument: ((
        page: Int,
        pageCount: Int,
        zoom: Double,
        scrollX: Long,
        scrollY: Long,
        scrollOri: Long,
        reflow: Long,
        crop: Long,
        pageOffsetX: Long,
        pageOffsetY: Long
    ) -> Unit)? = null
    var onCloseDocument: (() -> Unit)? = null
    var docViewListener: DocViewListener? = null

    private var reflowValue = 0L

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            overScroller.forceFinished(true)
            flinging = false
            pageViewState?.beginInteraction()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val pvs = pageViewState ?: return false
            if (detector.scaleFactor == 1f) return false
            val newZoom = (vZoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
            if (newZoom == vZoom) return false
            val focus = Offset(detector.focusX, detector.focusY)
            val content = pvs.viewport.toDoc(focus)
            val newOffset = Offset(
                focus.x - content.x * newZoom,
                focus.y - content.y * newZoom
            )
            vZoom = newZoom
            pvs.updateViewport(newZoom, newOffset, false)
            invalidate()
            notifyPageIfChanged()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            val pvs = pageViewState ?: return
            pvs.updateViewport(vZoom, pvs.viewOffset, true)
            pvs.endInteraction()
            invalidate()
            notifyPageIfChanged()
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            val pvs = pageViewState ?: return false
            flinging = false
            overScroller.forceFinished(true)
            pvs.beginInteraction()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (gestureMode != GestureMode.VIEW) return false
            val pvs = pageViewState ?: return false
            if (scaleDetector.isInProgress) return false
            dragging = true
            val newOffset = Offset(
                pvs.viewOffset.x - distanceX,
                pvs.viewOffset.y - distanceY
            )
            val now = System.currentTimeMillis()
            val requestTiles = now - lastTileRefreshAt >= TILE_REFRESH_INTERVAL_MS
            if (requestTiles) {
                lastTileRefreshAt = now
            }
            pvs.updateViewport(vZoom, newOffset, requestTiles)
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (gestureMode != GestureMode.VIEW) return false
            if (scaleDetector.isInProgress) return false
            startFling(velocityX, velocityY)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (gestureMode != GestureMode.VIEW) return true
            handleSingleTap(e)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (gestureMode != GestureMode.VIEW) return true
            if (isSearchActive()) return true
            val page = getCurrentPage()
            docViewListener?.onDoubleTap(e, page)
            onDoubleTapToolbar?.invoke()
            return true
        }
    })

    private enum class SelectedHandle {
        START,
        END
    }

    private data class SelectionScreenGeometry(
        val bounds: Rect,
        val startHandle: Offset,
        val endHandle: Offset
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pvs = pageViewState ?: return
        if (w > 0 && h > 0) {
            pvs.updateViewSize(IntSize(w, h), vZoom, orientation)
            if (pendingPosition) {
                applyPendingPosition()
            }
            invalidate()
            notifyPageIfChanged()
        }
    }

    /**
     * 绑定文档数据，对应 KReader 的 rememberDocumentViewState + DocumentViewEffects。
     */
    fun setDocument(
        list: MutableList<APage>,
        decoder: ImageDecoder,
        annotationManager: AnnotationManager,
        currentPath: String,
        initialOrientation: Int,
        cropMode: Int,
        columnCount: Int = 1,
        initialZoom: Double = 1.0,
        initialScrollX: Long = 0L,
        initialScrollY: Long = 0L,
        initialPage: Int? = null,
        initialPageOffsetX: Long? = null,
        initialPageOffsetY: Long? = null,
        speakingPageIndex: Int? = null,
        closeDecoderOnShutdown: Boolean = true,
        reflow: Long = 0L
    ) {
        release()
        this.decoder = decoder
        this.annotationManager = annotationManager
        this.currentPath = currentPath
        this.columnCount = columnCount.coerceAtLeast(1)
        this.vZoom = initialZoom.toFloat().coerceIn(1f, MAX_ZOOM)
        this.orientation = initialOrientation
        this.reflowValue = reflow
        this.pendingPosition = true
        this.pendingPage = initialPage
        this.pendingPageOffsetX = initialPageOffsetX
        this.pendingPageOffsetY = initialPageOffsetY
        this.pendingScrollX = initialScrollX
        this.pendingScrollY = initialScrollY
        this.pendingZoom = this.vZoom
        this.pendingOrientation = initialOrientation
        this.pendingCropMode = cropMode

        val selector = createTextSelector(currentPath) { pageIndex ->
            val structuredText = decoder.getStructuredText(pageIndex)
            if (structuredText != null) {
                createStructuredTextImpl(currentPath, structuredText)
            } else {
                null
            }
        }
        this.textSelector = selector

        val pvs = PageViewState(
            list = list,
            state = decoder,
            annotationManager = annotationManager,
            orientation = initialOrientation,
            cropMode = cropMode,
            columnCount = this.columnCount,
            textSelector = selector,
            closeDecoderOnShutdown = closeDecoderOnShutdown
        ).also { state ->
            state.onInvalidate = { postInvalidateOnAnimation() }
            state.onPageLinkClick = { pageIndex ->
                goToPage(pageIndex)
            }
            state.onUrlLinkClick = { url ->
                HyperLinkUtils.openSystemBrowser(url)
            }
            state.onInteractionStart = {
                hideSelectionPopup()
            }
            state.updateSpeakingPageIndex(speakingPageIndex)
        }
        pageViewState = pvs

        if (width > 0 && height > 0) {
            pvs.updateViewSize(IntSize(width, height), vZoom, orientation)
            applyPendingPosition()
        }
        if (colorFilter != null) {
            pvs.setColorFilter(colorFilter)
        }
        lastNotifiedPage = -1
        notifyPageIfChanged()
        invalidate()
    }

    private fun applyPendingPosition() {
        val pvs = pageViewState ?: return
        if (!pendingPosition || !pvs.init) return
        val page = pendingPage
        val offset = if (page != null) {
            val ox = pendingPageOffsetX
            val oy = pendingPageOffsetY
            if (ox != null && oy != null) {
                pvs.offsetForPageAt(page, ox, oy)
            } else {
                pvs.offsetForPage(page)
            }
        } else if (pendingScrollX != 0L || pendingScrollY != 0L) {
            pvs.offsetForDoc(Offset(pendingScrollX.toFloat(), pendingScrollY.toFloat()))
        } else {
            pvs.viewOffset
        }
        pvs.updateOffset(offset)
        pendingPosition = false
    }

    fun release() {
        hideSelectionPopup()
        clearSelectionState()
        val pvs = pageViewState
        pageViewState = null
        if (pvs != null) {
            pvs.shutdown()
        }
        decoder = null
        textSelector = null
        annotationManager = null
    }

    fun shutdown() {
        saveDocumentState()
        onCloseDocument?.invoke()
        release()
    }

    fun saveDocumentState() {
        val pvs = pageViewState ?: return
        val pageCount = pvs.list.size
        if (pageCount == 0) return
        val currentPage = pvs.firstVisiblePageIndex()
        val zoom = vZoom.toDouble()
        val offset = pvs.viewOffset
        val docX = -offset.x / vZoom
        val docY = -offset.y / vZoom
        val page = pvs.pages.getOrNull(currentPage)
        val pageOffsetX = if (page != null) (docX - page.baseRect.left).toLong() else 0L
        val pageOffsetY = if (page != null) (docY - page.baseRect.top).toLong() else 0L
        onSaveDocument?.invoke(
            currentPage,
            pageCount,
            zoom,
            docX.toLong(),
            docY.toLong(),
            orientation.toLong(),
            reflowValue,
            pvs.getCropMode().toLong(),
            pageOffsetX,
            pageOffsetY
        )
    }

    override fun onDetachedFromWindow() {
        hideSelectionPopup()
        saveDocumentState()
        super.onDetachedFromWindow()
    }

    fun getPageViewState(): PageViewState? = pageViewState

    fun getCurrentPage(): Int {
        return pageViewState?.firstVisiblePageIndex() ?: 0
    }

    fun getPageCount(): Int {
        return pageViewState?.list?.size ?: 0
    }

    fun getZoom(): Float = vZoom

    fun getOriention(): Int = orientation

    fun getOrientation(): Int = orientation

    fun getCurrentPageOffsetX(): Int {
        val pvs = pageViewState ?: return 0
        val page = pvs.pages.getOrNull(pvs.firstVisiblePageIndex()) ?: return 0
        val docX = -pvs.viewOffset.x / vZoom
        return (docX - page.baseRect.left).roundToInt().coerceAtLeast(0)
    }

    fun getCurrentPageOffsetY(): Int {
        val pvs = pageViewState ?: return 0
        val page = pvs.pages.getOrNull(pvs.firstVisiblePageIndex()) ?: return 0
        val docY = -pvs.viewOffset.y / vZoom
        return (docY - page.baseRect.top).roundToInt().coerceAtLeast(0)
    }

    fun getDocumentScrollX(): Int {
        val pvs = pageViewState ?: return 0
        return (-pvs.viewOffset.x / vZoom).roundToInt()
    }

    fun getDocumentScrollY(): Int {
        val pvs = pageViewState ?: return 0
        return (-pvs.viewOffset.y / vZoom).roundToInt()
    }

    fun getViewportOffset(): Offset = pageViewState?.viewOffset ?: Offset.Zero

    fun getReadingProgress(): Float = pageViewState?.visibleProgress() ?: 0f

    fun goToPage(page: Int) {
        val pvs = pageViewState ?: run {
            pendingPage = page
            pendingPageOffsetX = null
            pendingPageOffsetY = null
            return
        }
        if (!pvs.init) {
            pendingPage = page
            pendingPageOffsetX = null
            pendingPageOffsetY = null
            pendingPosition = true
            return
        }
        pvs.updateOffset(pvs.offsetForPage(page))
        invalidate()
        notifyPageIfChanged()
    }

    fun goToPage(page: Int, pageOffsetX: Int, pageOffsetY: Int) {
        val pvs = pageViewState ?: run {
            pendingPage = page
            pendingPageOffsetX = pageOffsetX.toLong()
            pendingPageOffsetY = pageOffsetY.toLong()
            return
        }
        if (!pvs.init) {
            pendingPage = page
            pendingPageOffsetX = pageOffsetX.toLong()
            pendingPageOffsetY = pageOffsetY.toLong()
            pendingPosition = true
            return
        }
        pvs.updateOffset(pvs.offsetForPageAt(page, pageOffsetX.toLong(), pageOffsetY.toLong()))
        invalidate()
        notifyPageIfChanged()
    }

    fun scrollPage(width: Int, height: Int) {
        val pvs = pageViewState ?: return
        overScroller.forceFinished(true)
        flinging = false
        val offset = pvs.viewOffset
        overScroller.startScroll(
            offset.x.roundToInt(),
            offset.y.roundToInt(),
            -width,
            -height,
            300
        )
        postInvalidateOnAnimation()
    }

    fun cancelFling() {
        overScroller.forceFinished(true)
        flinging = false
    }

    fun setOriention(orientation: Int) {
        if (this.orientation == orientation) return
        val pvs = pageViewState ?: run {
            this.orientation = orientation
            return
        }
        val page = getCurrentPage()
        val offsetX = getCurrentPageOffsetX()
        val offsetY = getCurrentPageOffsetY()
        this.orientation = orientation
        vZoom = 1f
        pvs.updateViewSize(IntSize(width, height), vZoom, orientation)
        if (pvs.init) {
            pvs.updateOffset(pvs.offsetForPageAt(page, offsetX.toLong(), offsetY.toLong()))
        }
        invalidate()
        notifyPageIfChanged()
    }

    fun setTwoColumn(twoColumn: Boolean) {
        val count = if (twoColumn) 2 else 1
        if (columnCount == count) return
        columnCount = count
        pageViewState?.updateColumnCount(count)
        invalidate()
        notifyPageIfChanged()
    }

    fun isTwoColumn(): Boolean = columnCount > 1

    fun setCropMode(cropMode: Int) {
        pageViewState?.setCropMode(cropMode)
        invalidate()
    }

    fun applyManualCrop(rect: Rect?, sameParityPageIndex: Int? = null) {
        val pvs = pageViewState ?: return
        if (rect == null) {
            pvs.setCropMode(CropMode.NONE)
        } else {
            pvs.setCropMode(CropMode.MANUAL)
            pvs.applyManualCrop(rect, sameParityPageIndex)
        }
        invalidate()
        notifyPageIfChanged()
    }

    fun setSelection(selection: Boolean) {
        val newMode = if (selection) GestureMode.SELECTION else GestureMode.VIEW
        if (gestureMode == newMode) return
        clearSelectionState()
        gestureMode = newMode
        invalidate()
    }

    fun setDraw(draw: Boolean) {
        val newMode = if (draw) GestureMode.DRAW else GestureMode.VIEW
        if (gestureMode == newMode) return
        clearSelectionState()
        resetDrawingState()
        gestureMode = newMode
        invalidate()
    }

    fun setDrawConfig(pathConfig: PathConfig) {
        this.pathConfig = pathConfig
    }

    fun setAnnotationManager(annotationManager: AnnotationManager) {
        this.annotationManager = annotationManager
        pageViewState?.annotationManager?.let { }
    }

    fun setSpeakingPage(speakingPage: Int) {
        pageViewState?.updateSpeakingPageIndex(if (speakingPage >= 0) speakingPage else null)
        invalidate()
    }

    fun setSpeakingPageIndex(speakingPageIndex: Int?) {
        pageViewState?.updateSpeakingPageIndex(speakingPageIndex)
        invalidate()
    }

    fun setFilter(colorMode: Int) {
        val colorMatrix = ColorUtil.getColorMode(colorMode)
        colorFilter = if (colorMatrix == null) {
            null
        } else {
            android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(colorMatrix))
        }
        pageViewState?.setColorFilter(colorFilter)
        invalidate()
    }

    fun setSearchResult(searchResults: List<SearchResult>) {
        this.searchResults = searchResults
        this.currentSearchIndex = if (searchResults.isNotEmpty()) 0 else -1
        updateSearchHighlight()
    }

    fun clearSearch() {
        searchResults = emptyList()
        currentSearchIndex = -1
        pageViewState?.clearSearchHighlight()
        invalidate()
    }

    fun next(string: String? = null) {
        if (searchResults.isEmpty()) return
        currentSearchIndex = (currentSearchIndex + 1).coerceAtMost(searchResults.size - 1)
        val result = searchResults[currentSearchIndex]
        goToPage(result.pageIndex)
        updateSearchHighlight()
    }

    fun prev(string: String? = null) {
        if (searchResults.isEmpty()) return
        currentSearchIndex = (currentSearchIndex - 1).coerceAtLeast(0)
        val result = searchResults[currentSearchIndex]
        goToPage(result.pageIndex)
        updateSearchHighlight()
    }

    private var searchResults: List<SearchResult> = emptyList()
    private var currentSearchIndex = -1

    private fun updateSearchHighlight() {
        val pvs = pageViewState ?: return
        if (searchResults.isEmpty()) {
            pvs.clearSearchHighlight()
            invalidate()
            return
        }
        val map = HashMap<Int, MutableList<com.archko.reader.pdf.entity.DocQuad>>()
        for (result in searchResults) {
            map.getOrPut(result.pageIndex) { mutableListOf() }.addAll(result.quads)
        }
        val current = searchResults.getOrNull(currentSearchIndex)
        pvs.updateSearchHighlight(
            map,
            current?.pageIndex,
            currentSearchIndex,
            current?.quads ?: emptyList()
        )
        invalidate()
    }

    fun reloadPages(newPages: List<APage>, progress: Float): Int {
        val pvs = pageViewState ?: return 0
        val target = pvs.reloadPages(newPages, progress)
        invalidate()
        notifyPageIfChanged()
        return target
    }

    private fun notifyPageIfChanged() {
        val page = getCurrentPage()
        if (page != lastNotifiedPage) {
            lastNotifiedPage = page
            docViewListener?.setCurrentPage(page)
            onPageChanged?.invoke(page)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pvs = pageViewState ?: return
        val offset = pvs.viewOffset
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.translate(offset.x, offset.y)
        canvas.scale(vZoom, vZoom)
        pvs.drawVisiblePages(canvas)
        pvs.drawOverlay(canvas)
        canvas.restore()

        if (gestureMode == GestureMode.SELECTION) {
            drawSelectionHandles(canvas)
        }
    }

    override fun computeScroll() {
        val pvs = pageViewState ?: return
        if (overScroller.computeScrollOffset()) {
            val now = System.currentTimeMillis()
            val requestTiles = now - lastTileRefreshAt >= TILE_REFRESH_INTERVAL_MS
            if (requestTiles) {
                lastTileRefreshAt = now
            }
            pvs.updateViewport(
                vZoom,
                Offset(overScroller.currX.toFloat(), overScroller.currY.toFloat()),
                requestTiles
            )
            postInvalidateOnAnimation()
            notifyPageIfChanged()
        } else if (flinging) {
            flinging = false
            pvs.updateViewport(vZoom, pvs.viewOffset, true)
            invalidate()
            notifyPageIfChanged()
        }
    }

    private fun startFling(offsetVelocityX: Float, offsetVelocityY: Float) {
        val pvs = pageViewState ?: return
        val zoom = vZoom
        val scaledW = pvs.viewport.scaledWidth
        val scaledH = pvs.viewport.scaledHeight
        val maxX = 0
        val minX = if (scaledW > width) (width - scaledW).roundToInt() else 0
        val maxY = 0
        val minY = if (scaledH > height) (height - scaledH).roundToInt() else 0
        val offset = pvs.viewOffset
        overScroller.fling(
            offset.x.roundToInt(),
            offset.y.roundToInt(),
            (offsetVelocityX * FLING_VELOCITY_SCALE).roundToInt(),
            (offsetVelocityY * FLING_VELOCITY_SCALE).roundToInt(),
            minX,
            maxX,
            minY,
            maxY
        )
        flinging = true
        postInvalidateOnAnimation()
    }

    private fun updateOffset(newOffset: Offset, requestTiles: Boolean) {
        val pvs = pageViewState ?: return
        val now = System.currentTimeMillis()
        val request = requestTiles && now - lastTileRefreshAt >= TILE_REFRESH_INTERVAL_MS
        if (request) lastTileRefreshAt = now
        pvs.updateViewport(vZoom, newOffset, request)
        invalidate()
        notifyPageIfChanged()
    }

    private fun handleSingleTap(e: MotionEvent) {
        if (onSingleTap?.invoke(e) == true) {
            return
        }
        val pvs = pageViewState ?: return
        val tapPos = Offset(e.x, e.y)
        val doc = pvs.viewport.toDoc(tapPos)
        if (pvs.handleClick(doc.x, doc.y)) {
            return
        }
        val turned = ViewUtils.handleTapGesture(tapPos, pvs, tapPageKeepPx) { newOffset ->
            pvs.updateOffset(newOffset)
            invalidate()
            notifyPageIfChanged()
        }
        if (turned) {
            return
        }
        if (isSearchActive()) {
            return
        }
        val clickedPage = ViewUtils.calculateClickedPage(doc, pvs)
        docViewListener?.onSingleTapConfirmed(e, clickedPage)
        onTapNonPageArea?.invoke(clickedPage)
    }

    private fun isSearchActive(): Boolean {
        return searchResults.isNotEmpty() && currentSearchIndex >= 0
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val pvs = pageViewState ?: return false
        return when (gestureMode) {
            GestureMode.SELECTION -> handleSelectionTouch(event)
            GestureMode.DRAW -> handleDrawTouch(event)
            GestureMode.VIEW -> handleViewTouch(event)
        }
    }

    private fun handleViewTouch(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        val handled = gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val pvs = pageViewState ?: return handled
                if (!flinging) {
                    pvs.updateViewport(vZoom, pvs.viewOffset, true)
                    pvs.endInteraction()
                }
                invalidate()
                notifyPageIfChanged()
            }
        }
        return handled || true
    }

    private fun handleDrawTouch(event: MotionEvent): Boolean {
        val pvs = pageViewState ?: return false
        val screen = Offset(event.x, event.y)
        val doc = pvs.viewport.toDoc(screen)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawingPoints.clear()
                isDrawing = false
                drawingPageIndex = -1
                val page = pvs.pageToRender.firstOrNull { it.baseRect.contains(doc) }
                if (page != null) {
                    drawingPageIndex = page.index
                    drawingPoints.add(toRelative(page, doc))
                    isDrawing = true
                    pvs.updateDrawing(page.index, drawingPoints, pathConfig)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDrawing || drawingPageIndex == -1) return true
                val page = pvs.pages.getOrNull(drawingPageIndex) ?: return true
                val currentRel = toRelative(page, doc)
                if (pathConfig.drawType == DrawType.LINE) {
                    val startRel = drawingPoints.first()
                    pvs.updateDrawing(
                        drawingPageIndex,
                        ViewUtils.calculateLinePoints(startRel, currentRel),
                        pathConfig
                    )
                } else {
                    drawingPoints.add(currentRel)
                    pvs.updateDrawing(drawingPageIndex, drawingPoints.toList(), pathConfig)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDrawing && drawingPageIndex != -1) {
                    val finalPoints = if (pathConfig.drawType == DrawType.LINE) {
                        pvs.activeDrawingAnno?.second?.points?.map { Offset(it.x, it.y) }
                            ?: drawingPoints.toList()
                    } else {
                        drawingPoints.toList()
                    }
                    pvs.finalizeDrawing(drawingPageIndex, finalPoints, pathConfig)
                }
                resetDrawingState()
                invalidate()
                return true
            }
        }
        return true
    }

    private fun toRelative(page: Page, doc: Offset): Offset {
        val base = page.baseRect
        return Offset(
            ((doc.x - base.left) / base.width).coerceIn(0f, 1f),
            ((doc.y - base.top) / base.height).coerceIn(0f, 1f)
        )
    }

    private fun resetDrawingState() {
        isDrawing = false
        drawingPageIndex = -1
        drawingPoints.clear()
    }

    private fun handleSelectionTouch(event: MotionEvent): Boolean {
        val pvs = pageViewState ?: return false
        val screen = Offset(event.x, event.y)
        val doc = pvs.viewport.toDoc(screen)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hideSelectionPopup()
                val geometry = currentSelectionGeometry()
                if (geometry != null && selectedPage != null) {
                    val hitStart = hitHandle(geometry.startHandle, screen, true)
                    val hitEnd = hitHandle(geometry.endHandle, screen, false)
                    if (hitStart || hitEnd) {
                        activeHandle = if (hitStart && (!hitEnd || distanceToHandleBulb(geometry.startHandle, screen, true) <=
                                    distanceToHandleBulb(geometry.endHandle, screen, false))
                        ) {
                            SelectedHandle.START
                        } else {
                            SelectedHandle.END
                        }
                        return true
                    }
                }
                val clicked = ViewUtils.calculateClickedPage(doc, pvs)
                downPage = pvs.pages.getOrNull(clicked)
                downScreen = screen
                downDoc = doc
                isSelectingNew = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeHandle != null && selectedPage != null) {
                    when (activeHandle) {
                        SelectedHandle.START -> selectedPage?.updateTextSelectionStart(doc.x, doc.y)
                        SelectedHandle.END -> selectedPage?.updateTextSelectionEnd(doc.x, doc.y)
                        null -> {}
                    }
                    invalidate()
                    return true
                }
                if (!isSelectingNew) {
                    val distance = (screen - downScreen).getDistance()
                    if (distance > touchSlop && downPage != null) {
                        selectedPage?.clearTextSelection()
                        val page = downPage!!
                        if (page.startTextSelection(downDoc.x, downDoc.y)) {
                            selectedPage = page
                            isSelectingNew = true
                            page.updateTextSelection(doc.x, doc.y)
                            invalidate()
                        }
                    }
                } else {
                    selectedPage?.updateTextSelection(doc.x, doc.y)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != null) {
                    activeHandle = null
                    finishSelection()
                } else if (isSelectingNew) {
                    isSelectingNew = false
                    finishSelection()
                } else {
                    clearSelectionState()
                    invalidate()
                }
                return true
            }
        }
        return true
    }

    private fun finishSelection() {
        val page = selectedPage
        val selection = page?.endTextSelection()
        if (selection != null && selection.text.isNotBlank() && selection.quads.isNotEmpty()) {
            selectedText = selection.text
            invalidate()
            showSelectionPopup()
        } else {
            clearSelectionState()
            invalidate()
        }
    }

    private fun clearSelectionState() {
        hideSelectionPopup()
        selectedPage?.clearTextSelection()
        selectedPage = null
        activeHandle = null
        isSelectingNew = false
        downPage = null
        selectedText = ""
    }

    private fun currentSelectionGeometry(): SelectionScreenGeometry? {
        val page = selectedPage ?: return null
        val selection = page.currentSelection ?: return null
        val quads = selection.quads
        if (quads.isEmpty()) return null
        val pvs = pageViewState ?: return null
        val offset = pvs.viewOffset
        val zoom = vZoom
        val geometry = page.geometry
        val base = page.baseRect

        fun toDoc(x: Float, y: Float): Offset = geometry.originalToDoc(x, y, base)
        fun toScreen(point: Offset): Offset = Offset(point.x * zoom + offset.x, point.y * zoom + offset.y)

        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE

        fun includeDoc(point: Offset) {
            val screen = toScreen(point)
            if (screen.x < left) left = screen.x
            if (screen.x > right) right = screen.x
            if (screen.y < top) top = screen.y
            if (screen.y > bottom) bottom = screen.y
        }

        fun cornersDoc(quad: MuPdfQuad): Array<Offset> = arrayOf(
            toDoc(quad.ul_x, quad.ul_y),
            toDoc(quad.ur_x, quad.ur_y),
            toDoc(quad.ll_x, quad.ll_y),
            toDoc(quad.lr_x, quad.lr_y)
        )

        quads.forEach { quad -> cornersDoc(quad).forEach { includeDoc(it) } }

        fun midpoint(a: Offset, b: Offset): Offset = Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
        fun quadEdgeDistance(point: Offset, quad: MuPdfQuad): Float {
            val corners = cornersDoc(quad)
            val minX = corners.minOf { it.x }
            val maxX = corners.maxOf { it.x }
            val minY = corners.minOf { it.y }
            val maxY = corners.maxOf { it.y }
            val dx = when {
                point.x < minX -> minX - point.x
                point.x > maxX -> point.x - maxX
                else -> 0f
            }
            val dy = when {
                point.y < minY -> minY - point.y
                point.y > maxY -> point.y - maxY
                else -> 0f
            }
            return dx * dx + dy * dy
        }

        fun nearestQuad(point: Offset): MuPdfQuad {
            var nearest = quads[0]
            var nearestDistance = quadEdgeDistance(point, nearest)
            for (index in 1 until quads.size) {
                val quad = quads[index]
                val distance = quadEdgeDistance(point, quad)
                if (distance < nearestDistance) {
                    nearest = quad
                    nearestDistance = distance
                }
            }
            return nearest
        }

        val startPointDoc = toDoc(selection.startPoint.x, selection.startPoint.y)
        val endPointDoc = toDoc(selection.endPoint.x, selection.endPoint.y)
        val startQuad = nearestQuad(startPointDoc)
        val endQuad = nearestQuad(endPointDoc)

        fun edgeMidpoint(quad: MuPdfQuad, left: Boolean): Offset {
            val corners = cornersDoc(quad)
            return if (left) midpoint(corners[0], corners[2]) else midpoint(corners[1], corners[3])
        }

        fun pickEdgeMidpoint(quad: MuPdfQuad, target: Offset, preferLeftOnTie: Boolean): Offset {
            val leftEdge = edgeMidpoint(quad, true)
            val rightEdge = edgeMidpoint(quad, false)
            val leftDistance = (leftEdge - target).getDistance()
            val rightDistance = (rightEdge - target).getDistance()
            return when {
                leftDistance < rightDistance -> leftEdge
                rightDistance < leftDistance -> rightEdge
                preferLeftOnTie -> leftEdge
                else -> rightEdge
            }
        }

        var startHandleDoc = pickEdgeMidpoint(startQuad, startPointDoc, true)
        var endHandleDoc = pickEdgeMidpoint(endQuad, endPointDoc, false)
        if (startQuad == endQuad && (startHandleDoc - endHandleDoc).getDistance() < 0.001f) {
            val leftEdge = edgeMidpoint(startQuad, true)
            val rightEdge = edgeMidpoint(startQuad, false)
            if ((startPointDoc - leftEdge).getDistance() <= (endPointDoc - leftEdge).getDistance()) {
                startHandleDoc = leftEdge
                endHandleDoc = rightEdge
            } else {
                startHandleDoc = rightEdge
                endHandleDoc = leftEdge
            }
        }

        return SelectionScreenGeometry(
            bounds = Rect(left, top, right, bottom),
            startHandle = toScreen(startHandleDoc),
            endHandle = toScreen(endHandleDoc)
        )
    }

    private fun handleSize(): Pair<Float, Float> {
        return Pair(20f * density, 30f * density)
    }

    private fun hitHandle(anchor: Offset, point: Offset, isStart: Boolean): Boolean {
        val (hw, hh) = handleSize()
        val hitPadding = 10f * density
        val left = anchor.x - hw / 2f - hitPadding
        val right = anchor.x + hw / 2f + hitPadding
        val top: Float
        val bottom: Float
        if (isStart) {
            top = anchor.y - hh - hitPadding
            bottom = anchor.y + hitPadding
        } else {
            top = anchor.y - hitPadding
            bottom = anchor.y + hh + hitPadding
        }
        return point.x in left..right && point.y in top..bottom
    }

    private fun distanceToHandleBulb(anchor: Offset, point: Offset, isStart: Boolean): Float {
        val (_, hh) = handleSize()
        val bulbY = if (isStart) anchor.y - hh * 0.72f else anchor.y + hh * 0.72f
        return hypot(point.x - anchor.x, point.y - bulbY)
    }

    private fun drawSelectionHandles(canvas: Canvas) {
        val page = selectedPage ?: return
        val selection = page.currentSelection ?: return
        if (selection.text.isBlank() && selection.quads.isEmpty()) return
        val geometry = currentSelectionGeometry() ?: return
        val (hw, hh) = handleSize()
        drawHandle(canvas, geometry.startHandle, true, hw, hh)
        drawHandle(canvas, geometry.endHandle, false, hw, hh)
    }

    private fun drawHandle(canvas: Canvas, anchor: Offset, isStart: Boolean, hw: Float, hh: Float) {
        val lineStartY = anchor.y
        val lineEndY: Float
        val bulbY: Float
        if (isStart) {
            lineEndY = anchor.y - hh * 0.50f
            bulbY = anchor.y - hh * 0.72f
        } else {
            lineEndY = anchor.y + hh * 0.50f
            bulbY = anchor.y + hh * 0.72f
        }
        canvas.drawLine(anchor.x, lineStartY, anchor.x, lineEndY, handleLinePaint)
        val radius = hw * 0.42f
        canvas.drawCircle(anchor.x, bulbY, radius, handlePaint)
        canvas.drawCircle(anchor.x, bulbY, radius, handleStrokePaint)
    }

    private fun showSelectionPopup() {
        if (selectedText.isBlank()) return
        val pvs = pageViewState ?: return
        val geometry = currentSelectionGeometry() ?: return
        val context = this.context
        hideSelectionPopup()

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((12 * density).toInt(), (4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 8f * density
                setColor(Color.WHITE)
            }
            elevation = 6f * density
        }
        val copy = TextView(context).apply {
            text = "复制"
            setTextColor(0xFF1A73E8.toInt())
            textSize = 14f
            setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
            setOnClickListener { copySelectedText() }
        }
        val cancel = TextView(context).apply {
            text = "取消"
            setTextColor(0xFF444444.toInt())
            textSize = 14f
            setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
            setOnClickListener { clearSelectionState(); invalidate() }
        }
        layout.addView(copy)
        layout.addView(cancel)

        val widthSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        layout.measure(widthSpec, heightSpec)
        val popupWidth = layout.measuredWidth.coerceAtLeast((80 * density).toInt())
        val popupHeight = layout.measuredHeight.coerceAtLeast((32 * density).toInt())

        val margin = 8f * density
        val gap = 10f * density
        val bounds = geometry.bounds
        var x = bounds.center.x - popupWidth / 2f
        val maxX = (width - popupWidth - margin).coerceAtLeast(margin)
        x = x.coerceIn(margin, maxX)
        var y = bounds.top - popupHeight - gap
        if (y < margin) {
            y = bounds.bottom + gap
        }
        val maxY = (height - popupHeight - margin).coerceAtLeast(margin)
        y = y.coerceIn(margin, maxY)

        val popup = PopupWindow(layout, popupWidth, popupHeight, false)
        popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popup.isOutsideTouchable = true
        popup.isClippingEnabled = false
        popup.elevation = 6f * density
        popup.setOnDismissListener {
            selectionPopup = null
        }
        selectionPopup = popup
        val location = IntArray(2)
        getLocationOnScreen(location)
        try {
            popup.showAtLocation(this, Gravity.NO_GRAVITY, location[0] + x.roundToInt(), location[1] + y.roundToInt())
        } catch (e: Exception) {
            Logger.d("DocumentView", "show popup failed: ${e.message}")
        }
        if (pvs.pages.isEmpty()) {
            hideSelectionPopup()
        }
    }

    private fun hideSelectionPopup() {
        val popup = selectionPopup
        selectionPopup = null
        if (popup != null) {
            try {
                if (popup.isShowing) {
                    popup.dismiss()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun copySelectedText() {
        val text = selectedText
        if (text.isNotBlank()) {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("selected_text", text))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Logger.d("DocumentView", "copy failed: ${e.message}")
            }
        }
        clearSelectionState()
        invalidate()
    }
}
