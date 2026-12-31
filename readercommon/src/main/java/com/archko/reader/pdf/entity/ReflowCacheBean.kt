package com.archko.reader.pdf.entity

import cn.archko.pdf.core.entity.ReflowBean

data class ReflowCacheBean(
    val pageCount: Int,
    val fileSize: Long,
    val reflow: List<ReflowBean>
) {
    override fun toString(): String {
        return "ReflowCacheBean(pageCount=$pageCount, fileSize=$fileSize, textsSize=${reflow.size})"
    }
}
