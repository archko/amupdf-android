package cn.archko.pdf.controller

import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.RelativeLayout
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.awidget.ARecyclerView
import androidx.recyclerview.awidget.LinearLayoutManager
import cn.archko.pdf.adapters.MuPDFTextAdapter
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.entity.BookProgress
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.listeners.AViewController
import cn.archko.pdf.listeners.OutlineListener
import cn.archko.pdf.viewmodel.DocViewModel
import cn.archko.pdf.viewmodel.TextViewModel
import cn.archko.pdf.widgets.PdfRecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * text,html,json,js.eg.
 * @author: archko 2024/8/15 :12:43
 */
class ATextViewController(
    context: FragmentActivity,
    scope: CoroutineScope,
    mControllerLayout: RelativeLayout,
    docViewModel: DocViewModel,
    mPath: String,
    pageController: IPageController?,
    controllerListener: ControllerListener?,
) : ATextBaseViewController(
    context,
    scope,
    mControllerLayout,
    docViewModel,
    mPath,
    pageController,
    controllerListener
),
OutlineListener, AViewController {

    private var viewModel = TextViewModel()

    protected override fun createRecyclerView(): ARecyclerView {
        return PdfRecyclerView(context)
    }

    override fun loadDocument() {
        scope.launch {
            viewModel.loadTextDoc(context, mPath)
            context.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.textFlow.collect {
                    doLoadDoc(it.list)
                }
            }
        }
    }

    private fun doLoadDoc(list: List<ReflowBean>?) {
        initReflowMode(docViewModel.getCurrentPage())
        (mRecyclerView.adapter as MuPDFTextAdapter).data = list
        mRecyclerView.adapter?.notifyDataSetChanged()

        docViewModel.setPageCount(viewModel.countPages())
        controllerListener?.doLoadedDoc(
            viewModel.countPages(),
            docViewModel.getCurrentPage(),
            listOf()
        )
    }

    override fun initReflowMode(pos: Int) {
        if (null == mRecyclerView.adapter) {
            mRecyclerView.adapter = MuPDFTextAdapter(context, mStyleHelper)
        }

        val pageOffset = getSavedPageOffset()
        if (pos > 0 || pageOffset > 0) {
            val layoutManager = mRecyclerView.layoutManager as LinearLayoutManager
            layoutManager!!.scrollToPositionWithOffset(pos, -pageOffset)
            val vto: ViewTreeObserver = mRecyclerView.viewTreeObserver
            vto.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    mRecyclerView.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    Logcat.d("onGlobalLayout:$this,pos:$pos,offset:$pageOffset")
                    layoutManager.scrollToPositionWithOffset(pos, -pageOffset)
                }
            })
        }
    }

    override fun getCount(): Int {
        return mRecyclerView.adapter?.itemCount ?: 0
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

    override fun updateProgress(index: Int) {
        if ((mRecyclerView.adapter?.itemCount
             ?: 0) > 0 && pageController?.visibility() == View.VISIBLE
           ) {
            pageController?.updatePageProgress(index)
        }
    }

    override fun decodePageForTts(currentPos: Int, callback: TtsDataCallback?) {
        val data = (mRecyclerView.adapter as MuPDFTextAdapter).data
        if (data != null && data.isNotEmpty()) {
            callback?.onTtsDataReady(data)
        } else {
            callback?.onTtsDataReady(emptyList())
        }
    }

    override fun setSpeakingPage(page: Int) {
    }

    override fun selectFont() {
    }

    override fun reflow(): Int {
        return BookProgress.REFLOW_TXT
    }

    override fun prev(string: String?) {
    }

    override fun next(string: String?) {
    }

    override fun clearSearch() {
    }

    override fun showSearch() {
    }

    //--------------------------------------

    override fun onPause() {
        val count = mRecyclerView.adapter?.itemCount ?: 0
        if (null != docViewModel.bookProgress && count > 0) {
            docViewModel.bookProgress!!.reflow = 1
            val savePos = getCurrentPos()
            val offset = getCurrentPageOffset()
            val offsetX = if (scrollOrientation == LinearLayoutManager.HORIZONTAL) offset else 0
            val offsetY = if (scrollOrientation == LinearLayoutManager.VERTICAL) offset else 0
            docViewModel.saveBookProgress(
                mPath,
                count,
                savePos,
                docViewModel.bookProgress!!.zoomLevel,
                -1,
                -1,
                offsetX,
                offsetY,
                scrollOrientation
            )
        }
        if (null != mRecyclerView.adapter && mRecyclerView.adapter is MuPDFTextAdapter) {
            (mRecyclerView.adapter as MuPDFTextAdapter).clearCacheViews()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

}
