package cn.archko.pdf.viewmodel

import android.text.TextUtils
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.archko.pdf.core.common.PdfOptionRepository
import cn.archko.pdf.core.common.Graph
import cn.archko.pdf.core.common.IntentFile
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.entity.BookProgress
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.utils.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class DocViewModel : ViewModel() {

    //every book should have a progress,event if not store in db.
    var bookProgress: BookProgress? = null
    private set

    private fun loadProgressAndBookmark(absolutePath: String, autoCrop: Int) {
        var crop = autoCrop
        val file = File(absolutePath)
        if (file.isDirectory) {
            return
        }
        val progress = Graph.database.progressDao().getProgress(file.name)
        bookProgress = progress
        if (null == bookProgress) {
            if (IntentFile.isReflowable(absolutePath)) {
                crop = CropMode.NONE
            }
            bookProgress = BookProgress(FileUtils.getRealPath(absolutePath))
            bookProgress!!.autoCrop = crop
            bookProgress!!._id = Graph.database.progressDao().addProgress(bookProgress!!).toInt()
        }
        bookProgress!!.readTimes += 1
        bookProgress!!.inRecent = BookProgress.IN_RECENT
    }

    fun getCurrentPage(): Int {
        if (bookProgress == null) {
            return 0
        }
        var currentPage = 0
        if (0 < bookProgress!!.page) {
            currentPage = bookProgress!!.page
        }
        return currentPage
    }

    fun setCurrentPage(pos: Int) {
        val progress = bookProgress ?: return
        if (progress.page != pos) {
            progress.page = pos
            progress.pageOffsetX = 0
            progress.pageOffsetY = 0
        }
    }

    fun getPageCount(): Int {
        if (bookProgress == null) {
            return 0
        }
        return bookProgress!!.pageCount
    }

    fun setPageCount(count: Int) {
        bookProgress?.pageCount = count
    }

    fun getCurrentPage(pageCount: Int): Int {
        if (bookProgress == null) {
            return 0
        }
        var currentPage = 0
        if (bookProgress!!.pageCount != pageCount || bookProgress!!.page > pageCount) {
            bookProgress!!.pageCount = pageCount
            bookProgress!!.page =
            if (bookProgress!!.page >= pageCount) 0 else bookProgress!!.page
            return currentPage
        }
        if (0 < bookProgress!!.page) {
            currentPage = bookProgress!!.page
        }
        return currentPage
    }

    private fun addToDb(progress: BookProgress?) {
        if (null == progress || TextUtils.isEmpty(progress.path) || TextUtils.isEmpty(progress.name)) {
            Logcat.d("", "path is null.$progress")
            return
        }
        try {
            val progressDao = Graph.database.progressDao()
            val filepath = FileUtils.getStoragePath(progress.path)
            val file = File(filepath)
            var old = progressDao.getProgress(file.name)
            Logcat.i(Logcat.TAG, "old:$old")
            if (old == null) {
                old = progress
                old.lastTimestampe = System.currentTimeMillis()
                progressDao.addProgress(old)
            } else {
                progress.lastTimestampe = System.currentTimeMillis()
                progress.isFavorited = old.isFavorited
                progressDao.updateProgress(progress)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Logcat.i(Logcat.TAG, "onFailed:$e")
        }
    }

    suspend fun loadBookProgressByPath(path: String): BookProgress? {
        val bookProgress = withContext(Dispatchers.IO) {
            val crop = PdfOptionRepository.getAutocrop()
            val autoCrop = if (crop) CropMode.AUTO else CropMode.NONE
            loadProgressAndBookmark(path, autoCrop)
            bookProgress
        }
        return bookProgress
    }

    fun storeCrop(crop: Boolean) {
        storeCropMode(if (crop) CropMode.AUTO else CropMode.NONE)
    }

    fun storeCropMode(mode: Int) {
        val progress = bookProgress ?: return
        progress.autoCrop = mode
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                addToDb(progress)
            }
        }
    }

    fun getCropMode(): Int {
        if (null == bookProgress) {
            return if (PdfOptionRepository.getAutocrop()) CropMode.AUTO else CropMode.NONE
        }
        return when (bookProgress!!.autoCrop) {
            CropMode.AUTO, CropMode.NONE, CropMode.MANUAL -> bookProgress!!.autoCrop
            else -> CropMode.NONE
        }
    }

    fun storeReflow(reflow: Int) {
        bookProgress?.reflow = reflow
    }

    fun storeScrollOrientation(orientation: Int) {
        val progress = bookProgress ?: return
        progress.scrollOrientation = orientation
        persistProgress(progress)
    }

    fun storeScreenOrientation(orientation: Int) {
        val progress = bookProgress ?: return
        progress.screenOrientation = orientation
        persistProgress(progress)
    }

    private fun persistProgress(progress: BookProgress) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                addToDb(progress)
            }
        }
    }

    fun storeReflowFontSize(size: Float) {
        bookProgress?.reflowFontSize = size
        saveReflowOptions()
    }

    fun storeReflowWordSpacing(spacing: Float) {
        bookProgress?.reflowWordSpacing = spacing
        saveReflowOptions()
    }

    private fun saveReflowOptions() {
        val progress = bookProgress ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                addToDb(progress)
            }
        }
    }

    fun checkCrop(): Boolean {
        return CropMode.isEnabled(getCropMode())
    }

    fun getReflow(): Int {
        return bookProgress?.reflow ?: 0
    }

    fun saveBookProgress(
        absolutePath: String?,
        pageCount: Int,
        currentPage: Int,
        zoom: Float,
        scrollX: Int,
        scrollY: Int,
        pageOffsetX: Int = -1,
        pageOffsetY: Int = -1,
        scrollOrientation: Int = -1
    ) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (null == bookProgress) {
                    bookProgress = BookProgress(FileUtils.getRealPath(absolutePath))
                } else {
                    bookProgress!!.path = FileUtils.getRealPath(absolutePath)
                }
                var pc = pageCount
                if (pc < 1) {
                    pc = 1
                }
                bookProgress!!.inRecent = 0
                bookProgress!!.pageCount = pc
                bookProgress!!.page = currentPage
                //if (zoom != 1000f) {
                bookProgress!!.zoomLevel = zoom
                //}
                if (scrollX >= 0) { //for mupdfrecycleractivity,don't modify scrollx
                    bookProgress!!.offsetX = scrollX
                }
                if (scrollY >= 0) {
                    bookProgress!!.offsetY = scrollY
                }
                if (pageOffsetX >= 0) {
                    bookProgress!!.pageOffsetX = pageOffsetX
                }
                if (pageOffsetY >= 0) {
                    bookProgress!!.pageOffsetY = pageOffsetY
                }
                if (scrollOrientation >= 0) {
                    bookProgress!!.scrollOrientation = scrollOrientation
                }
                bookProgress!!.progress = currentPage * 100 / pc
                Logcat.i(
                    Logcat.TAG,
                    String.format(
                        "saveBookProgress:%s, :%s",
                        currentPage,
                        bookProgress
                    )
                )
                addToDb(bookProgress)
            }
        }
    }

    fun saveBookProgress(currentPage: Int) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                if (null == bookProgress) {
                    return@withContext
                } else {
                    bookProgress!!.page = currentPage
                    bookProgress!!.pageOffsetX = 0
                    bookProgress!!.pageOffsetY = 0
                }
                bookProgress!!.progress = currentPage * 100 / bookProgress!!.pageCount
                Logcat.i(
                    Logcat.TAG,
                    String.format(
                        "saveBookProgress:%s, :%s",
                        currentPage,
                        bookProgress
                    )
                )
                addToDb(bookProgress)
            }
        }
    }

    /*suspend fun preparePageSize(width: Int) = flow {
        var pageSizeBean: APageSizeLoader.PageSizeBean? = null
        if (bookProgress != null) {
            pageSizeBean = APageSizeLoader.loadPageSizeFromFile(
                bookProgress!!.pageCount,
                FileUtils.getDiskCacheDir(
                    App.instance,
                    bookProgress?.name
                )
            )
        }
        emit(pageSizeBean)
    }.flowOn(Dispatchers.IO)*/

}
