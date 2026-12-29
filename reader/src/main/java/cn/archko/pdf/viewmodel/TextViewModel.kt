package cn.archko.pdf.viewmodel

import android.content.Context
import android.text.TextUtils
import androidx.lifecycle.ViewModel
import cn.archko.pdf.core.common.IntentFile
import cn.archko.pdf.core.common.Logcat
import cn.archko.pdf.core.common.TextHelper
import cn.archko.pdf.core.common.TtsHelper
import cn.archko.pdf.core.decode.MupdfDocument
import cn.archko.pdf.core.entity.LoadResult
import cn.archko.pdf.core.entity.ReflowBean
import cn.archko.pdf.core.entity.State
import cn.archko.pdf.core.entity.TtsBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

class TextViewModel : ViewModel() {

    var pdfPath: String? = null
    var txtPageCount: Int = 1
    var reflowBeans: List<ReflowBean>? = null

    private val _textFlow = MutableStateFlow<LoadResult<Any, ReflowBean>>(LoadResult(State.INIT))
    val textFlow: StateFlow<LoadResult<Any, ReflowBean>>
    get() = _textFlow

    suspend fun loadTextDoc(context: Context, path: String) = flow {
        pdfPath = path
        reflowBeans = if (IntentFile.isReflowable(path)) {
            loadMupdfText(context, path)
        } else {
            TextHelper.readString(path)
        }
        txtPageCount = reflowBeans?.size ?: 0
        emit(reflowBeans ?: emptyList())
    }.flowOn(Dispatchers.IO)
        .collectLatest {
            val state = if (it.isNotEmpty()) {
                State.FINISHED
            } else {
                State.ERROR
            }
            _textFlow.value = LoadResult(
                state,
                list = it
            )
        }

    private fun loadMupdfText(context: Context, path: String): List<ReflowBean> {
        val result = mutableListOf<ReflowBean>()
        val mupdfDocument = MupdfDocument(context)
        try {
            mupdfDocument.newDocument(path, null)
            val count = mupdfDocument.countPages()
            for (i in 0 until count) {
                val beans = mupdfDocument.decodeReflow(i) ?: continue
                for (bean in beans) {
                    if (TextUtils.isEmpty(bean.data)) {
                        continue
                    }
                    result.add(
                        ReflowBean(
                            bean.data,
                            bean.type,
                            result.size.toString()
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Logcat.e(Logcat.TAG, "loadMupdfText error:$path", e)
        } finally {
            mupdfDocument.destroy()
        }
        return result
    }

    fun countPages(): Int {
        if (!TextUtils.isEmpty(pdfPath)) {
            return txtPageCount
        }
        return 0
    }

    fun decodeTextForTts(currentPos: Int, data: List<ReflowBean>?, callback: (List<ReflowBean>) -> Unit) {
        if (data.isNullOrEmpty() || TextUtils.isEmpty(pdfPath)) {
            callback(emptyList())
            return
        }

        val count = countPages()
        val fileSize = java.io.File(pdfPath!!).length()
        Logcat.i("reflow", "decodeTextForTts: count:$count, currentPos:$currentPos")

        val ttsBean: TtsBean? = TtsHelper.loadFromFile(count, pdfPath!!, fileSize)
        if (ttsBean?.list == null) {
            val list = mutableListOf<ReflowBean>()
            for (i in currentPos until count) {
                val str = data.getOrNull(i)?.data
                if (str != null && !TextUtils.isEmpty(str.trim())) {
                    list.add(ReflowBean(str, page = "$i-$i"))
                }
            }
            Logcat.i(Logcat.TAG, "decodeTextForTts decoded ${list.size} items")
            TtsHelper.saveToFile(count, pdfPath!!, fileSize, list)
            callback(list)
        } else {
            val subList = if (currentPos < ttsBean.list.size) {
                ttsBean.list.subList(currentPos, ttsBean.list.size)
            } else {
                emptyList()
            }
            callback(subList)
        }
    }
}
