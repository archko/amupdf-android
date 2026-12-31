package com.archko.reader.pdf.entity

import com.archko.reader.pdf.component.Offset
import com.archko.reader.pdf.component.Rect

class Hyperlink {
    var linkType: Int = LINKTYPE_PAGE
    var url: String? = null
    var page: Int = 0
    var bbox: Rect? = null

    override fun toString(): String {
        return "Hyperlink{" +
                "linkType=" + linkType +
                ", page=" + page +
                ", bbox=" + bbox +
                ", url='" + url + '\'' +
                '}'
    }

    companion object {
        const val LINKTYPE_PAGE: Int = 0
        const val LINKTYPE_URL: Int = 1

        fun contains(hyperlink: Hyperlink, x: Float, y: Float): Boolean {
            val bbox = hyperlink.bbox ?: return false
            return bbox.contains(Offset(x, y))
        }

        fun findLinkAtPoint(links: List<Hyperlink>, x: Float, y: Float): Hyperlink? {
            for (link in links) {
                if (contains(link, x, y)) {
                    return link
                }
            }
            return null
        }
    }
}
