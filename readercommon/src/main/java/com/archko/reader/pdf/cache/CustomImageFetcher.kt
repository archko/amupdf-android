package com.archko.reader.pdf.cache

import android.graphics.Bitmap
import cn.archko.pdf.core.cache.FetcherCache
import com.archko.reader.pdf.util.Logger

object CustomImageFetcher {
    fun cacheBitmap(bitmap: Bitmap?, path: String) {
        if (bitmap == null || bitmap.isRecycled || path.isEmpty()) {
            return
        }
        try {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
            FetcherCache.cacheBitmap(path, copy)
        } catch (e: Exception) {
            Logger.d("CustomImageFetcher", "cacheBitmap failed: ${e.message}")
        }
    }

    fun hasCache(path: String?): Boolean {
        if (path.isNullOrEmpty()) {
            return false
        }
        return FetcherCache.hasCache(path)
    }
}
