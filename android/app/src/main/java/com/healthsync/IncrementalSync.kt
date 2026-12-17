package com.healthsync

import android.content.Context
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.Record
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass

data class SyncResult(
    val snapshot: HealthSnapshot,
    /** "full" (first sync or forced) or "incremental". */
    val mode: String,
    val upserted: Int,
    val deleted: Int,
    val pruned: Int,
    /** False when nothing changed since the last upload, so Drive was not touched. */
    val uploaded: Boolean,
    val totalRecords: Int,
    val typesWithData: Int
)

/**
 * Incremental export.
 *
 * The first sync (or a forced one) reads the last 30 days from Health Connect, as
 * before, and keeps the serialized records in [RecordCache]. Every later sync only asks
 * Health Connect what changed since the previous one (Changes API), applies that to the
 * cache, drops records older than 30 days and, only if something changed, streams the
 * file to Drive. The JSON written keeps the same shape as before.
 */
object IncrementalSync {

    private const val PREFS = "health_sync_incremental"
    private const val KEY_TOKEN = "changes_token"
    private const val KEY_TOKEN_TYPES = "changes_token_types"
    private const val KEY_DIRTY = "cache_not_uploaded"
    private const val KEY_LAST_SUMMARY_HASH = "last_uploaded_summary_hash"
    private const val KEY_ERRORS = "extraction_errors"

    const val MAX_RECORDS_PER_TYPE = 5_000

    /** Raw records budget; summaries and metadata add well under 1 MB on top. */
    const val RAW_BYTES_BUDGET = 6_500_000L

    private val mutex = Mutex()

