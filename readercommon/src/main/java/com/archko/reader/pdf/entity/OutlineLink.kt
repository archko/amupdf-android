package com.archko.reader.pdf.entity

class OutlineLink(
    val title: String?,
    link: String?,
    val level: Int
) {
    var targetUrl: String? = null
    var targetPage: Int = -1

    constructor(title: String?, page: Int, level: Int) : this(title, null as String?, level) {
        this.targetPage = page
    }

    init {
        if (link != null) {
            if (link.startsWith("#")) {
                try {
                    targetPage = link.substring(1).replace(" ", "").toInt()
                } catch (e: Exception) {
                    targetUrl = link
                }
            } else if (link.startsWith("http:")) {
                targetUrl = link
            }
        }
    }
}
