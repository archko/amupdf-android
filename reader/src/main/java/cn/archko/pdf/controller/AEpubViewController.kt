package cn.archko.pdf.controller

import android.widget.RelativeLayout
import androidx.fragment.app.FragmentActivity
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.common.AppExecutors.Companion.instance
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.utils.FontCSSGenerator
import cn.archko.pdf.listeners.AViewController
import cn.archko.pdf.listeners.OutlineListener
import cn.archko.pdf.viewmodel.DocViewModel
import kotlinx.coroutines.CoroutineScope

/**
 * epub的controller,有字体调整需求.
 * 其它功能与原来的pdf是一样
 * @author: archko 2024/12/11 :20:43
 */
class AEpubViewController(
    context: FragmentActivity,
    scope: CoroutineScope,
    mControllerLayout: RelativeLayout,
    docViewModel: DocViewModel,
    var mPath: String,
    annotationManager: AnnotationManager? = null,
    pageController: IPageController?,
    controllerListener: ControllerListener?,
) : ANormalViewController(
    context,
    scope,
    mControllerLayout,
    docViewModel,
    mPath,
    annotationManager,
    pageController,
    controllerListener
),
    OutlineListener, AViewController {

    private var relayoutBusy = false
    private var pendingRelayout = false

    override fun selectFont() {
        requestReflowStyle()
    }

    private fun requestReflowStyle() {
        if (relayoutBusy) {
            pendingRelayout = true
            return
        }
        relayoutBusy = true
        val style = FontCSSGenerator.getReflowStyle()
        val progress = documentView.getReadingProgress()
        instance.diskIO().execute {
            val ok = decodeService?.relayout(style) ?: false
            instance.mainThread().execute {
                if (ok) {
                    applyRelayoutResult(progress)
                } else {
                    Logcat.e("AEpubViewController", "relayout failed")
                }
                if (pendingRelayout) {
                    pendingRelayout = false
                    relayoutBusy = false
                    requestReflowStyle()
                } else {
                    relayoutBusy = false
                }
            }
        }
    }

    private fun applyRelayoutResult(progress: Float) {
        val list = decodeService?.pageSizeBean?.List ?: return
        if (list.isEmpty()) {
            return
        }
        mPageSizes = list
        val count = list.size
        val pos = (progress * count).toInt().coerceIn(0, count - 1)
        docViewModel.setPageCount(count)
        docViewModel.setCurrentPage(pos)
        documentView.reloadPages(progress)
        pageController?.update(count, pos)
    }
}
