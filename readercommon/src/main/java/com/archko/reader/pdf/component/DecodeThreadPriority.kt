package com.archko.reader.pdf.component

import android.os.Process

/**
 * 提升解码线程的调度优先级，降低缩略图出现延迟。
 */
internal fun setDecodeThreadPriority() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
}
