package cn.archko.pdf.core.entity

/**
 * 文档级切边模式。
 */
object CropMode {
    const val AUTO = 0
    const val NONE = 1
    const val MANUAL = 2

    fun isEnabled(mode: Int): Boolean = mode != NONE
}
