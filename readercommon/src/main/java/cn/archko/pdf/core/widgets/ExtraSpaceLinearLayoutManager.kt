package cn.archko.pdf.core.widgets

import android.app.Activity
import android.content.Context
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import cn.archko.pdf.core.utils.Utils

/**
 * Created by daniel.teixeira on 20/01/19
 */
class ExtraSpaceLinearLayoutManager(private val context: Context?, orientation: Int = VERTICAL) :
    LinearLayoutManager(context, orientation, false) {

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getExtraLayoutSpace(state: RecyclerView.State?): Int {
        return Utils.getScreenHeightPixelWithOrientation(context as Activity)
    }

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
    }
}