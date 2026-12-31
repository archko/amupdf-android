package com.archko.reader.pdf.entity

data class DocumentInfo(
    val uri: String? = null,
    val path: String? = null,
    val fileSize: Long = 0L,
    val mimeType: String? = null,
    val ext: String? = null
) {
    fun getDisplayPath(): String = path ?: uri ?: ""

    fun hasUri(): Boolean = !uri.isNullOrEmpty()
}
