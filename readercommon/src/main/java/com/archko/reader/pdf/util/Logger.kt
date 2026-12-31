package com.archko.reader.pdf.util

import android.util.Log
import cn.archko.pdf.core.common.Logcat

/**
 * Unified logging interface for the viewer components.
 */
object Logger {
    private const val TAG = "KReader"

    fun d(tag: String, message: String, throwable: Throwable? = null) {
        if (Logcat.loggable) {
            Log.d(tag, message, throwable)
        }
    }

    fun i(tag: String, message: String) {
        if (Logcat.loggable) {
            Log.i(tag, message)
        }
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (Logcat.loggable) {
            Log.w(tag, message, throwable)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (Logcat.loggable) {
            Log.e(tag, message, throwable)
        }
    }
}
