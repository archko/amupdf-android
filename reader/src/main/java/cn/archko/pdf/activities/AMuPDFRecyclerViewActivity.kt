package cn.archko.pdf.activities

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.SparseArray
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.RelativeLayout
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.util.forEach
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import cn.archko.pdf.R
import cn.archko.pdf.controller.AEpubViewController
import cn.archko.pdf.controller.ANormalViewController
import cn.archko.pdf.controller.AScanReflowViewController
import cn.archko.pdf.controller.ATextReflowViewController
import cn.archko.pdf.controller.ATextViewController
import cn.archko.pdf.controller.ControllerListener
import cn.archko.pdf.controller.EpubPageController
import cn.archko.pdf.controller.IPageController
import cn.archko.pdf.controller.PageControllerListener
import cn.archko.pdf.controller.PdfPageController
import cn.archko.pdf.controller.TextPageController
import cn.archko.pdf.controller.TtsDataCallback
import cn.archko.pdf.controller.ViewMode
import com.archko.reader.pdf.cache.ImageCache
import cn.archko.pdf.core.cache.BitmapPool
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.common.Event
import cn.archko.pdf.core.common.GlobalEvent
import cn.archko.pdf.core.common.IntentFile
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.common.StatusBarHelper
import cn.archko.pdf.core.entity.BookProgress
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.entity.PathConfig
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.core.listeners.DataListener
import cn.archko.pdf.core.utils.Utils
import cn.archko.pdf.dialogs.AIPageDialog
import cn.archko.pdf.dialogs.DrawConfigDialog
import cn.archko.pdf.dialogs.ManualCropDialog
import cn.archko.pdf.fragments.BookmarkEditDialog
import cn.archko.pdf.fragments.OutlineTabFragment
import cn.archko.pdf.fragments.SleepTimerDialog
import cn.archko.pdf.fragments.TtsTextFragment
import cn.archko.pdf.listeners.AViewController
import cn.archko.pdf.listeners.OutlineListener
import cn.archko.pdf.tts.TtsForegroundService
import cn.archko.pdf.viewmodel.AIViewModel
import cn.archko.pdf.viewmodel.BookmarkViewModel
import cn.archko.pdf.viewmodel.DocViewModel
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import cn.archko.pdf.decode.DocDecodeService
import com.archko.reader.pdf.entity.OutlineLink
import vn.chungha.flowbus.busEvent

/**
 * @author: archko 2019/8/25 :12:43
 */
class AMuPDFRecyclerViewActivity : AnalysticActivity(), OutlineListener {
    private var mPath: String? = null

    private var controllerListener: ControllerListener? = null

    private var isDocLoaded: Boolean = false
    private var isResumed: Boolean = false

    private var documentLayout: FrameLayout? = null
    private var viewController: AViewController? = null
    private val docViewModel: DocViewModel = DocViewModel()
    private val bookmarkViewModel: BookmarkViewModel = BookmarkViewModel()
    private val aiViewModel: AIViewModel = AIViewModel()
    private var annotationManager: AnnotationManager? = null
    private var pageController: IPageController? = null

    private var pathConfig: PathConfig = PathConfig()
    private var outlineLinks = mutableListOf<OutlineLink>()
    private var outlineTabFragment: OutlineTabFragment? = null
    private lateinit var mReflowLayout: RelativeLayout
    private lateinit var mContentView: View
    private lateinit var ttsLayout: View
    private lateinit var ttsPlay: View
    private lateinit var ttsClose: View
    private lateinit var ttsCircle: View
    private lateinit var ttsSleep: View
    private lateinit var ttsText: View
    private val viewControllerCache: SparseArray<AViewController> = SparseArray<AViewController>()
    private var viewMode: ViewMode = ViewMode.CROP
    private var ttsMode = false
    private val handler = Handler(Looper.getMainLooper())
    private var pendingPos = -1
    private var sessionStartTime: Long = 0L

    private val coroutineScope = CoroutineScope(Dispatchers.Main + Job())
    private var annotationsJob: Job? = null

    // TTS数据缓存
    private var cachedTtsData: List<ReflowBean>? = null

