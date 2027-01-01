package cn.archko.pdf.widgets

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 替代已废弃的 android.app.ProgressDialog。
 * 保留原有 setMessage/setTitle/show/dismiss 等调用方式。
 */
class AppProgressDialog(context: Context) : AlertDialog(context) {

    private val messageView = TextView(context).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        val density = context.resources.displayMetrics.density
        val padding = (24 * density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
        }
        val size = (48 * density).toInt()
        container.addView(ProgressBar(context), LinearLayout.LayoutParams(size, size))
        container.addView(
            messageView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = padding / 2
            }
        )
        setView(container)
    }

    override fun setMessage(message: CharSequence?) {
        messageView.text = message
        messageView.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun setMessage(resId: Int) {
        setMessage(context.getText(resId))
    }
}
