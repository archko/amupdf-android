package cn.archko.pdf.core.common

import cn.archko.pdf.core.entity.BookProgress
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.*

/**
 * 存储最近阅读的记录
 *
 * @author: archko 2014/4/17 :15:05
 */
object BookProgressParser {
    @JvmStatic
    fun addProgressToJson(progress: BookProgress, ja: JSONArray) {
        val tmp = JSONObject()
        try {
            tmp.put("index", progress.index)
            tmp.put("path", URLEncoder.encode(progress.path, Charsets.UTF_8.name()))
            tmp.put("name", progress.name)
            tmp.put("ext", progress.ext)
            tmp.put("md5", progress.md5)
            tmp.put("pageCount", progress.pageCount)
            tmp.put("size", progress.size)
            tmp.put("firstTimestampe", progress.firstTimestampe)
            tmp.put("lastTimestampe", progress.lastTimestampe)
            tmp.put("readTimes", progress.readTimes)
            tmp.put("progress", progress.progress)
            tmp.put("page", progress.page)
            tmp.put("zoomLevel", progress.zoomLevel)
            tmp.put("rotation", progress.rotation)
            tmp.put("offsetX", progress.offsetX)
            tmp.put("offsetY", progress.offsetY)
            tmp.put("pageOffsetX", progress.pageOffsetX)
            tmp.put("pageOffsetY", progress.pageOffsetY)
            tmp.put("autoCrop", progress.autoCrop)
            tmp.put("reflow", progress.reflow)
            tmp.put("isFavorited", progress.isFavorited)
            tmp.put("inRecent", progress.inRecent)
            tmp.put("scrollOrientation", progress.scrollOrientation)
            tmp.put("screenOrientation", progress.screenOrientation)
            tmp.put("reflowFontSize", progress.reflowFontSize)
            tmp.put("reflowWordSpacing", progress.reflowWordSpacing)
            ja.put(tmp)
        } catch (e: JSONException) {
            e.printStackTrace()
        }
    }

    @Throws(Exception::class)
    fun parseProgress(jsonobject: JSONObject?): BookProgress? {
        if (null == jsonobject) {
            return null
        }
        var bean: BookProgress? = null
        try {
            bean = BookProgress(
                URLDecoder.decode(jsonobject.optString("path"), Charsets.UTF_8.name())
            )
            bean.index = jsonobject.optInt("index")
            bean.name = jsonobject.optString("name")
            bean.ext = jsonobject.optString("ext")
            bean.md5 = jsonobject.optString("md5")
            bean.pageCount = jsonobject.optInt("pageCount")
            bean.size = jsonobject.optLong("size")
            bean.firstTimestampe = jsonobject.optLong("firstTimestampe")
            bean.lastTimestampe = jsonobject.optLong("lastTimestampe")
            bean.readTimes = jsonobject.optInt("readTimes")
            bean.progress = jsonobject.optInt("progress")
            bean.page = jsonobject.optInt("page")
            bean.zoomLevel = jsonobject.optInt("zoomLevel").toFloat()
            bean.rotation = jsonobject.optInt("rotation")
            bean.offsetX = jsonobject.optInt("offsetX")
            bean.offsetY = jsonobject.optInt("offsetY")
            bean.pageOffsetX = jsonobject.optInt("pageOffsetX")
            bean.pageOffsetY = jsonobject.optInt("pageOffsetY")
            bean.autoCrop = jsonobject.optInt("autoCrop")
            bean.reflow = jsonobject.optInt("reflow")
            bean.isFavorited = jsonobject.optInt("isFavorited")
            bean.inRecent = jsonobject.optInt("inRecent")
            if (jsonobject.has("scrollOrientation")) {
                bean.scrollOrientation = jsonobject.optInt("scrollOrientation")
            } else {
                bean.scrollOrientation = 1
            }
            if (jsonobject.has("screenOrientation")) {
                bean.screenOrientation = jsonobject.optInt("screenOrientation")
            } else {
                bean.screenOrientation = -1
            }
            bean.reflowFontSize = jsonobject.optDouble("reflowFontSize", 1.0).toFloat()
            bean.reflowWordSpacing = jsonobject.optDouble("reflowWordSpacing", 0.3).toFloat()

        } catch (jsonexception: Exception) {
            throw Exception(jsonexception.message + ":" + jsonobject, jsonexception)
        }
        return bean
    }

    /**
     * @return
     */
    @JvmStatic
    fun parseProgresses(jo: String): ArrayList<BookProgress> {
        val arraylist: ArrayList<BookProgress> = ArrayList<BookProgress>()
        var i = 0
        try {
            val json = JSONObject(jo)
            val jsonarray = json.optJSONArray("root") ?: return arraylist
            val len = jsonarray.length()
            var bean: BookProgress?
            while (i < len) {
                bean = parseProgress(jsonarray.optJSONObject(i))
                arraylist.add(bean!!)
                i++
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return arraylist
    }
}
