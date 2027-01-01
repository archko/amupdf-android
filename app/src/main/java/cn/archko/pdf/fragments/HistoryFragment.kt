package cn.archko.pdf.fragments

import cn.archko.pdf.widgets.AppProgressDialog
import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.RelativeLayout
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cn.archko.mupdf.R
import cn.archko.pdf.adapters.BaseBookAdapter
import cn.archko.pdf.adapters.BookAdapter
import cn.archko.pdf.adapters.GridBookAdapter
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.App
import cn.archko.pdf.core.common.Event
import cn.archko.pdf.core.common.Event.Companion.ACTION_FAVORITED
import cn.archko.pdf.core.common.Event.Companion.ACTION_STOPPED
import cn.archko.pdf.core.common.Event.Companion.ACTION_UNFAVORITED
import cn.archko.pdf.core.common.GlobalEvent
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.entity.FileBean
import cn.archko.pdf.core.entity.ResponseHandler
import cn.archko.pdf.core.listeners.DataListener
import cn.archko.pdf.core.utils.LengthUtils
import cn.archko.pdf.core.utils.Utils
import cn.archko.pdf.utils.FetcherUtils
import cn.archko.pdf.core.widgets.ColorItemDecoration
import cn.archko.pdf.viewmodel.HistoryViewModel
import cn.archko.pdf.viewmodel.HistoryViewModel.Companion.STYLE_GRID
import cn.archko.pdf.viewmodel.HistoryViewModel.Companion.STYLE_LIST
import cn.archko.pdf.widgets.IMoreView
import cn.archko.pdf.widgets.ListMoreView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import vn.chungha.flowbus.busEvent
import java.io.File

/**
 * @description:history list
 * *
 * @author: archko 11-11-17
 */
class HistoryFragment : BrowserFragment() {

    private lateinit var mListMoreView: ListMoreView
    private var mStyle: Int = STYLE_LIST

    private lateinit var progressDialog: AppProgressDialog

    protected lateinit var historyViewModel: HistoryViewModel
    protected lateinit var backupViewModel: BackupViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        vn.chungha.flowbus.collectFlowBus<GlobalEvent>(scope = this, isSticky = true) {
            Logcat.d(TAG, "ACTION_STOPPED:${it.obj}")
            if (TextUtils.equals(ACTION_STOPPED, it.name)) {
                updateItem(it.obj as String)
            } else if (TextUtils.equals(ACTION_FAVORITED, it.name)) {
                updateItem(it.obj as FileBean)
            } else if (TextUtils.equals(ACTION_UNFAVORITED, it.name)) {
                updateItem(it.obj as FileBean)
            }
        }
        historyViewModel = HistoryViewModel()
        backupViewModel = BackupViewModel()

