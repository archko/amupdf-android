package cn.archko.pdf.controller

import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.common.AppExecutors.Companion.instance
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.common.TtsHelper
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.BookProgress
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.PathConfig
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.core.entity.TtsBean
import cn.archko.pdf.core.listeners.ClickListener
import cn.archko.pdf.core.listeners.DataListener
import cn.archko.pdf.core.utils.Utils
import cn.archko.pdf.core.widgets.IosRecyclerView
import cn.archko.pdf.decode.DocDecodeService
import cn.archko.pdf.fragments.SearchFragment
import cn.archko.pdf.listeners.AViewController
import cn.archko.pdf.listeners.OutlineListener
import cn.archko.pdf.viewmodel.DocViewModel
import com.archko.reader.pdf.component.DocViewListener
import com.archko.reader.pdf.component.DocumentView
import com.archko.reader.pdf.component.Horizontal
import com.archko.reader.pdf.component.SearchResult
import com.archko.reader.pdf.component.Vertical
import com.archko.reader.pdf.decoder.DecoderFactory
import com.archko.reader.pdf.decoder.internal.ImageDecoder
import com.archko.reader.pdf.entity.OutlineLink
import com.archko.reader.pdf.entity.PageSizeBean
import kotlinx.coroutines.CoroutineScope

/**
 * 通用的带切边功能的controller
 * @author: archko 2020/5/15 :12:43
 */
