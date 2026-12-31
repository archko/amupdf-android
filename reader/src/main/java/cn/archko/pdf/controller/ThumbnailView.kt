package cn.archko.pdf.controller

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView;
import android.widget.Toast
import androidx.recyclerview.awidget.ARecyclerView
import androidx.recyclerview.awidget.GridLayoutManager
import androidx.recyclerview.awidget.LinearLayoutManager
import com.archko.reader.pdf.cache.ImageCache
import cn.archko.pdf.core.common.AppExecutors
import cn.archko.pdf.core.listeners.ClickListener
import cn.archko.pdf.decode.DocDecodeService
import cn.archko.pdf.decode.DocDecodeService.IView
import com.archko.reader.pdf.decoder.DecoderFactory
import com.archko.reader.pdf.decoder.internal.ImageDecoder

/**
 * @author: archko 2025/5/8 :14:34
 */
class ThumbnailView(
    private val context: Context,
    private val recyclerView: ARecyclerView,
    private val clickListener: ClickListener<View>
) {

    private var decodeService: DocDecodeService? = null
    private var pdfAdapter: MupdfAdapter? = null
    private var path: String? = null
    private var crop: Boolean = false
    var document: ImageDecoder? = null
    private var selectedPosition: Int = 0
    private var layoutManager: LinearLayoutManager? = null
    private var isLoading: Boolean = false
    private var released: Boolean = false

    private fun loadDoc() {
        val docPath = path ?: return
        if (isLoading || released) {
            return
        }
        isLoading = true
        AppExecutors.instance.diskIO().execute {
            val decoder = try {
                DecoderFactory.create(context, docPath)
            } catch (e: Exception) {
                null
            }
            if (null == decoder) {
                AppExecutors.instance.mainThread().execute {
                    isLoading = false
                    Toast.makeText(context, "open file error", Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val service = DocDecodeService(decoder)
            val iView = object : IView {
                override fun getWidth(): Int {
                    return recyclerView.width
                }

                override fun getHeight(): Int {
                    return recyclerView.height
                }
            }
            service.setContainerView(iView)
            val doc = service.open(docPath, true)
            AppExecutors.instance.mainThread().execute {
                isLoading = false
                if (released || null == doc) {
                    service.recycle()
                    if (!released) {
                        Toast.makeText(context, "open file error", Toast.LENGTH_SHORT).show()
                    }
                    return@execute
                }
                decodeService = service
                document = doc
                pdfAdapter = MupdfAdapter(
                    service,
                    context,
                    recyclerView,
                    crop,
                    clickListener
                )
                layoutManager = LinearLayoutManager(context)
                recyclerView.layoutManager = layoutManager
                recyclerView.adapter = pdfAdapter
                recyclerView.setHasFixedSize(true)
                pdfAdapter?.notifyDataSetChanged()
                applySelectedPosition(selectedPosition)
            }
        }
    }

    fun gotoPage(position: Int) {
        selectedPosition = position
        if (null != document && null != pdfAdapter) {
            applySelectedPosition(position)
        } else {
            loadDoc()
        }
    }

    private fun applySelectedPosition(position: Int) {
        pdfAdapter?.setPosition(position)
        layoutManager?.scrollToPositionWithOffset(position, if (position == 0) 0 else 120)
    }

    fun release() {
        released = true
        recyclerView.adapter = null
        pdfAdapter = null
        document = null
        decodeService?.recycle()
        decodeService = null
    }

    fun setPath(path: String) {
        this.path = path
    }

    private class MupdfAdapter(
        var decodeService: DocDecodeService,
        var context: Context,
        var recyclerView: ARecyclerView,
        private var crop: Boolean,
        var clickListener: ClickListener<View>
    ) :
        ARecyclerView.Adapter<ARecyclerView.ViewHolder>() {

        private var selectedPosition = 0

        override fun getItemCount(): Int {
            return decodeService.pageCount
        }

        fun viewWidth(): Int {
            val lm = recyclerView.layoutManager
            if (lm is GridLayoutManager) {
                return recyclerView.width / lm.spanCount
            }
            return recyclerView.width
        }

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int
        ): ARecyclerView.ViewHolder {
            val width: Int = viewWidth()
            val view = AImageView(context)
                .apply {
                    layoutParams =
                        ViewGroup.LayoutParams(width, (width * 1.2).toInt())
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }

            return PdfHolder(view)
        }

        override fun onBindViewHolder(viewHolder: ARecyclerView.ViewHolder, position: Int) {
            val pdfHolder = viewHolder as PdfHolder

            pdfHolder.onBind(position)
        }

        override fun onViewRecycled(holder: ARecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            (holder as PdfHolder).onRecycle()
        }

        private val selectedPaint = selectedPaint()

        private fun selectedPaint(): Paint {
            val paint = Paint()
            paint.setColor(Color.RED)
            paint.setStyle(Paint.Style.STROKE)
            paint.strokeWidth = 6f
            return paint
        }

        fun setPosition(i: Int) {
            if (selectedPosition == i) {
                return
            }
            val old = selectedPosition
            selectedPosition = i
            if (old in 0 until itemCount) {
                notifyItemChanged(old)
            }
            if (i in 0 until itemCount) {
                notifyItemChanged(i)
            }
        }

        inner class AImageView(context: Context) :
            androidx.appcompat.widget.AppCompatImageView(context) {
            var isSelectedPos = false
            val rect = Rect(3, 3, width - 3, height - 3)
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (isSelectedPos) {
                    rect.set(3, 3, width - 3, height - 3)
                    canvas.drawRect(rect, selectedPaint)
                }
            }
        }

        inner class PdfHolder(var view: AImageView) : ARecyclerView.ViewHolder(view) {

            @Volatile
            private var index = -1

            @Volatile
            private var bindToken = 0
            private var pendingRunnable: Runnable? = null
            private var decodeKey: String? = null

            private fun updateImage(bmp: Bitmap?) {
                view.setImageBitmap(bmp)
            }

            private fun cancelPending() {
                pendingRunnable?.let { view.removeCallbacks(it) }
                pendingRunnable = null
            }

            private fun stopDecoding() {
                decodeKey?.let { decodeService.stopDecoding(it) }
                decodeKey = null
            }

            fun onRecycle() {
                cancelPending()
                bindToken++
                index = -1
                stopDecoding()
                updateImage(null)
            }

            fun onBind(position: Int) {
                cancelPending()
                bindToken++
                index = position
                val token = bindToken
                stopDecoding()
                view.isSelectedPos = (selectedPosition == position)
                val aPage = decodeService.getAPage(position)
                val width = viewWidth()
                val cacheKey = "thumb-$crop-$position-$width-${aPage.index}"

                view.setOnClickListener { clickListener.click(view, position) }

                val bmp = ImageCache.getBitmap(cacheKey)
                if (null != bmp) {
                    Log.d("TAG", String.format("bind.hit cache:%s", aPage.index))
                    updateImage(bmp)
                    return
                }
                updateImage(null)

                val runnable = Runnable {
                    pendingRunnable = null
                    if (index != position || token != bindToken) {
                        return@Runnable
                    }
                    val callback = object : DocDecodeService.DecodeCallback {
                        override fun decodeComplete(bitmap: Bitmap?, param: Boolean, args: Any?) {
                            Log.d(
                                "TAG",
                                String.format(
                                    "decode callback:index:%s-%s, w-h:%s-%s, key:%s",
                                    position,
                                    crop,
                                    bitmap?.width,
                                    bitmap?.height,
                                    cacheKey,
                                )
                            )
                            AppExecutors.instance.mainThread().execute {
                                if (index == position && token == bindToken) {
                                    updateImage(bitmap)
                                }
                            }
                        }

                        override fun shouldRender(pageNumber: Int, param: Boolean): Boolean {
                            return index == pageNumber && token == bindToken
                        }
                    }

                    decodeKey = cacheKey
                    decodeService.decodePage(
                        cacheKey,
                        null,
                        crop,
                        position,
                        callback,
                        1f,
                        RectF(0f, 0f, 1f, 1f),
                        0,
                        1f
                    )
                }
                pendingRunnable = runnable
                view.postDelayed(runnable, ThumbnailView.DECODE_DELAY_MS)
            }
        }
    }

    companion object {

        const val TAG = "ThumbnailView"
        const val DECODE_DELAY_MS = 120L
    }
}
