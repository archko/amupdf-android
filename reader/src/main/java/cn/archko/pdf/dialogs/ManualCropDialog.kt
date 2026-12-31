package cn.archko.pdf.dialogs

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import cn.archko.pdf.R
import cn.archko.pdf.core.cache.BitmapPool
import cn.archko.pdf.core.common.AppExecutors.Companion.instance
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.widgets.ManualCropOverlayView
import cn.archko.pdf.decode.DocDecodeService
import kotlin.math.roundToInt

class ManualCropDialog : DialogFragment() {

    private var page: APage? = null
    private var decodeService: DocDecodeService? = null
    private var confirmListener: ((Rect) -> Unit)? = null
    private var parityListener: ((Rect) -> Unit)? = null
    private var previewBitmap: Bitmap? = null
    private var overlayView: ManualCropOverlayView? = null

    fun withPage(page: APage?, decodeService: DocDecodeService?): ManualCropDialog {
        this.page = page
        this.decodeService = decodeService
        return this
    }

    fun withListener(listener: (Rect) -> Unit): ManualCropDialog {
        this.confirmListener = listener
        return this
    }

    fun withParityListener(listener: (Rect) -> Unit): ManualCropDialog {
        this.parityListener = listener
        return this
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.AppTheme)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        dialog?.window?.apply {
            setBackgroundDrawable(ContextCompat.getDrawable(requireContext(), R.drawable.dialog_background))
            val dm = resources.displayMetrics
            setLayout(
                (dm.widthPixels * 0.92f).toInt(),
                (dm.heightPixels * 0.85f).toInt()
            )
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val lp = attributes
            lp.dimAmount = 0.5f
            attributes = lp
        }
        dialog?.setCanceledOnTouchOutside(true)
        return inflater.inflate(R.layout.dialog_manual_crop, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val aPage = page
        if (aPage == null) {
            dismiss()
            return
        }
        val overlay = view.findViewById<ManualCropOverlayView>(R.id.manual_crop_view)
        overlayView = overlay
        val progress = view.findViewById<ProgressBar>(R.id.crop_progress)
        val coords = view.findViewById<TextView>(R.id.crop_coords)
        overlay.setPage(
            aPage.width.roundToInt(),
            aPage.height.roundToInt(),
            aPage.manualCropBounds ?: aPage.autoCropBounds
        )
        updateCoords(coords, aPage, overlay.currentCropRect())
        overlay.onCropChanged = { rect ->
            updateCoords(coords, aPage, rect)
        }
        view.findViewById<View>(R.id.crop_cancel).setOnClickListener {
            dismiss()
        }
        view.findViewById<View>(R.id.crop_confirm).setOnClickListener {
            val rect = overlay.getCropPageRect()
            if (rect.width() > 0 && rect.height() > 0) {
                confirmListener?.invoke(rect)
                dismiss()
            }
        }
        val parityButton = view.findViewById<TextView>(R.id.crop_confirm_parity)
        val pageNumber = aPage.index + 1
        parityButton.text = getString(
            if (pageNumber % 2 == 1) R.string.crop_apply_odd_pages
            else R.string.crop_apply_even_pages
        )
        parityButton.setOnClickListener {
            val rect = overlay.getCropPageRect()
            if (rect.width() > 0 && rect.height() > 0) {
                parityListener?.invoke(rect)
                dismiss()
            }
        }
        val pageIndex = aPage.index
        val rootView = view
        instance.diskIO().execute {
            val bitmap = decodeService?.renderPagePreview(pageIndex, 1200)
            instance.mainThread().execute {
                if (!isAdded || rootView !== this@ManualCropDialog.view) {
                    if (bitmap != null) {
                        BitmapPool.getInstance().release(bitmap)
                    }
                    return@execute
                }
                progress.visibility = View.GONE
                previewBitmap = bitmap
                overlay.setBitmap(bitmap)
            }
        }
    }

    private fun updateCoords(view: TextView, page: APage, rect: RectF) {
        val left = (rect.left * page.width).roundToInt()
        val top = (rect.top * page.height).roundToInt()
        val right = (page.width - rect.right * page.width).roundToInt()
        val bottom = (page.height - rect.bottom * page.height).roundToInt()
        view.text = getString(R.string.manual_crop_coords, left, top, right, bottom)
    }

    override fun onDestroyView() {
        overlayView?.setBitmap(null)
        overlayView = null
        val bitmap = previewBitmap
        previewBitmap = null
        if (bitmap != null && !bitmap.isRecycled) {
            BitmapPool.getInstance().release(bitmap)
        }
        super.onDestroyView()
    }
}
