package com.archko.reader.pdf.cache

import cn.archko.pdf.core.common.APageSizeLoader as CoreAPageSizeLoader
import cn.archko.pdf.core.entity.APage
import com.archko.reader.pdf.entity.PageSizeBean

/**
 * Adapter exposing KReader's APageSizeLoader API on top of the project cache.
 */
object APageSizeLoader {

    fun loadPageSizeFromFile(
        pageCount: Int,
        path: String,
        fileSize: Long = 0L,
        styleKey: String? = null
    ): PageSizeBean? {
        if (styleKey != null) {
            // 重排样式缓存未按样式键区分，避免命中旧样式页面尺寸
            return null
        }
        val core = CoreAPageSizeLoader.loadPageSizeFromFile(pageCount, path) ?: return null
        val list = core.List ?: return null
        return PageSizeBean().apply {
            this.list = list.toMutableList()
            this.crop = core.crop
            this.cropMode = core.cropMode
            this.fileSize = fileSize
            this.styleKey = styleKey
        }
    }

    fun savePageSizeToFile(
        cropMode: Int,
        path: String,
        fileSize: Long = 0L,
        list: List<APage>,
        styleKey: String? = null
    ) {
        if (styleKey != null) {
            return
        }
        CoreAPageSizeLoader.savePageSizeToFile(cropMode, path, list)
    }

    fun deletePageSizeFromFile(path: String) {
        CoreAPageSizeLoader.deletePageSizeFromFile(path)
    }
}
