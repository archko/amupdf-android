package cn.archko.pdf.fragments

import androidx.lifecycle.ViewModel
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.utils.FileUtils
import cn.archko.pdf.entity.FontBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileFilter
import java.util.Locale

/**
 * @author: archko 2020/11/16 :11:23
 */
class FontsViewModel : ViewModel() {

    var selectedFontName: String? = null

    init {
        selectedFontName = PdfOptionRepository.getFontName()
    }

    fun loadFonts() = flow {
        val list = ArrayList<FontBean>()
        appendSdcardFonts(list)
        list.add(FontBean(PdfOptionRepository.HEADER_SYSTEM, null, null))
        list.add(
            FontBean(
                PdfOptionRepository.DEFAULT,
                PdfOptionRepository.SYSTEM_FONT,
                null
            )
        )
        list.add(
            FontBean(
                PdfOptionRepository.SANS_SERIF,
                PdfOptionRepository.SYSTEM_FONT_SAN,
                null
            )
        )
        list.add(
            FontBean(
                PdfOptionRepository.SERIF,
                PdfOptionRepository.SYSTEM_FONT_SERIF,
                null
            )
        )
        list.add(
            FontBean(
                PdfOptionRepository.MONOSPACE,
                PdfOptionRepository.SYSTEM_FONT_MONO,
                null
            )
        )
        list.addAll(loadSystemFonts())
        emit(list)
    }.flowOn(Dispatchers.IO)

    fun loadSdcardFonts() = flow {
        val list = ArrayList<FontBean>()
        appendSdcardFonts(list)
        list.add(FontBean(PdfOptionRepository.HEADER_SYSTEM, null, null))
        list.add(
            FontBean(
                PdfOptionRepository.DEFAULT,
                PdfOptionRepository.SYSTEM_FONT,
                null
            )
        )
        list.addAll(loadSystemFonts())
        emit(list)
    }.flowOn(Dispatchers.IO)

    private fun loadSystemFonts(): List<FontBean> {
        val list = ArrayList<FontBean>()
        val seen = HashSet<String>()
        for (dirPath in PdfOptionRepository.SYSTEM_FONT_DIRS) {
            val files = File(dirPath).listFiles(FONT_FILTER) ?: continue
            files.sortedBy { it.name.lowercase(Locale.getDefault()) }.forEach { file ->
                if (file.isFile && file.length() > 0 && seen.add(file.name)) {
                    list.add(FontBean(PdfOptionRepository.CUSTOM, file.name, file))
                }
            }
        }
        return list
    }

    private fun appendSdcardFonts(list: MutableList<FontBean>) {
        val fontDir = FileUtils.getStorageDir(PdfOptionRepository.FONT_DIR)
        val files = fontDir.listFiles(FONT_FILTER)
        if (files.isNullOrEmpty()) {
            return
        }
        val sorted = files.filter { it.isFile }.sortedBy { it.name.lowercase(Locale.getDefault()) }
        if (sorted.isEmpty()) {
            return
        }
        list.add(FontBean(PdfOptionRepository.HEADER_SDCARD, null, null))
        sorted.forEach {
            list.add(FontBean(PdfOptionRepository.CUSTOM, it.name, it))
        }
    }

    companion object {
        private val FONT_FILTER = FileFilter { file ->
            if (file.isDirectory) {
                return@FileFilter false
            }
            val fname = file.name.lowercase(Locale.getDefault())
            fname.endsWith(".ttf") || fname.endsWith(".ttc") || fname.endsWith(".otf")
        }
    }
}
