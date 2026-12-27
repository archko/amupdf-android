package cn.archko.pdf.controller

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import cn.archko.pdf.R
import cn.archko.pdf.core.entity.ReflowStyle
import cn.archko.pdf.core.listeners.DataListener
import cn.archko.pdf.core.utils.FontCSSGenerator
import cn.archko.pdf.entity.FontBean
import cn.archko.pdf.fragments.FontsFragment
import cn.archko.pdf.fragments.FontsFragment.Companion.type_select
import cn.archko.pdf.viewmodel.DocViewModel
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.io.File
import kotlin.math.roundToInt

/**
 * epub,mobi,azw3
 *
 * @author archko
 */
class EpubPageController(
    view: View,
    docViewModel: DocViewModel?,
    controlListener: PageControllerListener?
) : PdfPageController(view, docViewModel, controlListener) {
    private val reflowLayout: View
    private val fontButton: View = view.findViewById(R.id.fontButton)
    private val activity = view.context as FragmentActivity
    private val handler = Handler(Looper.getMainLooper())

    private var styleDialog: AlertDialog? = null
    private var pendingApply: Runnable? = null
    private var styleFontPath: String? = null
    private var styleFontSize: Float = 0f
    private var styleFontWeight: Int = 400
    private var styleMarginEnabled: Boolean = false
    private var fontNameView: TextView? = null
    private var sizeValueView: TextView? = null
    private var weightValueView: TextView? = null
    private var marginValueView: TextView? = null

    init {
        fontButton.visibility = View.VISIBLE
        fontButton.setOnClickListener {
            showStyleDialog()
        }

        ttsButton.visibility = View.VISIBLE
        selectButton.setVisibility(View.VISIBLE);
        penButton.setVisibility(View.VISIBLE);
        reflowButton.visibility = View.GONE
        imageButton.visibility = View.GONE
        autoCropButton.visibility = View.VISIBLE
        outlineButton.visibility = View.VISIBLE
        oriButton.visibility = View.VISIBLE
        columnButton.visibility = View.VISIBLE
        ocrButton.visibility = View.VISIBLE
        aiButton.setVisibility(View.VISIBLE);
        bookmarkButton.setVisibility(View.VISIBLE);
        previewButton.visibility = View.VISIBLE

        reflowLayout = view.findViewById<View>(R.id.reflow_layout)
        reflowLayout.visibility = View.VISIBLE
    }

    private fun showStyleDialog() {
        styleDialog?.dismiss()
        loadCurrentStyle()
        val root = LayoutInflater.from(activity).inflate(R.layout.epub_style, null, false)
        fontNameView = root.findViewById(R.id.epub_style_font_name)
        sizeValueView = root.findViewById(R.id.epub_style_size_value)
        weightValueView = root.findViewById(R.id.epub_style_weight_value)
        marginValueView = root.findViewById(R.id.epub_style_margin_value)

        updateFontName()
        updateFontSize()
        updateMargin()

        root.findViewById<View>(R.id.epub_style_close).setOnClickListener {
            styleDialog?.dismiss()
        }
        root.findViewById<View>(R.id.epub_style_font_row).setOnClickListener {
            showFontDialog()
        }
        root.findViewById<View>(R.id.epub_style_size_minus).setOnClickListener {
            styleFontSize = (styleFontSize - 1f).coerceAtLeast(8f)
            updateFontSize()
            scheduleStyleApply(false)
        }
        root.findViewById<View>(R.id.epub_style_size_plus).setOnClickListener {
            styleFontSize = (styleFontSize + 1f).coerceAtMost(96f)
            updateFontSize()
            scheduleStyleApply(false)
        }

        val weightSlider = root.findViewById<Slider>(R.id.epub_style_weight_slider)
        weightSlider.value = styleFontWeight.toFloat()
        weightValueView?.text = styleFontWeight.toString()
        weightSlider.addOnChangeListener(object : Slider.OnChangeListener {
            override fun onValueChange(slider: Slider, value: Float, fromUser: Boolean) {
                if (!fromUser) {
                    return
                }
                styleFontWeight = (value.toInt() / 100 * 100).coerceIn(100, 900)
                weightValueView?.text = styleFontWeight.toString()
                scheduleStyleApply(false)
            }
        })
        weightSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
            }

            override fun onStopTrackingTouch(slider: Slider) {
                styleFontWeight = (slider.value.toInt() / 100 * 100).coerceIn(100, 900)
                weightValueView?.text = styleFontWeight.toString()
                scheduleStyleApply(true)
            }
        })

        val marginSwitch = root.findViewById<MaterialSwitch>(R.id.epub_style_margin_switch)
        marginSwitch.isChecked = styleMarginEnabled
        marginSwitch.setOnCheckedChangeListener { _, isChecked ->
            styleMarginEnabled = isChecked
            updateMargin()
            scheduleStyleApply(true)
        }

        val dialog = AlertDialog.Builder(activity).setView(root).create()
        styleDialog = dialog
        dialog.setOnDismissListener {
            if (styleDialog === dialog) {
                styleDialog = null
            }
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ContextCompat.getDrawable(activity, R.drawable.dialog_background))
            val width = (activity.resources.displayMetrics.widthPixels * 0.92f).toInt()
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun loadCurrentStyle() {
        val style = FontCSSGenerator.getReflowStyle()
        styleFontPath = style.fontPath
        styleFontSize = style.fontSize.takeIf { it > 0f } ?: FontCSSGenerator.getDefFontSize()
        styleFontWeight = ((style.fontWeight + 50) / 100 * 100).coerceIn(100, 900)
        styleMarginEnabled = style.marginPx > 10
    }

    private fun updateFontName() {
        fontNameView?.text = styleFontPath?.let { File(it).name }
        ?: activity.getString(R.string.epub_style_font_default)
    }

    private fun updateFontSize() {
        sizeValueView?.text = styleFontSize.roundToInt().toString()
    }

    private fun updateMargin() {
        marginValueView?.text = if (styleMarginEnabled) "30px" else "10px"
    }

    private fun showFontDialog() {
        FontsFragment.showFontsDialog(
            activity, null,
            type = type_select,
            object : DataListener {
                override fun onSuccess(vararg args: Any?) {
                    val fontBean = args[0] as FontBean
                    styleFontPath = fontBean.file?.absolutePath?.takeIf { it.isNotEmpty() }
                    updateFontName()
                    scheduleStyleApply(true)
                }

                override fun onFailed(vararg args: Any?) {
                }
            })
    }

    private fun scheduleStyleApply(immediate: Boolean) {
        pendingApply?.let { handler.removeCallbacks(it) }
        pendingApply = null
        val style = ReflowStyle(
            fontPath = styleFontPath,
            fontSize = styleFontSize,
            fontWeight = styleFontWeight,
            marginPx = if (styleMarginEnabled) 30 else 10,
        )
        FontCSSGenerator.saveReflowStyle(style)
        if (immediate) {
            controllerListener?.selectFont()
        } else {
            val runnable = Runnable {
                pendingApply = null
                controllerListener?.selectFont()
            }
            pendingApply = runnable
            handler.postDelayed(runnable, 300L)
        }
    }

    override fun update(count: Int, page: Int, viewMode: ViewMode?) {
        super.update(count, page)
        if (viewMode == ViewMode.REFLOW) {
            selectButton.setVisibility(View.GONE);
            penButton.setVisibility(View.GONE);
            aiButton.setVisibility(View.GONE);
            bookmarkButton.setVisibility(View.GONE);
            columnButton.setVisibility(View.GONE);
            reflowLayout.visibility = View.GONE
        }
    }

    override fun show() {
        topLayout.visibility = View.VISIBLE
        bottomLayout.visibility = View.VISIBLE
        reflowLayout.visibility = View.VISIBLE
        updateOrientation()
        updateScreenOrientation()
    }

    override fun hide() {
        topLayout.visibility = View.GONE
        bottomLayout.visibility = View.GONE
        reflowLayout.visibility = View.GONE
    }

}
