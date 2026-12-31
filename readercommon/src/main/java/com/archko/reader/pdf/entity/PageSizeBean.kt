package com.archko.reader.pdf.entity

import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode

class PageSizeBean {
    var list: MutableList<APage>? = null
    var crop: Boolean = false
    var cropMode: Int = CropMode.NONE
    var fileSize: Long = 0L
    var styleKey: String? = null

    override fun toString(): String {
        return "PageSizeBean(crop=$crop, cropMode=$cropMode, fileSize=$fileSize, styleKey=$styleKey, list=${list?.size})"
    }
}