    fun markDirty(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DIRTY, true)
            .apply()
    }

    suspend fun run(
        context: Context,
        manager: HealthConnectManager,
        forceFull: Boolean = false
    ): SyncResult = mutex.withLock {
        withContext(Dispatchers.IO) { runLocked(context.applicationContext, manager, forceFull) }
    }

    private suspend fun runLocked(
        context: Context,
        manager: HealthConnectManager,
        forceFull: Boolean
    ): SyncResult {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cache = RecordCache(context)
        val now = Instant.now()
        val cutoffMs = now.minus(Duration.ofDays(HealthConnectManager.EXPORT_HISTORY_DAYS)).toEpochMilli()

        val types = manager.grantedRecordTypes(manager.grantedPermissions())
        val typesKey = types.map { it.java.simpleName }.sorted().joinToString(",")

        var token = prefs.getString(KEY_TOKEN, null)
        if (forceFull || !cache.exists() || prefs.getString(KEY_TOKEN_TYPES, null) != typesKey) {
            token = null
        }

        var mode = "incremental"
        var upserted = 0
        var deleted = 0
        var errors = JSONObject(prefs.getString(KEY_ERRORS, "{}") ?: "{}")

        val pending = token?.let { readChanges(manager, it) }
        if (pending == null) {
            // First sync, forced, new permissions or expired token: read everything once.
            mode = "full"
            // Take the token first so nothing written during the read is missed.
            val newToken = if (types.isEmpty()) null else manager.changesToken(types)
            errors = fullRead(manager, cache, types, Instant.ofEpochMilli(cutoffMs), now)
            upserted = types.sumOf { cache.count(it.java.simpleName) }
            token = newToken
        } else {
            val applied = applyChanges(cache, pending)
            upserted = applied.first
            deleted = applied.second
            token = pending.nextToken
        }

        val pruned = prune(cache, cutoffMs) + trimToBudget(cache)

        val changed = mode == "full" || upserted > 0 || deleted > 0 || pruned > 0
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_TOKEN_TYPES, typesKey)
            .putString(KEY_ERRORS, errors.toString())
            .putBoolean(KEY_DIRTY, prefs.getBoolean(KEY_DIRTY, false) || changed)
            .apply()

        val snapshot = manager.readTodaySnapshot()
        val summaryHash = DriveClient.summaryHash(snapshot)
        val mustUpload = prefs.getBoolean(KEY_DIRTY, false) ||
            prefs.getString(KEY_LAST_SUMMARY_HASH, null) != summaryHash

        if (mustUpload) {
            DriveClient.writeExport(
                context = context,
                snapshot = snapshot,
                cache = cache,
                typeNames = manager.supportedRecordTypeNames,
                grantedTypeNames = types.map { it.java.simpleName }.toSet(),
                excludedTypeNames = manager.excludedRecordTypeNames,
                extractionErrors = errors,
                syncInfo = JSONObject().apply {
                    put("mode", mode)
                    put("records_upserted", upserted)
                    put("records_deleted", deleted)
                    put("records_pruned", pruned)
                }
            )
            prefs.edit()
                .putBoolean(KEY_DIRTY, false)
                .putString(KEY_LAST_SUMMARY_HASH, summaryHash)
                .apply()
        }

        val counts = manager.supportedRecordTypeNames.map { cache.count(it) }
        return SyncResult(
            snapshot = snapshot,
            mode = mode,
            upserted = upserted,
            deleted = deleted,
            pruned = pruned,
            uploaded = mustUpload,
            totalRecords = counts.sum(),
            typesWithData = counts.count { it > 0 }
        )
    }

    private class PendingChanges(
        /** Record id -> (type, entry); a null entry means the record was deleted. */
        val ops: LinkedHashMap<String, Pair<String?, RecordCache.Entry?>>,
        val nextToken: String
    )

    /** Returns null when the token can no longer be used and a full read is needed. */
    private suspend fun readChanges(manager: HealthConnectManager, startToken: String): PendingChanges? {
        val ops = LinkedHashMap<String, Pair<String?, RecordCache.Entry?>>()
        var token = startToken
        try {
            do {
                val response = manager.readChanges(token)
                if (response.changesTokenExpired) return null
                for (change in response.changes) {
                    when (change) {
                        is UpsertionChange -> {
                            val record = change.record
                            val entry = toEntry(manager, record)
                            ops[entry.id] = record.javaClass.simpleName to entry
                        }
                        is DeletionChange -> ops[change.recordId] = null to null
                    }
                }
                token = response.nextChangesToken
            } while (response.hasMore)
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return PendingChanges(ops, token)
    }

    private fun applyChanges(cache: RecordCache, pending: PendingChanges): Pair<Int, Int> {
        if (pending.ops.isEmpty()) return 0 to 0
        val upsertsByType = pending.ops.values
            .filter { it.second != null }
            .groupBy({ it.first!! }, { it.second!! })
        val deletedIds = pending.ops.filterValues { it.second == null }.keys

        var deleted = 0
        val types = (cache.typeNames() + upsertsByType.keys).toSet()
        for (type in types) {
            val map = cache.load(type)
            var touched = false
            deletedIds.forEach { id -> if (map.remove(id) != null) { deleted++; touched = true } }
            upsertsByType[type]?.forEach { entry ->
                map.remove(entry.id)
                map[entry.id] = entry
                touched = true
            }
            if (touched) cache.save(type, sortAndCap(map.values))
        }
        return upsertsByType.values.sumOf { it.size } to deleted
    }

    private suspend fun fullRead(
        manager: HealthConnectManager,
        cache: RecordCache,
        types: List<KClass<out Record>>,
        since: Instant,
        until: Instant
    ): JSONObject {
        cache.clear()
        val errors = JSONObject()
        for (type in types) {
            val name = type.java.simpleName
            try {
                val entries = ArrayList<RecordCache.Entry>()
                manager.readRecentRecords(type, since, until, MAX_RECORDS_PER_TYPE) { record ->
                    entries += toEntry(manager, record)
                }
                cache.save(name, sortAndCap(entries))
            } catch (e: SecurityException) {
                errors.put(name, "Permission not granted")
            } catch (e: Exception) {
                errors.put(name, e.message ?: e.javaClass.simpleName)
            }
        }
        return errors
    }

    /** Drops records older than the export window. Returns how many were dropped. */
    private fun prune(cache: RecordCache, cutoffMs: Long): Int {
        var pruned = 0
        for (type in cache.typeNames()) {
            val map = cache.load(type)
            val kept = map.values.filter { it.timeMs >= cutoffMs }
            val capped = sortAndCap(kept)
            if (capped.size != map.size) {
                pruned += map.size - capped.size
                cache.save(type, capped)
            }
        }
        return pruned
    }

    /**
     * Keeps the raw records under [RAW_BYTES_BUDGET] so the Drive file stays small
     * enough to download: drops the oldest records of the biggest type until it fits.
     */
    private fun trimToBudget(cache: RecordCache): Int {
        val sizes = cache.typeNames().associateWith { cache.bytes(it) }.toMutableMap()
        var total = sizes.values.sum()
        var trimmed = 0
        while (total > RAW_BYTES_BUDGET) {
            val (type, size) = sizes.maxByOrNull { it.value } ?: break
            val entries = cache.load(type).values.sortedByDescending { it.timeMs }
            if (entries.isEmpty()) break
            val drop = maxOf(1, entries.size / 10)
            val kept = entries.dropLast(drop)
            cache.save(type, kept)
            trimmed += drop
            val newSize = cache.bytes(type)
            total -= size - newSize
            sizes[type] = newSize
        }
        return trimmed
    }

    /** Newest first, at most [MAX_RECORDS_PER_TYPE]. */
    private fun sortAndCap(entries: Collection<RecordCache.Entry>): List<RecordCache.Entry> {
        return entries.sortedByDescending { it.timeMs }.take(MAX_RECORDS_PER_TYPE)
    }

    private fun toEntry(manager: HealthConnectManager, record: Record): RecordCache.Entry {
        // Records with no readable time are never pruned.
        val time = manager.recordTime(record)?.toEpochMilli() ?: Long.MAX_VALUE
        return RecordCache.Entry(record.metadata.id, time, manager.recordToJson(record))
    }
}
