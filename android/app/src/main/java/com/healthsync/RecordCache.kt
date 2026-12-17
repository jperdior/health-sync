package com.healthsync

import android.content.Context
import java.io.File

/**
 * On-device copy of every raw record already exported, one file per record type.
 *
 * Each line is `id<TAB>epochMillis<TAB>recordJson`. The record JSON is stored already
 * serialized, so building the Drive export is a plain copy of text and the app never
 * has to read Health Connect again for data it has already seen.
 */
class RecordCache(context: Context) {

    data class Entry(val id: String, val timeMs: Long, val json: String)

    private val dir = File(context.filesDir, "record_cache")

    fun exists(): Boolean = dir.isDirectory

    fun clear() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    fun typeNames(): List<String> {
        return dir.listFiles()
            ?.filter { it.name.endsWith(SUFFIX) }
            ?.map { it.name.removeSuffix(SUFFIX) }
            .orEmpty()
    }

    fun load(type: String): LinkedHashMap<String, Entry> {
        val map = LinkedHashMap<String, Entry>()
        val file = file(type)
        if (!file.exists()) return map
        file.useLines { lines ->
            lines.forEach { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size == 3) {
                    map[parts[0]] = Entry(parts[0], parts[1].toLongOrNull() ?: 0L, parts[2])
                }
            }
        }
        return map
    }

    fun save(type: String, entries: Collection<Entry>) {
        dir.mkdirs()
        val target = file(type)
        if (entries.isEmpty()) {
            target.delete()
            return
        }
        val tmp = File(dir, "$type$SUFFIX.tmp")
        tmp.bufferedWriter().use { writer ->
            entries.forEach { entry ->
                writer.write(entry.id)
                writer.write("\t")
                writer.write(entry.timeMs.toString())
                writer.write("\t")
                writer.write(entry.json)
                writer.write("\n")
            }
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    /** Streams the stored JSON of each record of [type], newest first. */
    fun forEachJson(type: String, block: (String) -> Unit) {
        val file = file(type)
        if (!file.exists()) return
        file.useLines { lines ->
            lines.forEach { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size == 3) block(parts[2])
            }
        }
    }

    fun count(type: String): Int {
        val file = file(type)
        if (!file.exists()) return 0
        return file.useLines { lines -> lines.count { it.isNotBlank() } }
    }

    /** Approximate size of the stored JSON for [type], in bytes. */
    fun bytes(type: String): Long {
        val file = file(type)
        return if (file.exists()) file.length() else 0L
    }

    private fun file(type: String) = File(dir, "$type$SUFFIX")

    companion object {
        private const val SUFFIX = ".jsonl"
    }
}
