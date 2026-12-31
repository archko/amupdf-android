package com.archko.reader.pdf.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import cn.archko.pdf.core.App
import com.archko.reader.pdf.component.Rect
import com.archko.reader.pdf.entity.Hyperlink
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Link
import com.artifex.mupdf.fitz.Page

object HyperLinkUtils {

    const val LINKTYPE_PAGE: Int = 0
    const val LINKTYPE_URL: Int = 1

    fun mapPointToPage(page: Page, atX: Float, atY: Float): Hyperlink? {
        return null
    }

    fun mapPointToPage(
        doc: Document?,
        pdfPage: Page,
        atX: Float,
        atY: Float
    ): Hyperlink? {
        if (null == doc) {
            return null
        }
        val links: Array<Link>? = pdfPage.links
        if (links.isNullOrEmpty()) {
            return null
        }
        for (link in links) {
            if (link.bounds.contains(atX, atY)) {
                val hyper = Hyperlink()
                val location = doc.resolveLink(link)
                val page: Int = doc.pageNumberFromLocation(location)
                hyper.page = page
                if (page >= 0) {
                    hyper.bbox = Rect(0f, 0f, 0f, 0f)
                    hyper.url = null
                    hyper.linkType = LINKTYPE_PAGE
                } else {
                    hyper.bbox = null
                    hyper.url = link.uri
                    hyper.linkType = LINKTYPE_URL
                }
                return hyper
            }
        }
        return null
    }

    fun openSystemBrowser(context: Context?, url: String?) {
        if (context != null && !TextUtils.isEmpty(url)) {
            try {
                val intent = Intent()
                intent.action = Intent.ACTION_VIEW
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val uri = Uri.parse(url)
                intent.data = uri
                context.startActivity(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun openSystemBrowser(url: String?) {
        openSystemBrowser(App.instance, url)
    }
}
