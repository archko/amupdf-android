package cn.archko.pdf.imagedroid

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.RelativeLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import cn.archko.pdf.R
import cn.archko.pdf.core.common.AnnotationManager
import cn.archko.pdf.core.common.AppExecutors
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.common.StatusBarHelper
import com.archko.reader.pdf.component.DocumentView
import com.archko.reader.pdf.component.Horizontal
import com.archko.reader.pdf.component.Vertical
import com.archko.reader.pdf.cache.ImageCache
import cn.archko.pdf.core.cache.BitmapPool
import com.archko.reader.pdf.decoder.DecoderFactory
import com.archko.reader.pdf.decoder.internal.ImageDecoder

/**
 * Image album / directory viewer built on the new DocumentView.
 */
class AlbumViewerActivity : FragmentActivity() {

    private var documentView: DocumentView? = null
    private var decoder: ImageDecoder? = null
    private var pageCount = 1
    private var pageSlider: SeekBar? = null
    private var pageNumber: TextView? = null
    private var orientationButton: ImageButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StatusBarHelper.hideSystemUI(this)
        StatusBarHelper.setImmerseBarAppearance(window, true)
        val path: String = intent?.getStringExtra("path") ?: ""
        if (path.isBlank()) {
            finish()
            return
        }

        val container = RelativeLayout(this).apply {
            setBackgroundColor(Color.WHITE)
        }
        val documentView = DocumentView(this).apply {
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT
            )
        }
        this.documentView = documentView
        container.addView(documentView)

        val controls = layoutInflater.inflate(R.layout.seekbar, container, false)
        val controlsLp = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
        }
        controls.visibility = View.GONE
        container.addView(controls, controlsLp)
        pageSlider = controls.findViewById(R.id.seek_bar)
        pageNumber = controls.findViewById(R.id.page_num)
        orientationButton = controls.findViewById(R.id.oriButton)
        setupControls()
        setContentView(container)

        AppExecutors.instance.diskIO().execute {
            val opened = try {
                DecoderFactory.create(this, path)
            } catch (e: Exception) {
                null
            }
            AppExecutors.instance.mainThread().execute {
                if (opened == null || opened.pageCount == 0) {
                    Toast.makeText(this, "Open Failed", Toast.LENGTH_LONG).show()
                    finish()
                    return@execute
                }
                decoder = opened
                pageCount = opened.pageCount
                val pages = opened.aPageList ?: mutableListOf()
                var orientation = Vertical
                val first = pages.firstOrNull()
                if (first != null && first.height < first.width / 3f) {
                    orientation = Horizontal
                }
                documentView.setDocument(
                    list = pages,
                    decoder = opened,
                    annotationManager = AnnotationManager(path),
                    currentPath = path,
                    initialOrientation = orientation,
                    cropMode = CropMode.NONE,
                    initialPage = 0
                )
                documentView.onPageChanged = { page ->
                    updatePageProgress(page)
                }
                documentView.onDoubleTapToolbar = {
                    controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                }
                documentView.onSingleTap = {
                    if (controls.visibility == View.VISIBLE) {
                        controls.visibility = View.GONE
                        true
                    } else {
                        false
                    }
                }
                pageSlider?.max = (pageCount - 1).coerceAtLeast(0)
                updatePageProgress(0)
            }
        }
    }

    private fun setupControls() {
        pageSlider?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                pageNumber?.text = String.format("%s / %s", progress + 1, pageCount)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.progress?.let { goToPage(it) }
            }
        })
        orientationButton?.setOnClickListener {
            val view = documentView ?: return@setOnClickListener
            val newOrientation = if (view.getOrientation() == Vertical) Horizontal else Vertical
            view.setOriention(newOrientation)
            updateOrientationButton(newOrientation)
        }
    }

    private fun goToPage(page: Int) {
        documentView?.goToPage(page)
    }

    private fun updatePageProgress(page: Int) {
        pageNumber?.text = String.format("%d / %d", page + 1, pageCount)
        pageSlider?.progress = page
        updateOrientationButton(documentView?.getOrientation() ?: Vertical)
    }

    private fun updateOrientationButton(orientation: Int) {
        orientationButton?.setImageResource(
            if (orientation == Vertical) R.drawable.ic_vertical else R.drawable.ic_horizontal
        )
    }

    override fun onDestroy() {
        documentView?.release()
        documentView = null
        decoder = null
        // 关闭文档时同步清理全局缓存与位图池，先清 ImageCache 再清 BitmapPool。
        ImageCache.clear()
        BitmapPool.getInstance().clear()
        super.onDestroy()
    }
}