    // TTS服务绑定
    private var ttsService: TtsForegroundService? = null
    private var isTtsServiceBound = false
    private val ttsServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val ttsBinder = binder as? TtsForegroundService.TtsServiceBinder
            ttsService = ttsBinder?.getService()
            isTtsServiceBound = true
            ttsService?.setProgressListener(object : TtsForegroundService.TtsProgressListener {
                override fun onStart(bean: ReflowBean) {
                    try {
                        val arr = bean.page!!.split("-")
                        val page = Utils.parseInt(arr[0])
                        if (!isResumed) {
                            pendingPos = page
                            docViewModel.bookProgress?.progress = pendingPos
                            docViewModel.saveBookProgress(page)
                            return
                        }
                        viewController?.setSpeakingPage(page)
                        val current = getCurrentPos()
                        if (current != page) {
                            onSelectedOutline(page)
                        }
                    } catch (e: Exception) {
                        Logcat.e(e)
                    }
                }

                override fun onDone(bean: ReflowBean) {
                    resetSpeakingPage(-1)
                }

                override fun onFinish() {
                    handler.post {
                        closeTts()
                    }
                }
            })
            Logcat.d(TAG, "TTS service connected")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            ttsService = null
            isTtsServiceBound = false
            Logcat.d(TAG, "TTS service disconnected")
        }
    }

    /**
     * 用AMupdf打开,传入强制切边参数,如果是-1,是没有设置,如果设置1表示强制切边,如果是0不切边,让切边按钮失效
     */
    private var forceCropParam = -1

    public override fun onCreate(savedInstanceState: Bundle?) {
        isLive = true
        super.onCreate(savedInstanceState)

        if (null != savedInstanceState) {
            mPath = savedInstanceState.getString("path", null)
        }

        parseIntent()

        Logcat.d("path:" + mPath!!)

        if (TextUtils.isEmpty(mPath)) {
            Toast.makeText(
                this@AMuPDFRecyclerViewActivity,
                "error file path",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        clean()

        loadBook()
        initView()

        createControls()

        initTouchParams()

        initViewController()

        viewController?.init()
        //updateControls()

        // 绑定TTS服务
        bindTtsService()
    }

    private fun clean() {
        val mmkv = MMKV.mmkvWithID("seekArc")
        mmkv.remove("progress")
        BitmapPool.getInstance().clear()
        ImageCache.clear()
    }

    private fun parseIntent() {
        if (null == intent) {
            finish()
            return
        }
        val oldPath = mPath
        if (TextUtils.isEmpty(mPath)) {
            mPath = intent.getStringExtra("path")
            if (TextUtils.isEmpty(mPath)) {
                if (Intent.ACTION_VIEW == intent.action) {
                    val uri = getIntent().data
                    val path = IntentFile.getPath(this, uri)
                    mPath = path
                } else {
                    mPath = intent.getStringExtra("path")
                }
            }
        }

        // 如果文档路径改变，清空TTS缓存
        if (!TextUtils.isEmpty(oldPath) && oldPath != mPath) {
            clearTtsDataCache()
            Logcat.d(TAG, "Cleared TTS cache due to document change")
        }
    }

    private fun loadBook() {
        annotationManager = AnnotationManager(mPath)
        // 阅读进度保存了方向与页内偏移,必须在创建控制器和视图前加载完成.
        runBlocking {
            docViewModel.loadBookProgressByPath(mPath!!)
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                mPath!!.run {
                    bookmarkViewModel.loadBookmarks(this)
                    aiViewModel.loadAllConversations(this)
                }
            }
        }
    }

    private fun initView() {
        StatusBarHelper.hideSystemUI(this)
        StatusBarHelper.setStatusBarImmerse(window)
        setFullScreen()

        applyInitialScreenOrientation()

        setContentView(R.layout.reader)

        forceCropParam = intent.getIntExtra("forceCropParam", -1)

        mContentView = findViewById(R.id.content)
        ttsLayout = findViewById(R.id.tts_layout)
        ttsPlay = findViewById(R.id.ttsPlay)
        ttsClose = findViewById(R.id.ttsClose)
        ttsCircle = findViewById(R.id.ttsCircle)
        ttsSleep = findViewById(R.id.ttsSleep)
        ttsText = findViewById(R.id.ttsText)
        mReflowLayout = findViewById(R.id.reflow_layout)

        documentLayout = findViewById(R.id.document_layout)
    }

    private fun applyInitialScreenOrientation() {
        val savedOrientation = docViewModel.bookProgress?.screenOrientation ?: -1
        requestedOrientation = when (savedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT ->
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ->
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> {
                val portrait =
                resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                if (portrait) {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
            }
        }
    }

    private fun updateControls() {
        pageController?.apply {
            setOrientation(docViewModel.bookProgress?.scrollOrientation ?: 1)
            updateTitle(mPath)
            update(docViewModel.getPageCount(), getCurrentPos())
            /*showReflow(docViewModel.getReflow())
            showReflowImage(docViewModel.getReflow())
            orientation = docViewModel.bookProgress?.scrollOrientation ?: 1
            if (IntentFile.isText(mPath!!)) {
                reflowButton.visibility = View.GONE
                autoCropButton.visibility = View.GONE
                outlineButton.visibility = View.GONE
                oriButton.visibility = View.VISIBLE
                imageButton.visibility = View.GONE
            } else if (IntentFile.isMuPdf(mPath!!)) {
                reflowButton.visibility = View.VISIBLE
                imageButton.visibility = View.VISIBLE
                autoCropButton.visibility = View.VISIBLE
                outlineButton.visibility = View.VISIBLE
            } else {
                reflowButton.visibility = View.VISIBLE
                imageButton.visibility = View.VISIBLE
                autoCropButton.visibility = View.VISIBLE
                outlineButton.visibility = View.VISIBLE
            }
            if (IntentFile.isReflowable(mPath!!)) {
                imageButton.visibility = View.GONE
            }
            if (viewMode == ViewMode.REFLOW_SCAN) {
                oriButton.visibility = View.GONE
            }
            updatePageProgress(getCurrentPos())*/
        }
    }

    private fun setFullScreen() {
        window.requestFeature(Window.FEATURE_NO_TITLE)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
    }

    private fun initTouchParams() {
        val view = documentLayout!!
        var margin = view.height
        margin = if (margin <= 0) {
            ViewConfiguration.get(this).scaledTouchSlop * 2
        } else {
            (margin * 0.03).toInt()
        }
        controllerListener = object : ControllerListener {
            override fun onSingleTapConfirmed(ev: MotionEvent?, currentPage: Int) {
                if (!isDocLoaded) {
                    return
                }

                var showFlag = false
                if (pageController?.visibility() == View.VISIBLE) {
                    pageController?.hide()
                    showFlag = true
                }
                if (mReflowLayout.isVisible) {
                    mReflowLayout.visibility = View.GONE
                    showFlag = true
                }
                if (!showFlag) {
                    viewController?.onSingleTap(ev, margin)
                }
            }

            override fun onDoubleTap(ev: MotionEvent?, currentPage: Int): Boolean {
                if (!isDocLoaded) {
                    return false
                }
                if (viewMode == ViewMode.REFLOW || viewMode == ViewMode.REFLOW_SCAN
                    || viewMode == ViewMode.TEXT
                ) {
                    var showFlag = false
                    if (pageController?.visibility() == View.VISIBLE) {
                        pageController?.hide()
                        showFlag = true
                    }
                    if (mReflowLayout.isVisible) {
                        mReflowLayout.visibility = View.GONE
                        showFlag = true
                    }
                    if (!showFlag) {
                        pageController?.apply {
                            updateControls()
                            show()
                        }
                        viewController?.getCurrentPos()
                        ?.let { pageController?.updatePageProgress(it) }
                        mReflowLayout.visibility = View.VISIBLE
                    }
                } else {
                    if (mReflowLayout.isVisible) {
                        mReflowLayout.visibility = View.GONE
                    }
                    if (pageController?.visibility() == View.VISIBLE) {
                        pageController?.hide()
                        viewController?.getCurrentPos()
                        ?.let { pageController?.updatePageProgress(it) }
                    } else {
                        if (viewController?.onSingleTap(ev, margin) != true) {
                            pageController?.apply {
                                updateControls()
                                show()
                            }
                        }
                    }
                }
                return true
            }

            override fun doLoadedDoc(count: Int, pos: Int, outlineLinks: List<OutlineLink>?) {
                this@AMuPDFRecyclerViewActivity.doLoadDoc(count, pos, outlineLinks)
            }

            override fun reloadDoc() {
                applyViewMode(getCurrentPos())
            }
        }
    }

    private fun addDocumentView() {
        documentLayout?.removeAllViews()
        val lap: FrameLayout.LayoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        documentLayout?.addView(viewController?.getDocumentView(), lap)
    }

    private fun initViewController(): Boolean {
        if (IntentFile.isText(mPath!!)) {
            viewMode = ViewMode.TEXT
        } else {
            val reflow = docViewModel.getReflow()
            viewMode = if (reflow == BookProgress.REFLOW_TXT) {
                if (IntentFile.isReflowable(mPath!!)) {
                    ViewMode.TEXT
                } else {
                    ViewMode.REFLOW
                }
            } else if (reflow == BookProgress.REFLOW_SCAN) {
                ViewMode.REFLOW_SCAN
            } else if (docViewModel.checkCrop()) {
                ViewMode.CROP
            } else {
                ViewMode.NORMAL
            }
        }

        if (viewMode != ViewMode.REFLOW && viewMode != ViewMode.REFLOW_SCAN) {
            if (forceCropParam > -1) {
                val mode = when (forceCropParam) {
                    1 -> CropMode.AUTO
                    2 -> CropMode.MANUAL
                    else -> CropMode.NONE
                }
                docViewModel.storeCropMode(mode)
            }
        }

        val aViewController = ViewControllerFactory.getOrCreateViewController(
            viewControllerCache,
            lifecycleScope,
            viewMode,
            this@AMuPDFRecyclerViewActivity,
            mReflowLayout,
            docViewModel,
            mPath!!,
            annotationManager,
            pageController!!,
            controllerListener
        )

        viewController?.onDestroy()
        val old = viewController
        viewController = aViewController
        Logcat.d("initViewController:$old, $viewController, controller:$viewController")

        // 新的 DocumentView 默认是单列布局
        pageController?.setTwoColumn(false)
        addDocumentView()

        setReflowButton(docViewModel.getReflow())

        return true
    }

    //===========================================

    private fun ocr() {
        if (docViewModel.getReflow() != BookProgress.REFLOW_NO) {
            Toast.makeText(
                this@AMuPDFRecyclerViewActivity,
                "已经是文本",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val pos = viewController?.getCurrentPos()
        if (pos != null) {
            startOcrActivity(
                this@AMuPDFRecyclerViewActivity,
                viewController?.getCurrentBitmap(),
                null,
                pos
            )
        }
    }

    private fun applyViewMode(pos: Int) {
        BitmapPool.getInstance().clear()
        ImageCache.clear()

        docViewModel.setCurrentPage(pos)

        createControls()
        updateControls()

        if (!initViewController()) {
            viewController?.notifyDataSetChanged()
            return
        }

        viewController?.init()
    }

    private fun doLoadDoc(count: Int, pos: Int, outlineLinks: List<OutlineLink>?) {
        try {
            pageController?.apply {
                update(count, pos)
            }

            if (outlineLinks != null) {
                this.outlineLinks.addAll(outlineLinks)
            }
            setupOutline(pos)

            isDocLoaded = true

            // 开始阅读会话统计
            sessionStartTime = System.currentTimeMillis()
            lifecycleScope.launch {
                bookmarkViewModel.startSession(mPath!!, count)
            }

            val sp = getSharedPreferences(PREF_READER, MODE_PRIVATE)
            val isFirst = sp.getBoolean(PREF_READER_KEY_FIRST, true)
            if (isFirst) {
                showOutline()

                sp.edit {
                    putBoolean(PREF_READER_KEY_FIRST, false)
                }
            }

            //checkout bookmark
        } catch (e: Exception) {
            e.printStackTrace()
            finish()
        } finally {
        }
    }

    private fun setupOutline(currentPos: Int?) {
        if (null == outlineTabFragment) {
            outlineTabFragment = OutlineTabFragment()
        }
    }

    /**
     * epub/mobi/doc/docx/pptx 等可以从 MuPDF 提取文本的格式进入纯文本控制器,
     * 其它格式保持原来的图片重排.
     */
    private fun toggleReflow() {
        if (!IntentFile.isReflowable(mPath!!)) {
            toggleReflowImage()
            return
        }
        val reflow = docViewModel.getReflow()
        if (viewMode == ViewMode.TEXT || reflow == BookProgress.REFLOW_TXT) {
            docViewModel.storeReflow(BookProgress.REFLOW_NO)
            viewMode = if (docViewModel.checkCrop()) {
                ViewMode.CROP
            } else {
                ViewMode.NORMAL
            }
            if (mReflowLayout.isVisible) {
                mReflowLayout.visibility = View.GONE
            }
        } else {
            viewMode = ViewMode.TEXT
            docViewModel.storeReflow(BookProgress.REFLOW_TXT)
        }

        applyViewMode(getCurrentPos())
    }

    private fun toggleReflowImage() {
        val reflow = docViewModel.getReflow()
        if (reflow == BookProgress.REFLOW_SCAN) {
            docViewModel.storeReflow(BookProgress.REFLOW_NO)
            viewMode = if (docViewModel.checkCrop()) {
                ViewMode.CROP
            } else {
                ViewMode.NORMAL
            }
        } else {
            viewMode = ViewMode.REFLOW_SCAN
            docViewModel.storeReflow(BookProgress.REFLOW_SCAN)
        }
        if (mReflowLayout.isVisible) {
            mReflowLayout.visibility = View.GONE
        }

        applyViewMode(getCurrentPos())
    }

    private fun setReflowButton(reflow: Int) {
        pageController?.setReflowButton(reflow)
        val pos = getCurrentPos()
        if (pos > 0) {
            viewController?.scrollToPosition(pos + 1)
        }
    }

    private val pageListener = object : PageControllerListener {
        override fun toggleReflow() {
            this@AMuPDFRecyclerViewActivity.toggleReflow()
        }

        override fun toggleReflowImage() {
            this@AMuPDFRecyclerViewActivity.toggleReflowImage()
        }

        override fun toggleCrop() {
            this@AMuPDFRecyclerViewActivity.toggleCrop()
        }

        override fun onCropModeSelected(mode: Int) {
            this@AMuPDFRecyclerViewActivity.onCropModeSelected(mode)
        }

        override fun showOutline() {
            this@AMuPDFRecyclerViewActivity.showOutline()
        }

        override fun gotoPage(page: Int) {
            viewController?.scrollToPosition(page)
        }

        override fun back() {
            this@AMuPDFRecyclerViewActivity.finish()
        }

        override fun changeOrientation(ori: Int) {
            changeOri(ori)
        }

        override fun changeScreenOrientation() {
            this@AMuPDFRecyclerViewActivity.changeScreenOrientation()
        }

        override fun toggleTts() {
            if (!ttsMode) {
                if (ttsService != null && ttsService?.isInitialized == true) {
                    ttsLayout.visibility = View.VISIBLE
                    ttsMode = true
                    startTts()
                } else {
                    Logcat.e(TAG, "TTS服务未初始化")
                    Toast.makeText(
                        this@AMuPDFRecyclerViewActivity,
                        getString(R.string.tts_failed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        override fun setSelection(selection: Boolean) {
            viewController?.setSelection(selection)
        }

        override fun setDraw(draw: Boolean) {
            viewController?.setDraw(draw)
            if (draw) {
                updateUndoRedoButtons()
            }
        }

        override fun ai() {
            this@AMuPDFRecyclerViewActivity.ai()
        }

        override fun bookmark() {
            this@AMuPDFRecyclerViewActivity.editBookmark()
        }

        override fun ocr() {
            this@AMuPDFRecyclerViewActivity.ocr()
        }

        override fun prev(string: String?) {
            viewController?.prev(string)
        }

        override fun next(string: String?) {
            viewController?.next(string)
        }

        override fun clearSearch() {
            viewController?.clearSearch()
        }

        override fun showSearch() {
            viewController?.showSearch()
        }

        override fun preview() {
            viewController?.toggleThumbnail()
        }

        override fun selectFont() {
            viewController?.selectFont()
        }

        override fun showDrawConfig() {
            showDrawConfigDialog()
        }

        override fun undoDraw() {
            annotationManager?.undo()
            viewController?.setInvalidate()
            updateUndoRedoButtons()
        }

        override fun redoDraw() {
            annotationManager?.redo()
            viewController?.setInvalidate()
            updateUndoRedoButtons()
        }

        override fun setTwoColumn(twoColumn: Boolean) {
            (viewController as? ANormalViewController)?.setTwoColumn(twoColumn)
        }
    }

    private fun createControls() {
        if (IntentFile.isText(mPath!!)) {
            if (pageController is TextPageController) {
            } else {
                pageController = TextPageController(
                    mContentView,
                    docViewModel,
                    pageListener
                )
            }
        } else if (IntentFile.isReflowable(mPath!!) || IntentFile.isMobi(mPath!!)) {
            if (pageController is EpubPageController) {
            } else {
                pageController = EpubPageController(
                    mContentView,
                    docViewModel,
                    pageListener
                )
            }
        } else {
            if (pageController is PdfPageController) {
            } else {
                pageController = PdfPageController(
                    mContentView,
                    docViewModel,
                    pageListener
                )
            }
        }
    }

    private fun startTts() {
        ttsPlay.setOnClickListener {
            if (ttsService?.isSpeaking == true) {
                ttsService?.stop()
                resetSpeakingPage(-1)
            } else {
                startSpeakingFromCurrentPage()
            }
        }
        ttsClose.setOnClickListener {
            closeTts()
        }
        ttsCircle.setOnClickListener {
            locatePage()
        }
        ttsSleep.setOnClickListener {
            SleepTimerDialog(object : SleepTimerDialog.TimeListener {
                override fun onTime(minute: Int) {
                    Logcat.d("TTS.sleep.onTime()")
                    handler.removeCallbacks(closeRunnable)
                    handler.postDelayed(closeRunnable, (minute * 60000).toLong())
                }
            }).showDialog(this)
        }
        ttsText.setOnClickListener {
            if (cachedTtsData.isNullOrEmpty()) {
                viewController?.decodePageForTts(getCurrentPos(), object : TtsDataCallback {
                    override fun onTtsDataReady(data: List<ReflowBean>) {
                        cachedTtsData = data
                        showTtsTextSelectionDialog(data)
                    }
                })
            } else {
                showTtsTextSelectionDialog(cachedTtsData!!)
            }
        }

        startSpeakingFromCurrentPage()
    }

    fun resetSpeakingPage(page: Int) {
        handler.post {
            viewController?.setSpeakingPage(page)
        }
    }

    private fun locatePage() {
        val first = ttsService?.currentBean?.page?.let { page ->
            Utils.parseInt(page.split("-")[0])
        } ?: -1
        if (first >= 0) {
            pendingPos = first
            locatePageForTTS()
            resetSpeakingPage(pendingPos)
        }
    }

    private val closeRunnable = Runnable { closeTts() }

    private fun closeTts() {
        handler.post {
            ttsLayout.visibility = View.GONE
            ttsMode = false
            val first = ttsService?.currentBean?.page?.let { page ->
                Utils.parseInt(page.split("-")[0])
            } ?: -1
            if (first >= 0) {
                pendingPos = first
            }
            if (isResumed) {
                locatePageForTTS()
            }
            resetSpeakingPage(-1)
            ttsService?.stop()
        }
    }

    private fun changeOri(ori: Int) {
        docViewModel.storeScrollOrientation(ori)
        viewController?.setOrientation(ori)
    }

    private fun changeScreenOrientation() {
        val currentlyPortrait =
            resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val targetOrientation = if (currentlyPortrait) {
            // 横屏允许传感器在两个横屏方向之间自动旋转
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        requestedOrientation = targetOrientation
        docViewModel.storeScreenOrientation(targetOrientation)
        handler.postDelayed({
            pageController?.updateScreenOrientation()
            StatusBarHelper.hideSystemUI(this)
            StatusBarHelper.setStatusBarImmerse(window)
        }, 150)
    }

    private fun showOutline() {
        OutlineTabFragment.showDialog(
            this,
            bookmarkViewModel,
            annotationManager,
            getCurrentPos(),
            outlineLinks,
            mPath ?: "",
            aiViewModel = aiViewModel,
            onItemClick = { page ->
                onSelectedOutline(page)
            },
        )
    }

    private fun toggleCrop() {
        val prefCrop = !docViewModel.checkCrop()
        onCropModeSelected(if (prefCrop) CropMode.AUTO else CropMode.NONE)
    }

    private fun onCropModeSelected(mode: Int) {
        val flag = viewMode == ViewMode.REFLOW || viewMode == ViewMode.REFLOW_SCAN
                || viewMode == ViewMode.TEXT
        if (flag) {
            return
        }
        val currentMode = docViewModel.getCropMode()
        if (mode != CropMode.MANUAL && mode == currentMode) {
            return
        }
        val pos = getCurrentPos()
        val decodeService = (viewController as? ANormalViewController)?.decodeService
        if (mode == CropMode.MANUAL) {
            val hasManual = decodeService?.pageList?.any { it.manualCropBounds != null } == true
            if (currentMode == CropMode.MANUAL || !hasManual) {
                showManualCropDialog(pos, decodeService)
                return
            }
        }
        docViewModel.storeCropMode(mode)
        viewMode = if (CropMode.isEnabled(mode)) ViewMode.CROP else ViewMode.NORMAL
        applyViewMode(pos)
        setReflowButton(docViewModel.getReflow())
    }

    private fun showManualCropDialog(pos: Int, decodeService: DocDecodeService?) {
        val ds = decodeService ?: return
        val aPage = ds.getAPage(pos)
        val controller = viewController as? ANormalViewController
        ManualCropDialog()
            .withPage(aPage, ds)
            .withListener { rect: Rect ->
                controller?.applyManualCrop(rect, null)
                onManualCropApplied()
            }
            .withParityListener { rect: Rect ->
                controller?.applyManualCrop(rect, aPage.index % 2)
                onManualCropApplied()
            }
            .show(supportFragmentManager, "ManualCropDialog")
    }

    private fun onManualCropApplied() {
        docViewModel.storeCropMode(CropMode.MANUAL)
        viewMode = ViewMode.CROP
        applyViewMode(getCurrentPos())
        setReflowButton(docViewModel.getReflow())
    }

    private fun ai() {
        lifecycleScope.launch {
            val pageIndex = getCurrentPos()
            val content = withContext(Dispatchers.IO) {
                val list = viewController?.getCurrentContent(pageIndex, pageIndex)
                val sb = StringBuilder()
                if (list != null) {
                    for (str in list) {
                        sb.append(str)
                    }
                }
                sb.toString()
            }

            val dialog = AIPageDialog.newInstance(mPath!!, pageIndex, content, aiViewModel)
            dialog.show(supportFragmentManager, "aiDialog")
        }
    }

    private fun editBookmark() {
        lifecycleScope.launch {
            val pageIndex = getCurrentPos()
            val existingBookmark = withContext(Dispatchers.IO) {
                bookmarkViewModel.getBookmarkAtPage(mPath ?: "", pageIndex)
            }

            val dialog = BookmarkEditDialog.showDialog(
                pageIndex = pageIndex,
                path = mPath ?: "",
                bookmarkViewModel = bookmarkViewModel,
                existingBookmark = existingBookmark
            )
            dialog.show(supportFragmentManager, "BookmarkEditDialog")
        }
    }

    private fun showDrawConfigDialog() {
        val dialog = DrawConfigDialog().withConfig(
            pathConfig.color,
            pathConfig.strokeWidth,
            pathConfig.drawType
        ).withListener { color, width, drawType ->
            pathConfig.color = color
            pathConfig.strokeWidth = width
            pathConfig.drawType = drawType
            viewController?.setDrawConfig(pathConfig)
        }
        dialog.show(supportFragmentManager, "DrawConfigDialog")
    }

    private fun updateUndoRedoButtons() {
        if (annotationManager != null && pageController != null) {
            pageController!!.updateUndoRedoButtons(
                annotationManager!!.canUndo.value,
                annotationManager!!.canRedo.value
            )
        }
    }

    private fun getCurrentPos(): Int {
        if (null == viewController) {
            return 0
        }
        return viewController!!.getCurrentPos()
    }

    override fun onSelectedOutline(index: Int) {
        viewController?.onSelectedOutline(index)
        updateProgress(index)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        viewController?.onConfigurationChanged(newConfig)
        pageController?.updateScreenOrientation()
    }

    private fun updateProgress(index: Int) {
        if (isDocLoaded && pageController?.visibility() == View.VISIBLE) {
            pageController?.updatePageProgress(index)
        }
    }

    //--------------------------------------

    private fun startObservingAnnotations() {
        annotationsJob?.cancel()
        annotationsJob = coroutineScope.launch {
            annotationManager?.canUndo?.collectLatest { canUndo ->
                pageController?.updateUndoRedoButtons(canUndo, annotationManager!!.canRedo.value)
            }
            annotationManager?.canRedo?.collectLatest { canRedo ->
                pageController?.updateUndoRedoButtons(annotationManager!!.canRedo.value, canRedo)
            }
        }
    }

    private fun stopObservingAnnotations() {
        annotationsJob?.cancel()
        annotationsJob = null
    }

    override fun onDestroy() {
        // 结束阅读会话统计
        if (isDocLoaded && sessionStartTime > 0) {
            val sessionDuration = (System.currentTimeMillis() - sessionStartTime) / 1000 // 转换为秒
            val currentPage = getCurrentPos()
            val bookmarkCount = bookmarkViewModel.currentPathBookmarks.value.size
            bookmarkViewModel.endSession(
                path = mPath!!,
                sessionDuration = sessionDuration,
                currentPage = currentPage,
                bookmarkCount = bookmarkCount
            )
        }

        super.onDestroy()

        viewController?.onDestroy()

        isDocLoaded = false
        busEvent(GlobalEvent(Event.ACTION_STOPPED, mPath))

        viewControllerCache.forEach { key, value -> value.onDestroy() }

        // 解绑TTS服务
        unbindTtsService()
        ttsService?.stop()

        BitmapPool.getInstance().clear()
        ImageCache.clear()
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        viewController?.onResume()
        lifecycleScope.launch {
            var keepOn = false
            var fullscreen = true
            withContext(Dispatchers.IO) {
                keepOn = PdfOptionRepository.getKeepOn()
                fullscreen = PdfOptionRepository.getFullscreen()
            }

            if (keepOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            if (fullscreen) {
                window.setFlags(
                    WindowManager.LayoutParams.FLAG_FULLSCREEN,
                    WindowManager.LayoutParams.FLAG_FULLSCREEN
                )
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }
        }
        updateControls()
        Logcat.d("onResume $pendingPos")
        if (pendingPos >= 0) {
            locatePageForTTS()
            resetSpeakingPage(pendingPos)
        }
        startObservingAnnotations()
    }

    private fun locatePageForTTS() {
        handler.post {
            onSelectedOutline(pendingPos)
            pendingPos = -1
        }
    }

    override fun onPause() {
        super.onPause()
        isResumed = false
        if (ttsMode) {
            val first = ttsService?.currentBean?.page?.let { page ->
                Utils.parseInt(page.split("-")[0])
            } ?: -1
            if (first >= 0) {
                pendingPos = first
            }
        }
        viewController?.onPause()
        stopObservingAnnotations()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("path", mPath)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        mPath = savedInstanceState.getString("path", null)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            StatusBarHelper.hideSystemUI(this)
            StatusBarHelper.setStatusBarImmerse(window)
        }
    }

    //===========================================

    companion object {

        private const val TAG = "AMuPDFRecyclerViewActivity"
        const val PREF_READER = "pref_reader_amupdf"
        const val PREF_READER_KEY_FIRST = "pref_reader_key_first"

        fun startOcrActivity(context: Context, bitmap: Bitmap?, path: String?, pos: Int) {
            if (null == bitmap && TextUtils.isEmpty(path)) {
                return
            }
            //OcrActivity.start(context, bitmap, path, pos.toString())
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.setClassName(context, "com.baidu.ai.edge.ui.activity.OcrActivity")
            intent.putExtra("path", path)
            val key = System.currentTimeMillis().toString()
            ImageCache.addBitmap(key, bitmap!!)
            intent.putExtra("key", key)
            intent.putExtra("name", pos.toString())
            context.startActivity(intent)
        }
    }

    //===========================================

    internal object ViewControllerFactory {
        fun getOrCreateViewController(
            viewControllerCache: SparseArray<AViewController>,
            scope: CoroutineScope,
            viewMode: ViewMode,
            context: FragmentActivity,
            controllerLayout: RelativeLayout,
            docViewModel: DocViewModel,
            path: String,
            annotationManager: AnnotationManager?,
            pageSeekBarControls: IPageController,
            controllerListener: ControllerListener?,
        ): AViewController {
            //var aViewController = viewControllerCache.get(viewMode.ordinal)
            //if (null != aViewController) {
            //    return aViewController
            //}
            val aViewController = createViewController(
                scope,
                viewMode,
                context,
                controllerLayout,
                docViewModel,
                path,
                annotationManager,
                pageSeekBarControls,
                controllerListener,
            )
            //viewControllerCache.put(viewMode.ordinal, aViewController)

            return aViewController
        }

        fun createViewController(
            scope: CoroutineScope,
            viewMode: ViewMode,
            context: FragmentActivity,
            controllerLayout: RelativeLayout,
            docViewModel: DocViewModel,
            path: String,
            annotationManager: AnnotationManager?,
            pageController: IPageController,
            controllerListener: ControllerListener?,
        ): AViewController {
            if (viewMode == ViewMode.CROP) {
                if (IntentFile.isEpub(path) || IntentFile.isMobi(path)
                    || IntentFile.isDocx(path) || IntentFile.isDoc(path)
                ) {
                    return AEpubViewController(
                        context,
                        scope,
                        controllerLayout,
                        docViewModel,
                        path,
                        annotationManager,
                        pageController,
                        controllerListener,
                    )
                }
                return ANormalViewController(
                    context,
                    scope,
                    controllerLayout,
                    docViewModel,
                    path,
                    annotationManager,
                    pageController,
                    controllerListener,
                )
            } else if (viewMode == ViewMode.REFLOW) {
                return ATextReflowViewController(
                    context,
                    scope,
                    controllerLayout,
                    docViewModel,
                    path,
                    pageController,
                    controllerListener,
                )
            } else if (viewMode == ViewMode.REFLOW_SCAN) {
                return AScanReflowViewController(
                    context,
                    scope,
                    controllerLayout,
                    docViewModel,
                    path,
                    pageController,
                    controllerListener,
                )
            } else if (viewMode == ViewMode.TEXT) {
                return ATextViewController(
                    context,
                    scope,
                    controllerLayout,
                    docViewModel,
                    path,
                    pageController,
                    controllerListener,
                )
            } else {
                if (IntentFile.isEpub(path) || IntentFile.isMobi(path)
                    || IntentFile.isDocx(path) || IntentFile.isDoc(path)
                ) {
                    return AEpubViewController(
                        context,
                        scope,
                        controllerLayout,
                        docViewModel,
                        path,
                        annotationManager,
                        pageController,
                        controllerListener,
                    )
                }
                return ANormalViewController(
                    context,
                    scope,
                    controllerLayout,
                    docViewModel,
                    path,
                    annotationManager,
                    pageController,
                    controllerListener,
                )
            }
        }
    }

    // TTS服务管理
    private fun bindTtsService() {
        if (!isTtsServiceBound) {
            val intent = Intent(this, TtsForegroundService::class.java)
            bindService(intent, ttsServiceConnection, BIND_AUTO_CREATE)
            Logcat.d(TAG, "Binding TTS service")
        }
    }

    private fun unbindTtsService() {
        if (isTtsServiceBound) {
            Logcat.d(TAG, "Unbinding TTS service")
            unbindService(ttsServiceConnection)
            isTtsServiceBound = false
        }
    }

    // TTS 朗读功能
    private fun startSpeakingFromCurrentPage() {
        if (cachedTtsData.isNullOrEmpty()) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    viewController?.decodePageForTts(getCurrentPos(), object : TtsDataCallback {
                        override fun onTtsDataReady(data: List<ReflowBean>) {
                            cachedTtsData = data
                            val start = getCurrentPos()
                            processTtsDataFromCurrentPosition(data, start)
                        }
                    })
                }
            }
        } else {
            val start = getCurrentPos()
            processTtsDataFromCurrentPosition(cachedTtsData!!, start)
        }
    }

    private fun processTtsDataFromCurrentPosition(data: List<ReflowBean>, startPage: Int) {
        ttsService?.stop()
        var startIndex = 0
        for (i in data.indices) {
            val bean = data[i]
            if (bean.page != null) {
                try {
                    val arr = bean.page!!.split("-")
                    val page = arr[0].toInt()
                    if (page >= startPage) {
                        startIndex = i
                        break
                    }
                } catch (e: Exception) {
                    Logcat.e(TAG, "parse page error: ${bean.page}")
                }
            }
        }
        val subData =
            if (startIndex < data.size) data.subList(startIndex, data.size) else emptyList()
        if (subData.isNotEmpty()) {
            ttsService?.addToQueue(subData)
        }
    }

    private fun showTtsTextSelectionDialog(data: List<ReflowBean>) {
        TtsTextFragment.showCreateDialog(
            this,
            object : DataListener {
                override fun onSuccess(vararg args: Any?) {
                    val position = args[0] as Int
                    processTtsDataFromCurrentPosition(data, position)
                }

                override fun onFailed(vararg args: Any?) {
                }
            },
            data,
            getCurrentPos()
        )
    }

    private fun clearTtsDataCache() {
        cachedTtsData = null
    }
}
