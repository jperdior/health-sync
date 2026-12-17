package com.healthsync

import org.json.JSONArray
import org.json.JSONObject

object JsonUtil {
    fun toJsonValue(value: Any?): Any {
        return when (value) {
            null -> JSONObject.NULL
            is JSONObject -> value
            is JSONArray -> value
            is Map<*, *> -> JSONObject().apply {
                value.forEach { (key, entryValue) ->
                    put(key.toString(), toJsonValue(entryValue))
                }
            }
            is Iterable<*> -> JSONArray().apply {
                value.forEach { put(toJsonValue(it)) }
            }
            is Array<*> -> JSONArray().apply {
                value.forEach { put(toJsonValue(it)) }
            }
            is Boolean, is Number, is String -> value
            else -> value.toString()
        }
    }
}
