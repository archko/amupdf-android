package com.archko.reader.pdf

import android.content.Context
import cn.archko.pdf.core.App

object PdfApp {
    val app: Context
        get() = App.instance ?: throw IllegalStateException("App is not initialized")
}
