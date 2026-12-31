package com.archko.reader.pdf.util

import android.graphics.Bitmap
import java.io.File
import cn.archko.pdf.core.utils.BitmapUtils as CoreBitmapUtils

object BitmapUtils {

    fun saveBitmapToFile(bitmap: Bitmap, file: File): Boolean {
        return CoreBitmapUtils.saveBitmapToFile(bitmap, file)
    }

    fun saveBitmapToFile(bitmap: Bitmap, path: String): Boolean {
        return CoreBitmapUtils.saveBitmapToFile(bitmap, path)
    }

    fun base64ToBitmap(str: String): Bitmap? {
        return CoreBitmapUtils.base64ToBitmap(str)
    }
}