open class ANormalViewController(
    protected var context: FragmentActivity,
    private val scope: CoroutineScope,
    protected val mControllerLayout: RelativeLayout,
    protected var docViewModel: DocViewModel,
    private var mPath: String,
    var annotationManager: AnnotationManager? = null,
    protected var pageController: IPageController?,
    protected var controllerListener: ControllerListener?,
) :
    OutlineListener, AViewController {
    private var crop: Boolean = false
    protected var cropMode: Int = CropMode.NONE

    protected lateinit var documentView: DocumentView
    private lateinit var frameLayout: RelativeLayout
    var decodeService: DocDecodeService? = null
    private var thumbnailView: ThumbnailView? = null
    private var recyclerView: RecyclerView? = null

    protected var mPageSizes: List<APage>? = null
    private var scrollOrientation = LinearLayoutManager.VERTICAL
    private var isDocLoaded: Boolean = false
    protected var document: ImageDecoder? = null
    private var searchFragment: SearchFragment? = null

    private var simpleGestureListener: DocViewListener = object : DocViewListener {
        override fun onSingleTapConfirmed(ev: MotionEvent, currentPage: Int) {
            controllerListener?.onSingleTapConfirmed(ev, currentPage)
        }

        override fun onDoubleTap(ev: MotionEvent, currentPage: Int) {
            controllerListener?.onDoubleTap(ev, currentPage)
        }

        override fun setCurrentPage(page: Int) {
            updateProgress(page)
        }
    }
    val clickListener = object : ClickListener<View> {
        override fun click(t: View?, pos: Int) {
            recyclerView?.visibility = View.GONE
            scrollToPosition(pos)
        }

        override fun longClick(t: View?, pos: Int, view: View) {
        }
    }

    init {
        initView()
    }

    private fun initView() {
        var pageOffsetX = 0
        var pageOffsetY = 0
        docViewModel.bookProgress?.let { progress ->
            scrollOrientation = progress.scrollOrientation
            pageOffsetX = progress.pageOffsetX
            pageOffsetY = progress.pageOffsetY
        }

        documentView = DocumentView(context)
        documentView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        documentView.docViewListener = simpleGestureListener
        documentView.onPageChanged = { page ->
            updateProgress(page)
        }

        frameLayout = createMainContainer()
        frameLayout.addView(documentView)

        val lp = RelativeLayout.LayoutParams(
            Utils.dipToPixel(120f),
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        lp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
        recyclerView = IosRecyclerView(context)
        frameLayout.addView(recyclerView, lp)
        thumbnailView = ThumbnailView(context, recyclerView!!, clickListener)
        thumbnailView?.setPath(mPath)
        recyclerView?.visibility = View.GONE

        setFilter(PdfOptionRepository.getColorMode())
        if (annotationManager == null) {
            annotationManager = AnnotationManager(mPath)
        }
    }

    fun loadDocument() {
        instance.diskIO().execute {
            val opened = try {
                DecoderFactory.create(context, mPath)
            } catch (e: Exception) {
                Logcat.e("ANormalViewController", "open failed: ${e.message}")
                null
            }
            if (opened == null) {
                instance.mainThread().execute {
                    Toast.makeText(context, "Open Failed", Toast.LENGTH_LONG).show()
                    context.finish()
                }
                return@execute
            }
            val service = DocDecodeService(opened)
            service.setContainerView(object : DocDecodeService.IView {
                override fun getWidth(): Int = documentView.width
                override fun getHeight(): Int = documentView.height
            })
            service.open(mPath, true)

            instance.mainThread().execute {
                decodeService = service
                document = opened
                isDocLoaded = true
                val bean = service.getPageSizeBean()
                if (bean == null || bean.list.isNullOrEmpty()) {
                    Toast.makeText(context, "Open Failed", Toast.LENGTH_LONG).show()
                    context.finish()
                    return@execute
                }
                doLoadDoc(bean, opened)
                bindDocument(opened, bean)
            }
        }
    }

    private fun bindDocument(decoder: ImageDecoder, bean: PageSizeBean) {
        val progress = docViewModel.bookProgress
        val initialPage = docViewModel.getCurrentPage()
        val pageOffsetX = progress?.pageOffsetX ?: 0
        val pageOffsetY = progress?.pageOffsetY ?: 0
        val initialZoom = (progress?.zoomLevel ?: 1000f) / 1000f
        val pages = bean.list ?: return
        val am = annotationManager ?: AnnotationManager(mPath).also { annotationManager = it }
        documentView.setDocument(
            list = pages,
            decoder = decoder,
            annotationManager = am,
            currentPath = mPath,
            initialOrientation = toNewOrientation(scrollOrientation),
            cropMode = cropMode,
            columnCount = 1,
            initialZoom = initialZoom.toDouble(),
            initialPage = initialPage,
            initialPageOffsetX = pageOffsetX.toLong(),
            initialPageOffsetY = pageOffsetY.toLong(),
            closeDecoderOnShutdown = false
        )
        documentView.setFilter(PdfOptionRepository.getColorMode())
        documentView.setAnnotationManager(am)
    }

    override fun init() {
        Logcat.d("init:")
        cropMode = docViewModel.getCropMode()
        crop = CropMode.isEnabled(cropMode)
        loadDocument()
    }

    open fun doLoadDoc(pageSizeBean: PageSizeBean, document: ImageDecoder) {
        Logcat.d("doLoadDoc:${pageSizeBean.cropMode}, ${pageSizeBean.list?.size}")
        this.mPageSizes = pageSizeBean.list
        if (null == mPageSizes) {
            return
        }

        docViewModel.setPageCount(mPageSizes!!.size)

        controllerListener?.doLoadedDoc(
            mPageSizes!!.size,
            docViewModel.getCurrentPage(),
            document.outlineItems?.map { OutlineLink(it.title, it.page, it.level) }
        )
    }

    private fun createMainContainer(): RelativeLayout {
        return RelativeLayout(context)
    }

    override fun getDocumentView(): View {
        return frameLayout
    }

    private fun toNewOrientation(ori: Int): Int {
        return if (ori == LinearLayoutManager.VERTICAL) Vertical else Horizontal
    }

    private fun toOldOrientation(ori: Int): Int {
        return if (ori == Vertical) LinearLayoutManager.VERTICAL else LinearLayoutManager.HORIZONTAL
    }

    override fun getCurrentBitmap(): Bitmap? {
        return decodeService?.renderPagePreview(getCurrentPos(), 320)
    }

    override fun getCurrentContent(start: Int, end: Int): List<String>? {
        val decoder = document ?: return null
        val list = mutableListOf<String>()
        val from = start.coerceAtLeast(0)
        val to = end.coerceAtMost((decoder.pageCount - 1).coerceAtLeast(0))
        for (i in from..to) {
            val structured = decoder.getStructuredText(i)
            val text = when (structured) {
                is com.artifex.mupdf.fitz.StructuredText -> structured.asText()
                is com.artifex.mupdf.fitz.Page -> ""
                else -> ""
            }
            list.add(text)
        }
        return list
    }

    override fun getCurrentPos(): Int {
        var position = documentView.getCurrentPage()
        if (position < 0) {
            position = 0
        }
        return position
    }

    override fun getCount(): Int {
        return mPageSizes?.size ?: 0
    }

    override fun setSelection(selection: Boolean) {
        documentView.setSelection(selection)
    }

    override fun setDraw(draw: Boolean) {
        documentView.setDraw(draw)
    }

    fun setTwoColumn(twoColumn: Boolean) {
        documentView.setTwoColumn(twoColumn)
    }

    override fun setDrawConfig(pathConfig: PathConfig) {
        documentView.setDrawConfig(pathConfig)
    }

    override fun setInvalidate() {
        documentView.postInvalidate()
    }

    override fun setOrientation(ori: Int) {
        val newOri = toNewOrientation(ori)
        if (scrollOrientation == ori && documentView.getOriention() == newOri) {
            return
        }
        scrollOrientation = ori
        documentView.setOriention(newOri)
    }

    override fun setCrop(crop: Boolean) {
        this.crop = crop
        cropMode = if (crop) CropMode.AUTO else CropMode.NONE
        documentView.setCropMode(cropMode)
    }

    override fun getCrop(): Boolean {
        return crop
    }

    fun applyManualCrop(rect: android.graphics.Rect?, sameParityPageIndex: Int? = null) {
        val cropRect = rect?.let {
            com.archko.reader.pdf.component.Rect(
                it.left.toFloat(),
                it.top.toFloat(),
                it.right.toFloat(),
                it.bottom.toFloat()
            )
        }
        if (cropRect == null) {
            documentView.setCropMode(CropMode.NONE)
        } else {
            documentView.setCropMode(CropMode.MANUAL)
            documentView.applyManualCrop(cropRect, sameParityPageIndex)
        }
    }

    override fun scrollToPosition(page: Int) {
        documentView.goToPage(page)
    }

    override fun scrollPage(y: Int, top: Int, bottom: Int, margin: Int): Boolean {
        if (y < top) {
            documentView.scrollPage(0, -frameLayout.height + margin)
            return true
        } else if (y > bottom) {
            documentView.scrollPage(0, frameLayout.height - margin)
            return true
        }
        return false
    }

    override fun scrollPageHorizontal(x: Int, left: Int, right: Int, margin: Int): Boolean {
        if (x < left) {
            documentView.scrollPage(-frameLayout.width + margin, 0)
            return true
        } else if (x > right) {
            documentView.scrollPage(frameLayout.width - margin, 0)
            return true
        }
        return false
    }

    override fun tryHyperlink(ev: MotionEvent): Boolean {
        return false
    }

    override fun onSingleTap(ev: MotionEvent?, margin: Int): Boolean {
        if (ev == null) {
            return false
        }
        val documentView = getDocumentView()
        if (scrollOrientation == LinearLayoutManager.VERTICAL) {
            val height = documentView.height
            val top = height / 4
            val bottom = height * 3 / 4
            if (scrollPage(ev.y.toInt(), top, bottom, margin)) {
                return true
            }
        } else {
            val width = documentView.width
            val left = width / 4
            val right = width * 3 / 4
            if (scrollPageHorizontal(ev.x.toInt(), left, right, margin)) {
                return true
            }
        }
        return false
    }

    override fun onDoubleTap() {
    }

    override fun onSelectedOutline(index: Int) {
        documentView.goToPage(index)
        updateProgress(index)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
    }

    private fun updateProgress(index: Int) {
        if (pageController?.visibility() == View.VISIBLE) {
            pageController?.updatePageProgress(index)
        }
        if (recyclerView?.visibility == View.VISIBLE) {
            thumbnailView?.gotoPage(index)
        }
    }

    override fun notifyDataSetChanged() {
        documentView.postInvalidate()
    }

    override fun notifyItemChanged(pos: Int) {
    }

    override fun setFilter(colorMode: Int) {
        documentView.setFilter(colorMode)
    }

    override fun decodePageForTts(currentPos: Int, callback: TtsDataCallback?) {
        if (callback == null) {
            Logcat.i(Logcat.TAG, "decodePageForTts: no callback provided")
            return
        }
        val decoder = document ?: return
        val count = decoder.pageCount
        val fileSize = java.io.File(mPath).length()
        Logcat.i(Logcat.TAG, "decodePageForTts: count:$count, currentPos:$currentPos")

        val ttsBean: TtsBean? = TtsHelper.loadFromFile(count, mPath, fileSize)
        if (ttsBean?.list == null) {
            val start = System.currentTimeMillis()
            val list: List<ReflowBean> = try {
                decoder.decodeReflowAllPages()
            } catch (e: Exception) {
                emptyList()
            }
            Logcat.i(Logcat.TAG, "decodeTextForTts.cos:${System.currentTimeMillis() - start}")
            TtsHelper.saveToFile(count, mPath, fileSize, list)
            callback.onTtsDataReady(list)
        } else {
            callback.onTtsDataReady(ttsBean.list)
        }
    }

    override fun setSpeakingPage(page: Int) {
        documentView.setSpeakingPage(page)
    }

    override fun toggleThumbnail() {
        recyclerView?.let {
            val show: Boolean = it.isVisible
            if (show) {
                recyclerView?.visibility = View.GONE
            } else {
                recyclerView?.visibility = View.VISIBLE
                thumbnailView?.gotoPage(getCurrentPos())
            }
        }
    }

    override fun selectFont() {
    }

    override fun reflow(): Int {
        return BookProgress.REFLOW_NO
    }

    override fun prev(string: String?) {
        documentView.prev(string)
    }

    override fun next(string: String?) {
        documentView.next(string)
    }

    override fun clearSearch() {
        documentView.clearSearch()
    }

    override fun showSearch() {
        if (searchFragment == null) {
            searchFragment = SearchFragment()
        }
        searchFragment?.run {
            setDocument(document)
            setListener(object : DataListener {
                override fun onSuccess(vararg args: Any?) {
                    val searchResult = args[0] as SearchResult
                    @Suppress("UNCHECKED_CAST")
                    val searchResults = args[1] as List<SearchResult>
                    scrollToPosition(searchResult.page)
                    documentView.setSearchResult(searchResults)
                    pageController?.showSearch()
                }

                override fun onFailed(vararg args: Any?) {
                }
            })
        }
        searchFragment?.showDialog(context)
    }

    override fun onResume() {
    }

    protected fun saveCurrentProgress(pageCount: Int, page: Int) {
        if (null == docViewModel.bookProgress || pageCount <= 0) {
            return
        }
        docViewModel.saveBookProgress(
            mPath,
            pageCount,
            page,
            documentView.getZoom() * 1000f,
            documentView.getDocumentScrollX(),
            documentView.getDocumentScrollY(),
            documentView.getCurrentPageOffsetX(),
            documentView.getCurrentPageOffsetY(),
            toOldOrientation(documentView.getOriention())
        )
    }

    override fun onPause() {
        if (null != docViewModel.bookProgress && null != mPageSizes && mPageSizes!!.isNotEmpty()) {
            saveCurrentProgress(mPageSizes!!.size, getCurrentPos())
        }
    }

    override fun onDestroy() {
        Logcat.d("normal.onDestroy")
        thumbnailView?.release()
        documentView.release()
        decodeService?.recycle()
        decodeService = null
    }

    override fun showController() {
    }
}
