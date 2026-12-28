package cn.archko.pdf.common

import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.utils.FileUtils
import cn.archko.pdf.entity.FontBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * @author: archko 2019-06-19 :12:27
 */
class FontHelper(
    private var context: ComponentActivity,
) {

    init {
        loadFont()
    }

    var fontBean: FontBean? = null
    var typeface: Typeface? = null
        get() {
            if (field == null) {
                loadFont()
            }

            return field
        }

    fun loadFont() {
        context.lifecycleScope.launch {
            val fontType = PdfOptionRepository.getFontType()
            val fontName = PdfOptionRepository.getFontName() ?: PdfOptionRepository.SYSTEM_FONT
            initFontBean(fontType, fontName)
        }
    }

    private fun initFontBean(fontType: Int, fontName: String?) {
        if (null == fontBean) {
            fontBean = FontBean(fontType, fontName, null)
        }
        fontBean?.fontType = fontType
        fontBean?.fontName = fontName

        if (fontType == PdfOptionRepository.CUSTOM) {
            val fontFile = resolveFontFile(fontName)
            fontBean?.file = fontFile
            typeface = fontFile?.let { createFontByPath(it.absolutePath) }
        } else {
            fontBean?.file = null
            when (fontType) {
                PdfOptionRepository.DEFAULT -> typeface = Typeface.DEFAULT
                PdfOptionRepository.SANS_SERIF -> typeface = Typeface.SANS_SERIF
                PdfOptionRepository.SERIF -> typeface = Typeface.SERIF
                PdfOptionRepository.MONOSPACE -> typeface = Typeface.MONOSPACE
            }
        }
    }

    fun saveFont(fBean: FontBean) {
        if ((fontBean?.fontType == PdfOptionRepository.CUSTOM && !fBean.fontName.equals(fontBean?.fontName))
            || fBean.fontType != fontBean?.fontType
        ) {
            initFontBean(fBean.fontType, fBean.fontName)
        }

        context.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                PdfOptionRepository.setFontType(fontBean?.fontType!!)
                PdfOptionRepository.setFontName(fontBean?.fontName!!)
            }
        }
    }

    companion object {

        private fun resolveFontFile(fontName: String?): File? {
            if (fontName.isNullOrEmpty()) {
                return null
            }
            val direct = File(fontName)
            if (direct.isAbsolute && direct.exists()) {
                return direct
            }
            val sdcardFile = File(FileUtils.getStoragePath(PdfOptionRepository.FONT_DIR + fontName))
            if (sdcardFile.exists()) {
                return sdcardFile
            }
            for (dir in PdfOptionRepository.SYSTEM_FONT_DIRS) {
                val systemFile = File(dir, fontName)
                if (systemFile.exists()) {
                    return systemFile
                }
            }
            return null
        }

        fun createFont(fontName: String?): Typeface? {
            val fontFile = resolveFontFile(fontName) ?: return null
            return createFontByPath(fontFile.absolutePath)
        }

        fun createFontByPath(fontPath: String): Typeface? {
            return try {
                Typeface.createFromFile(fontPath)
            } catch (e: Exception) {
                null
            }
        }
    }
}