        progressDialog = AppProgressDialog(requireContext())
        progressDialog.setTitle("Waiting...")
        progressDialog.setMessage("Waiting...")
    }

    override fun initAdapter(): BaseBookAdapter {
        mStyle = PdfOptionRepository.getStyle()
        Logcat.d(TAG, "onCreate:$mStyle")

        if (mStyle == STYLE_LIST) {
            return BookAdapter(
                activity as Context,
                beanItemCallback,
                itemClickListener
            )
        } else {
            return GridBookAdapter(
                activity as Context,
                beanItemCallback,
                itemClickListener
            )
        }
    }

    override fun setupUi() {
        if (mStyle == STYLE_LIST) {
            recyclerView.layoutManager =
                LinearLayoutManager(activity, LinearLayoutManager.VERTICAL, false)
            recyclerView.addItemDecoration(ColorItemDecoration(requireContext()))
        } else {
            recyclerView.layoutManager = GridLayoutManager(activity, 3)
        }
    }

    override fun updateItem() {
        currentBean = null
    }

    private fun updateItem(path: String?) {
        var book: FileBean? = null
        if (!TextUtils.isEmpty(path) && null != bookAdapter) {
            for (fb in bookAdapter!!.currentList) {
                if (null != fb.file && TextUtils.equals(fb.file!!.absolutePath, path)) {
                    book = fb
                    break
                }
            }
        }
        if (book != null) {
            FetcherUtils.invalidateCover(requireContext(), book.file?.absolutePath)
            historyViewModel.updateItem(book)
        } else {
            onRefresh()
        }
    }

    private fun updateItem(fileBean: FileBean?) {
        if (fileBean?.bookProgress != null && null != bookAdapter) {
            for (fb in bookAdapter!!.currentList) {
                if (null != fb.bookProgress && fb.bookProgress!!._id == fileBean.bookProgress!!._id) {
                    fb.bookProgress!!.isFavorited = fileBean.bookProgress!!.isFavorited
                    break
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val newStyle = PdfOptionRepository.getStyle()
        if (newStyle != mStyle) {
            mStyle = newStyle
            applyStyle()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    override fun onBackPressed(): Boolean {
        return false
    }

    override fun onOptionSelected(menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.action_backup -> {
                backup()
                return true
            }

            R.id.action_config_webdav -> {
                configWebdav()
                return true
            }

            R.id.action_backup_webdav -> {
                backupToWebdav()
                return true
            }

            R.id.action_restore_webdav -> {
                restoreFromWebdav()
                return true
            }

            R.id.action_restore -> {
                restore()
                return true
            }
            /*R.id.action_extract -> extractImage(requireActivity())
            R.id.action_create -> createPdf(requireActivity())
            R.id.action_convert_epub -> convertToEpub(requireActivity())*/
            R.id.action_style -> {
                if (mStyle == STYLE_LIST) {
                    mStyle = STYLE_GRID
                } else {
                    mStyle = STYLE_LIST
                }
                PdfOptionRepository.setStyle(mStyle)
                applyStyle()
                return true
            }
        }
        return false
    }

    private fun backup() {
        progressDialog.show()
        historyViewModel.backupFromDb()
    }

    private fun configWebdav() {
        WebdavConfigFragment.showCreateDialog(requireActivity())
    }

    private fun backupToWebdav() {
        if (!backupViewModel.checkAndLoadUser()) {
            WebdavConfigFragment.showCreateDialog(requireActivity())
            return
        }
        progressDialog.show()
        lifecycleScope.launch {
            backupViewModel.backupToWebdav().flowOn(Dispatchers.IO).collectLatest {
                progressDialog.dismiss()
                if (it) {
                    Toast.makeText(App.instance, "Success", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(App.instance, "Failed", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun restoreFromWebdav() {
        if (!backupViewModel.checkAndLoadUser()) {
            WebdavConfigFragment.showCreateDialog(requireActivity())
            return
        }
        WebdavFragment.showWebdavDialog(activity, object :
            DataListener {
            override fun onSuccess(vararg args: Any?) {
                val path = args[0] as String
                progressDialog.show()
                lifecycleScope.launch {
                    backupViewModel.restoreFromWebdav(path)
                }
            }

            override fun onFailed(vararg args: Any?) {
            }
        })
    }

    private fun restore() {
        BackupFragment.showBackupDialog(activity, object :
            DataListener {
            override fun onSuccess(vararg args: Any?) {
                val file = args[0] as File
                progressDialog.show()
                historyViewModel.restoreToDb(file)
            }

            override fun onFailed(vararg args: Any?) {
            }
        })
    }

    private lateinit var fab: ImageView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = super.onCreateView(inflater, container, savedInstanceState)

        this.pathTextView.visibility = View.GONE
        recyclerView.addOnScrollListener(onScrollListener)
        mListMoreView = ListMoreView(recyclerView)

        addDecoration()

        fab = ImageButton(requireActivity())
        fab.setImageResource(cn.archko.pdf.R.drawable.ic_menu)
        fab.setBackgroundResource(cn.archko.pdf.R.drawable.button)
        fab.setOnClickListener { showPopupMenu(it) }

        if (view != null && view is ViewGroup) {
            val params = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            fab.layoutParams = params

            view.addView(fab)

            if (fab.layoutParams is RelativeLayout.LayoutParams) {
                val marginParams = fab.layoutParams as RelativeLayout.LayoutParams
                marginParams.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                marginParams.addRule(RelativeLayout.ALIGN_PARENT_RIGHT)
                marginParams.bottomMargin = Utils.dipToPixel(20f)
                marginParams.rightMargin = Utils.dipToPixel(20f)
                fab.layoutParams = marginParams
            }
        }

        addObserver()
        return view
    }

    private fun showPopupMenu(view: View) {
        val popupMenu = PopupMenu(activity, view)

        onPrepareCustomMenu(popupMenu)
        popupMenu.setOnMenuItemClickListener(menuClick)
        popupMenu.show()
    }

    private var menuClick = object : PopupMenu.OnMenuItemClickListener {
        override fun onMenuItemClick(item: MenuItem): Boolean {
            if (item.itemId == backupWebdavMenuItem) {
                backupToWebdav()
            } else if (item.itemId == restoreWebdavMenuItem) {
                restoreFromWebdav()
            } else if (item.itemId == backupMenuItem) {
                backup()
            } else if (item.itemId == restoreMenuItem) {
                restore()
            }
            return false
        }
    }

    private fun onPrepareCustomMenu(menuBuilder: PopupMenu) {
        menuBuilder.menu.add(
            0,
            backupWebdavMenuItem,
            0,
            getString(cn.archko.pdf.R.string.menu_backup_webdav)
        )
        menuBuilder.menu.add(
            0,
            restoreWebdavMenuItem,
            0,
            getString(cn.archko.pdf.R.string.menu_restore_webdav)
        )
        menuBuilder.menu.add(
            0,
            backupMenuItem,
            0,
            getString(cn.archko.pdf.R.string.menu_backup)
        )
        menuBuilder.menu.add(
            0,
            restoreMenuItem,
            0,
            getString(cn.archko.pdf.R.string.menu_restore)
        )
    }

    private fun applyStyle() {
        removeItemDecorations()
        if (mStyle == STYLE_LIST) {
            addDecoration()
            recyclerView.layoutManager =
                LinearLayoutManager(activity, LinearLayoutManager.VERTICAL, false)
            if (bookAdapter is GridBookAdapter) {
                bookAdapter = BookAdapter(
                    activity as Context,
                    beanItemCallback,
                    itemClickListener
                )
                recyclerView.adapter = bookAdapter
                bookAdapter?.notifyItemInserted(0)
                recyclerView.smoothScrollToPosition(0)
            }
        } else {
            addDecoration()
            recyclerView.layoutManager = GridLayoutManager(activity, 3)
            if (bookAdapter is BookAdapter) {
                bookAdapter = GridBookAdapter(
                    activity as Context,
                    beanItemCallback,
                    itemClickListener
                )
                recyclerView.adapter = bookAdapter
                bookAdapter?.notifyItemInserted(0)
                recyclerView.smoothScrollToPosition(0)
            }
        }
        onRefresh()
    }

    private fun addDecoration() {
        val decoration = DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL)
        AppCompatResources.getDrawable(requireContext(), cn.archko.pdf.R.drawable.divider_light)
            ?.let { decoration.setDrawable(it) }
        recyclerView.addItemDecoration(decoration)
    }

    private fun removeItemDecorations() {
        for (i in 0 until recyclerView.itemDecorationCount) {
            if (i < recyclerView.itemDecorationCount) {
                recyclerView.removeItemDecorationAt(i)
            }
        }
    }

    private fun reset() {
        historyViewModel.reset()
        currentBean = null
    }

    private fun getHistory() {
        mListMoreView.onLoadingStateChanged(IMoreView.STATE_LOADING)
        historyViewModel.loadFiles(historyViewModel.curPage, showExtension)
    }

    override fun onRefresh() {
        FetcherUtils.invalidateAllCovers(requireContext())
        reset()
        getHistory()
    }

    private fun addObserver() {
        historyViewModel.uiFileModel.observe(viewLifecycleOwner) { it ->
            updateHistoryBeans(it)
        }

        historyViewModel.uiBackupModel.observe(viewLifecycleOwner) { filepath ->
            progressDialog.dismiss()
            if (!LengthUtils.isEmpty(filepath)) {
                Logcat.d("", "file:$filepath")
                Toast.makeText(App.instance, "备份成功:$filepath", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(App.instance, "备份失败", Toast.LENGTH_LONG).show()
            }
        }

        historyViewModel.uiRestoreModel.observe(viewLifecycleOwner) { flag ->
            postRestore(flag)
        }
        backupViewModel.uiRestoreModel.observe(viewLifecycleOwner) { res ->
            when (res) {
                is ResponseHandler.Success<Boolean> -> {
                    postRestore(res.data)
                }

                is ResponseHandler.Failure -> {
                    postRestore(false)
                }

                else -> {
                }
            }
        }
    }

    private fun postRestore(flag: Boolean) {
        progressDialog.dismiss()
        if (flag) {
            Toast.makeText(App.instance, "恢复成功", Toast.LENGTH_LONG).show()
            onRefresh()
        } else {
            Toast.makeText(App.instance, "恢复失败", Toast.LENGTH_LONG).show()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun updateHistoryBeans(args: Array<Any>) {
        val totalCount = args[0] as Int
        val entryList = args[1] as ArrayList<FileBean>
        mSwipeRefreshWidget.isRefreshing = false
        bookAdapter?.submitList(entryList)
        bookAdapter?.notifyDataSetChanged()
        updateLoadingStatus(totalCount)
    }

    override fun remove(entry: FileBean) {
        if (entry.type == FileBean.RECENT) {
            //MobclickAgent.onEvent(activity, AnalysticsHelper.A_MENU, "remove")
            historyViewModel.removeRecent(entry.file!!.absolutePath)
        }
    }

    override fun removeAndClear(entry: FileBean) {
        historyViewModel.removeRecentAndClearCache(entry.file!!.absolutePath)
    }

    override fun clickItem2(entry: FileBean, view: View) {
        if (!entry.isDirectory && entry.type != FileBean.HOME) {
            selectedBean = entry
            prepareMenu(view, entry)
            return
        }
        selectedBean = null
    }

    private fun updateLoadingStatus(totalCount: Int) {
        Logcat.d(
            String.format(
                "total count:%s, adapter count:%s",
                totalCount,
                bookAdapter?.currentList?.size
            )
        )
        if (null != bookAdapter && bookAdapter!!.currentList.size > 0) {
            if (bookAdapter!!.currentList.size < totalCount) {
                mListMoreView.onLoadingStateChanged(IMoreView.STATE_NORMAL)
            } else {
                Logcat.d("bookAdapter!!.normalCount < totalCount")
                mListMoreView.onLoadingStateChanged(IMoreView.STATE_NO_MORE)
            }
        } else {
            Logcat.d("bookAdapter!!.normalCount <= 0")
            mListMoreView.onLoadingStateChanged(IMoreView.STATE_NO_MORE)
            val sp = requireContext().getSharedPreferences(PREF_BROWSER, Context.MODE_PRIVATE)
            val isFirst = sp.getBoolean(PREF_BROWSER_KEY_FIRST, true)
            if (isFirst) {
                busEvent(GlobalEvent(Event.ACTION_ISFIRST, true))
                sp.edit()
                    .putBoolean(PREF_BROWSER_KEY_FIRST, false)
                    .apply()
            }
        }
    }

    private val onScrollListener: RecyclerView.OnScrollListener =
        object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    if (mListMoreView.state == IMoreView.STATE_NORMAL
                        || mListMoreView.state == IMoreView.STATE_LOAD_FAIL
                    ) {
                        var isReachBottom = false
                        if (null == bookAdapter) {
                            return
                        }
                        val layoutManager = recyclerView.layoutManager
                        if (layoutManager is GridLayoutManager) {
                            Logcat.d("adapter", "layout:$layoutManager")
                            val rowCount = bookAdapter!!.itemCount / layoutManager.spanCount
                            val lastVisibleRowPosition =
                                layoutManager.findLastVisibleItemPosition() / layoutManager.spanCount
                            isReachBottom = lastVisibleRowPosition >= rowCount - 1
                        } else if (layoutManager is LinearLayoutManager) {
                            val lastVisibleItemPosition =
                                layoutManager.findLastVisibleItemPosition()
                            val rowCount = bookAdapter!!.itemCount
                            isReachBottom =
                                lastVisibleItemPosition >= rowCount - 1//- bookAdapter.headersCount - bookAdapter.footersCount
                        }
                        if (isReachBottom) {
                            mListMoreView.onLoadingStateChanged(IMoreView.STATE_LOADING)
                            loadMore()
                        }
                    }
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            }
        }

    private fun loadMore() {
        Logcat.d("loadMore")
        getHistory()
    }

    companion object {

        const val TAG = "HistoryFragment"
        const val PREF_BROWSER = "pref_browser"
        const val PREF_BROWSER_KEY_FIRST = "pref_browser_key_first"

        const val backupWebdavMenuItem = Menu.FIRST + 110
        const val restoreWebdavMenuItem = Menu.FIRST + 111
        const val backupMenuItem = Menu.FIRST + 112
        const val restoreMenuItem = Menu.FIRST + 113
    }
}
