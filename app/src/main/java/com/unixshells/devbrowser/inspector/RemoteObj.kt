package com.unixshells.devbrowser.inspector

import org.json.JSONObject

data class PreviewProp(val name: String, val type: String, val subtype: String?, val value: String?)

/** A JS value as reported over CDP (Runtime.RemoteObject). */
data class RemoteObj(
    val type: String,
    val subtype: String?,
    val className: String?,
    val value: Any?,
    val unserializable: String?,
    val description: String?,
    val objectId: String?,
    val previewProps: List<PreviewProp>,
    val previewEntries: List<Pair<String?, String>>,
    val overflow: Boolean,
) {
    val expandable get() = objectId != null && type == "object" && subtype != "null" || type == "function" && objectId != null

    /** Short text for lists and console lines. [top] prints strings without quotes. */
    fun format(top: Boolean = false): String = when (type) {
        "string" -> if (top) value.toString() else quote(value.toString())
        "number", "bigint" -> unserializable ?: description ?: value.toString()
        "boolean" -> value.toString()
        "undefined" -> "undefined"
        "symbol" -> description ?: "Symbol()"
        "function" -> "ƒ " + (description?.substringBefore('{')?.removePrefix("function ")?.removePrefix("async function ")?.trim()?.take(80) ?: "()")
        "object" -> formatObject()
        else -> description ?: type
    }

    private fun formatObject(): String = when (subtype) {
        "null" -> "null"
        "node" -> description ?: "node"
        "regexp", "date", "error" -> description ?: className ?: "Object"
        "array", "typedarray" -> {
            val items = previewProps.joinToString(", ") { it.short() }
            "${description ?: "Array"} [$items${if (overflow) ", …" else ""}]"
        }
        "map", "set", "weakmap", "weakset" -> {
            val items = previewEntries.joinToString(", ") { (k, v) -> if (k != null) "$k => $v" else v }
            "${description ?: className} {$items${if (overflow) ", …" else ""}}"
        }
        else -> {
            if (previewProps.isEmpty() && !overflow) {
                val c = className ?: "Object"
                if (c == "Object") "{}" else c
            } else {
                val prefix = if (className != null && className != "Object") "$className " else ""
                prefix + "{" + previewProps.joinToString(", ") { "${it.name}: ${it.short()}" } + (if (overflow) ", …" else "") + "}"
            }
        }
    }

    companion object {
        fun quote(s: String): String = "\"" + (if (s.length > 200) s.take(200) + "…" else s)
            .replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

        private fun PreviewProp.short(): String = when (type) {
            "string" -> quote(value ?: "")
            "object" -> when {
                subtype == "null" -> "null"
                subtype == "array" -> value ?: "Array"
                subtype == "node" -> value ?: "node"
                else -> if (value.isNullOrEmpty() || value == "Object") "{…}" else value
            }
            "function" -> "ƒ"
            else -> value ?: type
        }

        fun parse(o: JSONObject?): RemoteObj {
            if (o == null) return RemoteObj("undefined", null, null, null, null, null, null, emptyList(), emptyList(), false)
            val preview = o.optJSONObject("preview")
            val props = preview?.arr("properties")?.objects()?.map {
                PreviewProp(it.optString("name"), it.optString("type"), it.str("subtype"), it.str("value"))
            } ?: emptyList()
            val entries = preview?.arr("entries")?.objects()?.map { e ->
                val k = e.optJSONObject("key")?.let { describePreview(it) }
                k to describePreview(e.optJSONObject("value") ?: JSONObject())
            } ?: emptyList()
            val value: Any? = if (o.has("value") && !o.isNull("value")) o.get("value") else if (o.has("value")) null else null
            return RemoteObj(
                type = o.optString("type", "undefined"),
                subtype = o.str("subtype"),
                className = o.str("className"),
                value = value,
                unserializable = o.str("unserializableValue"),
                description = o.str("description"),
                objectId = o.str("objectId"),
                previewProps = props,
                previewEntries = entries,
                overflow = preview?.optBoolean("overflow") ?: false,
            )
        }

        private fun describePreview(p: JSONObject): String {
            val props = p.arr("properties").objects()
            return when {
                p.optString("type") == "string" -> quote(p.optString("description"))
                props.isNotEmpty() -> "{" + props.joinToString(", ") { "${it.optString("name")}: ${it.optString("value")}" } + "}"
                else -> p.optString("description", p.optString("type"))
            }
        }
    }
}

/** One row of an expanded object. */
data class PropertyNode(val name: String, val value: RemoteObj?, val isGetter: Boolean, val enumerable: Boolean, val internal: Boolean)
