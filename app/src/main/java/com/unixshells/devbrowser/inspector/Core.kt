package com.unixshells.devbrowser.inspector

import org.json.JSONArray
import org.json.JSONObject

/** A tiny observer list. Models emit on the UI thread; panels subscribe while visible. */
class Signal {
    private val listeners = mutableListOf<() -> Unit>()
    fun add(l: () -> Unit) { listeners += l }
    fun remove(l: () -> Unit) { listeners -= l }
    fun emit() = listeners.toList().forEach { it() }
}

fun JSONObject.str(key: String): String? = if (has(key) && !isNull(key)) optString(key) else null
fun JSONObject.obj(key: String): JSONObject? = optJSONObject(key)
fun JSONObject.arr(key: String): JSONArray = optJSONArray(key) ?: JSONArray()
fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }
fun jsonOf(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
    pairs.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
}

/** The error message of a CDP reply, or null when it succeeded. */
fun JSONObject.cdpError(): String? = optJSONObject("error")?.optString("message")
fun JSONObject.result(): JSONObject = optJSONObject("result") ?: JSONObject()

data class CallFrameRef(val functionName: String, val url: String, val line: Int, val column: Int)

fun parseStack(stack: JSONObject?): List<CallFrameRef> = stack?.arr("callFrames")?.objects()?.map {
    CallFrameRef(it.optString("functionName"), it.optString("url"), it.optInt("lineNumber"), it.optInt("columnNumber"))
} ?: emptyList()
