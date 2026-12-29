package cn.archko.pdf.core.common

import android.text.TextUtils
import android.util.Log
import cn.archko.pdf.core.entity.APage
import cn.archko.pdf.core.entity.CropMode
import cn.archko.pdf.core.utils.FileUtils
import cn.archko.pdf.core.utils.StreamUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * @author: archko 2020/1/1 :9:04 下午
 */
object APageSizeLoader {

    val PAGE_COUNT = 20

    fun loadPageSizeFromFile(
        pageCount: Int,
        file: File
    ): PageSizeBean? {
        var pageSizeBean: PageSizeBean? = null
        try {
            val size = file.length()
            var saveFile = File(
                //FileUtils.getExternalCacheDir(App.instance).path
                FileUtils.getStorageDirPath() + "/amupdf"
                        + File.separator + "page" + File.separator + file.nameWithoutExtension + ".json"
            )
            val content = StreamUtils.readStringFromFile(saveFile)
            if (!TextUtils.isEmpty(content)) {
                pageSizeBean = fromJson(pageCount, size, JSONObject(content))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return pageSizeBean
    }

    fun loadPageSizeFromFile(
        pageCount: Int,
        path: String
    ): PageSizeBean? {
        var pageSizeBean: PageSizeBean? = null
        try {
            val file = File(path)
            val size = file.length()
            var saveFile = File(
                //FileUtils.getExternalCacheDir(App.instance).path
                FileUtils.getStorageDirPath() + "/amupdf"
                        + File.separator + "page" + File.separator + file.nameWithoutExtension + ".json"
            )
            val content = StreamUtils.readStringFromFile(saveFile)
            if (!TextUtils.isEmpty(content)) {
                pageSizeBean = fromJson(pageCount, size, JSONObject(content))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return pageSizeBean
    }

    fun savePageSizeToFile(
        crop: Boolean,
        file: File,
        list: List<APage>,
    ) {
        savePageSizeToFile(if (crop) CropMode.AUTO else CropMode.NONE, file, list)
    }

    fun savePageSizeToFile(
        cropMode: Int,
        file: File,
        list: List<APage>,
    ) {
        var saveFile = File(
            //FileUtils.getExternalCacheDir(App.instance).path
            FileUtils.getStorageDirPath() + "/amupdf"
                    + File.separator + "page" + File.separator + file.nameWithoutExtension + ".json"
        )
        val content = toJson(cropMode, file.length(), list)
        StreamUtils.saveStringToFile(content, saveFile)
    }


    fun savePageSizeToFile(
        crop: Boolean,
        path: String,
        list: List<APage>,
    ) {
        savePageSizeToFile(if (crop) CropMode.AUTO else CropMode.NONE, path, list)
    }

    fun savePageSizeToFile(
        cropMode: Int,
        path: String,
        list: List<APage>,
    ) {
        val file = File(path)
        var saveFile = File(
            //FileUtils.getExternalCacheDir(App.instance).path
            FileUtils.getStorageDirPath() + "/amupdf"
                    + File.separator + "page" + File.separator + file.nameWithoutExtension + ".json"
        )
        val content = toJson(cropMode, file.length(), list)
        StreamUtils.saveStringToFile(content, saveFile)
    }

    private fun fromJson(pageCount: Int, fileSize: Long, jo: JSONObject): PageSizeBean? {
        val ja = jo.optJSONArray("pagesize")
        if (null == ja || ja.length() != pageCount) {
            Log.d("TAG", "new pagecount:$pageCount")
            return null
        }
        if (fileSize != jo.optLong("filesize")) {
            Log.d("TAG", "new filesize:$fileSize")
            return null
        }
        val pageSizeBean = PageSizeBean()
        val list = fromJson(ja)
        val crop = jo.optBoolean("crop")
        val cropMode = if (jo.has("cropMode")) {
            jo.optInt("cropMode")
        } else if (crop) {
            CropMode.AUTO
        } else {
            CropMode.NONE
        }
        list.forEach { it.applyCropMode(cropMode) }
        pageSizeBean.List = list
        pageSizeBean.crop = crop
        pageSizeBean.cropMode = cropMode
        return pageSizeBean
    }

    private fun fromJson(ja: JSONArray): List<APage> {
        val list = mutableListOf<APage>()
        for (i in 0 until ja.length()) {
            list.add(APage.fromJson(ja.optJSONObject(i)))
        }
        return list
    }

    private fun toJson(cropMode: Int, fileSize: Long, list: List<APage>): String {
        val jo = JSONObject()
        try {
            jo.put("crop", CropMode.isEnabled(cropMode))
            jo.put("cropMode", cropMode)
            jo.put("filesize", fileSize)
            jo.put("pagesize", toJsons(list))
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return jo.toString()
    }

    private fun toJsons(list: List<APage>): JSONArray {
        val jsonArray = JSONArray()
        for (aPage in list) {
            jsonArray.put(APage.toJson(aPage))
        }
        return jsonArray
    }

    fun deletePageSizeFromFile(path: String) {
        val file = File(path)
        val saveFile = File(
            FileUtils.getStorageDirPath() + "/amupdf"
                    + File.separator + "page" + File.separator + file.nameWithoutExtension + ".json"
        )
        if (saveFile.exists()) {
            saveFile.delete()
        }
    }

    class PageSizeBean {
        var List: List<APage>? = null
        var crop = false
        var cropMode: Int = CropMode.NONE
        var fileSize = 0L
    }
}