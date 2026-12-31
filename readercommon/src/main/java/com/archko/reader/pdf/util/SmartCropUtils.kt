package com.archko.reader.pdf.util

import android.graphics.Bitmap
import com.archko.reader.pdf.component.Rect
import cn.archko.pdf.core.utils.SmartCropUtils as CoreSmartCropUtils

object SmartCropUtils {

    fun detectSmartCropBounds(bitmap: Bitmap): Rect {
        val rect = CoreSmartCropUtils.detectSmartCropBounds(bitmap)
        return Rect(
            rect.left.toFloat(),
            rect.top.toFloat(),
            rect.right.toFloat(),
            rect.bottom.toFloat()
        )
    }
}
