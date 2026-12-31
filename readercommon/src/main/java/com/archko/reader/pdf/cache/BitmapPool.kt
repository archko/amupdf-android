package com.archko.reader.pdf.cache

import android.graphics.Bitmap
import cn.archko.pdf.core.cache.BitmapPool as CoreBitmapPool

object BitmapPool {

    fun acquire(width: Int, height: Int): Bitmap {
        return CoreBitmapPool.getInstance().acquire(width, height)
    }

    fun acquire(width: Int, height: Int, config: Bitmap.Config): Bitmap {
        return CoreBitmapPool.getInstance().acquire(width, height, config)
    }

    fun release(bitmap: Bitmap) {
        CoreBitmapPool.getInstance().release(bitmap)
    }

    fun clear() {
        CoreBitmapPool.getInstance().clear()
    }
}
