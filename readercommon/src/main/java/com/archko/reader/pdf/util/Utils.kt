package com.archko.reader.pdf.util

import android.content.Context
import cn.archko.pdf.core.utils.Utils as CoreUtils

object Utils {

    fun getScreenWidthPixelWithOrientation(context: Context): Int {
        return CoreUtils.getScreenWidthPixelWithOrientation(context)
    }

    fun getScreenHeightPixelWithOrientation(context: Context): Int {
        return CoreUtils.getScreenHeightPixelWithOrientation(context)
    }
}
