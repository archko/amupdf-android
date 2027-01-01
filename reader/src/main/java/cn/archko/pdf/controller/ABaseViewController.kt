package cn.archko.pdf.controller

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import cn.archko.pdf.core.entity.PathConfig
import cn.archko.pdf.core.widgets.ExtraSpaceLinearLayoutManager
import cn.archko.pdf.core.widgets.IosRecyclerView
import cn.archko.pdf.core.widgets.ViewerDividerItemDecoration
import cn.archko.pdf.listeners.AViewController
import cn.archko.pdf.listeners.OutlineListener
import cn.archko.pdf.viewmodel.DocViewModel
import cn.archko.pdf.widgets.PdfRecyclerView
import kotlinx.coroutines.CoroutineScope

/**
 * 基于RecyclerView的控制器
 *
 * @author: archko 2024/8/15 :12:43
 */
abstract class ABaseViewController(
    var context: FragmentActivity,
    var scope: CoroutineScope,
    val mControllerLayout: RelativeLayout,
    var docViewModel: DocViewModel,
    var mPath: String,
    var pageController: IPageController?,
    var controllerListener: ControllerListener?,
) :
OutlineListener, AViewController {

    protected lateinit var mRecyclerView: RecyclerView
    protected var mGestureDetector: GestureDetector? = null
    protected var scrollOrientation: Int = LinearLayoutManager.VERTICAL
    private var dividerDecoration: ViewerDividerItemDecoration? = null

    init {
        initView()
    }

    private inner class MySimpleOnGestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            controllerListener?.onSingleTapConfirmed(e, 0)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            return controllerListener?.onDoubleTap(e, 0) ?: super.onDoubleTap(e)
        }
    }

    protected open fun createRecyclerView(): RecyclerView {
        return IosRecyclerView(context)
    }

    private fun initView() {
        scrollOrientation =
        docViewModel.bookProgress?.scrollOrientation ?: LinearLayoutManager.VERTICAL
        mGestureDetector = GestureDetector(context, MySimpleOnGestureListener())
        mRecyclerView = createRecyclerView()
        with(mRecyclerView) {
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isNestedScrollingEnabled = false
            layoutManager = ExtraSpaceLinearLayoutManager(context, scrollOrientation)
            setItemViewCacheSize(0)

            dividerDecoration = ViewerDividerItemDecoration(scrollOrientation).also {
                addItemDecoration(it)
            }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        updateProgress(getCurrentPos())
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                }
            })
        }

        initStyleControls()

        if (mRecyclerView is PdfRecyclerView) {
            (mRecyclerView as PdfRecyclerView).apply {
                setZoomEnabled(true)
                setMaxZoom(4f)
                gestureDetector = mGestureDetector
            }
        } else {
            addGesture()
        }
    }

    protected open fun showPasswordDialog() {
    }

    protected open fun loadDocument() {

    }

    override fun init() {
        loadDocument()
    }

    protected open fun doLoadDoc() {
        initReflowMode(docViewModel.getCurrentPage())
    }

    override fun getDocumentView(): View {
        return mRecyclerView
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addGesture() {
        mRecyclerView.setOnTouchListener { v, event ->
            mGestureDetector?.onTouchEvent(event) == true
        }
    }

    protected open fun initReflowMode(pos: Int) {
    }

    override fun getCurrentBitmap(): Bitmap? {
        return null
    }

    override fun getCurrentContent(start: Int, end: Int): List<String>? {
        return null
    }

    override fun getCurrentPos(): Int {
        if (null == mRecyclerView.layoutManager) {
            return 0
        }
        var position =
        (mRecyclerView.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
        if (position < 0) {
            position = 0
        }
        return position
    }

    protected fun getLastPos(): Int {
        if (null == mRecyclerView.layoutManager) {
            return 0
        }
        var position =
        (mRecyclerView.layoutManager as LinearLayoutManager).findLastCompletelyVisibleItemPosition()
        if (position < 0) {
            position = 0
        }
        return position
    }

    override fun setOrientation(ori: Int) {
        if (scrollOrientation == ori) {
            return
        }
        val currentPos = getCurrentPos()
        scrollOrientation = ori
        val layoutManager = mRecyclerView.layoutManager as? LinearLayoutManager ?: return
        layoutManager.orientation = ori
        dividerDecoration?.setOrientation(ori)
        mRecyclerView.adapter?.notifyDataSetChanged()
        layoutManager.scrollToPosition(currentPos)
    }

    /**
     * 当前页相对 RecyclerView 顶部的页内偏移(垂直为 Y,水平为 X).
     */
    protected fun getCurrentPageOffset(): Int {
        val layoutManager = mRecyclerView.layoutManager as? LinearLayoutManager ?: return 0
        val position = layoutManager.findFirstVisibleItemPosition()
        if (position < 0) {
            return 0
        }
        val child = layoutManager.findViewByPosition(position) ?: return 0
        return if (layoutManager.orientation == LinearLayoutManager.HORIZONTAL) {
            (mRecyclerView.paddingLeft - child.left).coerceAtLeast(0)
        } else {
            (mRecyclerView.paddingTop - child.top).coerceAtLeast(0)
        }
    }

    /**
     * 获取按当前方向保存的页内偏移,用于打开文档时恢复位置.
     */
    protected fun getSavedPageOffset(): Int {
        val progress = docViewModel.bookProgress ?: return 0
        return if (scrollOrientation == LinearLayoutManager.HORIZONTAL) {
            progress.pageOffsetX
        } else {
            progress.pageOffsetY
        }
    }

    override fun setSelection(selection: Boolean) {}

    override fun setDraw(draw: Boolean) {}

    override fun setDrawConfig(pathConfig: PathConfig) {}

    override fun setInvalidate() {}

    override fun setCrop(crop: Boolean) {
    }

    override fun getCrop(): Boolean {
        return false
    }

    override fun scrollToPosition(page: Int) {
        mRecyclerView.layoutManager?.run {
            val layoutManager: LinearLayoutManager = this as LinearLayoutManager
            layoutManager.scrollToPositionWithOffset(page, 0)
        }
    }

    override fun scrollPage(y: Int, top: Int, bottom: Int, margin: Int): Boolean {
        if (y < top) {
            var scrollY = mRecyclerView.scrollY
            scrollY -= mRecyclerView.height
            mRecyclerView.scrollBy(0, scrollY + margin)
            return true
        } else if (y > bottom) {
            var scrollY = mRecyclerView.scrollY
            scrollY += mRecyclerView.height
            mRecyclerView.scrollBy(0, scrollY - margin)
            return true
        }
        return false
    }

    override fun scrollPageHorizontal(x: Int, left: Int, right: Int, margin: Int): Boolean {
        if (x < left) {
            var scrollX = mRecyclerView.scrollX
            scrollX -= mRecyclerView.width
            mRecyclerView.scrollBy(scrollX + margin, 0)
            return true
        } else if (x > right) {
            var scrollX = mRecyclerView.scrollX
            scrollX += mRecyclerView.width
            mRecyclerView.scrollBy(scrollX + margin, 0)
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
        val height = documentView.height
        val top = height / 4
        val bottom = height * 3 / 4
        if (scrollPage(ev.y.toInt(), top, bottom, margin)) {
            return true
        }

        return false
    }

    override fun onDoubleTap() {
    }

    override fun onSelectedOutline(index: Int) {
        mRecyclerView.smoothScrollToPosition(index)
        updateProgress(index)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        mRecyclerView.stopScroll()
        (mRecyclerView as? PdfRecyclerView)?.resetZoom()
        mRecyclerView.adapter?.notifyDataSetChanged()
    }

    open fun updateProgress(index: Int) {

    }

    override fun notifyDataSetChanged() {
        mRecyclerView.adapter?.notifyDataSetChanged()
    }

    override fun notifyItemChanged(pos: Int) {
        mRecyclerView.adapter?.notifyItemChanged(pos)
    }

    override fun setFilter(colorMode: Int) {
    }

    override fun decodePageForTts(currentPos: Int, callback: TtsDataCallback?) {
    }

    //--------------------------------------

    override fun onResume() {
        mRecyclerView.postDelayed({ mRecyclerView.adapter?.notifyDataSetChanged() }, 250L)
    }

    //===========================================
    override fun showController() {
    }

    open fun initStyleControls() {
        pageController?.hide()
    }

    fun updateReflowAdapter() {
        mRecyclerView.adapter?.run {
            this.notifyDataSetChanged()
        }
    }

    companion object {

        private const val TAG = "ABaseView"
    }
}