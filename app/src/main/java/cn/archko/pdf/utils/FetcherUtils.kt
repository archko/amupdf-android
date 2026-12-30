package cn.archko.pdf.utils

import android.content.Context
import android.widget.ImageView
import cn.archko.pdf.decode.PdfFetcherData
import coil3.SingletonImageLoader
import coil3.load

/**
 * @author: archko 2024/8/15 :22:12
 */
object FetcherUtils {
    fun load(path: String, context: Context, imageView: ImageView) {
        val fetcherData = PdfFetcherData(
            path = path,
            width = 135,
            height = 180,
        )
        imageView.load(fetcherData) {
            //error(cn.archko.mupdf.R.drawable.ic_book)
        }
        /*val req = ImageRequest.Builder(context)
            .data(fetcherData)
            .memoryCacheKey("page_$path")
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .target(imageView)
            .build()
        ImageLoader.Builder(context).build().enqueue(req)*/
    }

    fun invalidateCover(context: Context, path: String?) {
        if (path.isNullOrEmpty()) {
            return
        }
        val memoryCache = SingletonImageLoader.get(context).memoryCache ?: return
        val coverKey = "path_$path"
        val keys = memoryCache.keys.filter { it.key == coverKey }
        for (key in keys) {
            memoryCache.remove(key)
        }
    }

    fun invalidateAllCovers(context: Context) {
        val memoryCache = SingletonImageLoader.get(context).memoryCache ?: return
        val keys = memoryCache.keys.filter { it.key.startsWith("path_") }
        for (key in keys) {
            memoryCache.remove(key)
        }
    }
}
