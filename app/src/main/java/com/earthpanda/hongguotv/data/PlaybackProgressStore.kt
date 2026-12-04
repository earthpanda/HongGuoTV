package com.earthpanda.hongguotv.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.ShortVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

internal class PlaybackProgressStore(private val database: LibraryDatabase) {
    suspend fun save(video: ShortVideo, positionMs: Long, durationMs: Long, series: HistorySeries?) {
        if (video.id.isBlank()) return
        withContext(Dispatchers.IO) {
            try {
                saveProgress(video, positionMs, durationMs, series)
            } catch (error: SQLiteException) {
                Log.w(TAG, "Could not save playback progress", error)
            }
        }
    }

    private fun saveProgress(video: ShortVideo, positionMs: Long, durationMs: Long, series: HistorySeries?) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val resolvedDuration = durationMs.takeIf { it > 0L } ?: db.rawQuery(
                "SELECT duration_ms FROM playback_progress WHERE video_id = ?",
                arrayOf(video.id),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            if (resolvedDuration != null) {
                val values = progressValues(positionMs.coerceIn(0L, resolvedDuration), resolvedDuration, System.currentTimeMillis())
                if (series != null) {
                    values.put("series_id", series.summary.id)
                    values.put("series_summary", json.encodeToString(HistorySeries.serializer(), series))
                }
                if (db.update(TABLE, values, "video_id = ?", arrayOf(video.id)) == 0) {
                    values.put("video_id", video.id)
                    values.put("series_id", series?.summary?.id ?: video.seriesId)
                    db.insertOrThrow(TABLE, null, values)
                    db.execSQL(
                        """
                        DELETE FROM playback_progress WHERE rowid IN (
                            SELECT rowid FROM playback_progress
                            ORDER BY updated_at_ms DESC, rowid DESC LIMIT -1 OFFSET $MAX_RECORDS
                        )
                        """.trimIndent(),
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun load(videoIds: Collection<String>): Map<String, PlaybackProgress> {
        if (videoIds.isEmpty()) return emptyMap()
        return withContext(Dispatchers.IO) {
            val db = database.readableDatabase
            buildMap {
                for (ids in videoIds.distinct().chunked(MAX_RECORDS)) {
                    val placeholders = ids.joinToString(",") { "?" }
                    db.rawQuery(
                        "SELECT video_id, position_ms, duration_ms, updated_at_ms FROM playback_progress WHERE video_id IN ($placeholders)",
                        ids.toTypedArray(),
                    ).use { cursor ->
                        while (cursor.moveToNext()) put(cursor.getString(0), cursor.progressAt(1))
                    }
                }
            }
        }
    }

    suspend fun history(legacySeries: (String) -> HistorySeries?): List<ContinueWatchingEntry> = withContext(Dispatchers.IO) {
        database.readableDatabase.rawQuery(
            """
            SELECT series_summary, legacy_episode_id, position_ms, duration_ms, updated_at_ms
            FROM playback_progress AS progress
            WHERE (series_summary IS NULL AND legacy_episode_id IS NOT NULL)
               OR (series_summary IS NOT NULL AND rowid = (
                   SELECT rowid FROM playback_progress
                   WHERE series_id = progress.series_id AND series_summary IS NOT NULL
                   ORDER BY updated_at_ms DESC, rowid DESC LIMIT 1
               ))
            ORDER BY updated_at_ms DESC, rowid DESC
            """.trimIndent(),
            null,
        ).use { cursor ->
            buildList {
                val seen = mutableSetOf<String>()
                while (cursor.moveToNext()) {
                    val series = if (cursor.isNull(0)) cursor.getString(1)?.let(legacySeries)
                        else json.decodeFromString(HistorySeries.serializer(), cursor.getString(0))
                    if (series != null && seen.add(series.summary.id)) {
                        add(ContinueWatchingEntry(series.summary, series.episodeNumber, cursor.progressAt(2)))
                    }
                }
            }
        }
    }

    suspend fun removeHistory(seriesId: String, legacySeries: (String) -> HistorySeries?) = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE, "series_id = ?", arrayOf(seriesId))
            val legacyIds = db.rawQuery(
                "SELECT video_id, legacy_episode_id FROM playback_progress WHERE series_id IS NULL AND legacy_episode_id IS NOT NULL",
                null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        if (legacySeries(cursor.getString(1))?.summary?.id == seriesId) add(cursor.getString(0))
                    }
                }
            }
            legacyIds.forEach { db.delete(TABLE, "video_id = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.progressAt(offset: Int) = PlaybackProgress(getLong(offset), getLong(offset + 1), getLong(offset + 2))

    @Serializable
    private data class LegacyProgress(
        val positionMs: Long,
        val durationMs: Long,
        val updatedAtMs: Long,
        val video: LegacyVideo? = null,
        val series: HistorySeries? = null,
    )

    @Serializable
    private data class LegacyVideo(
        val id: String,
        val playUrls: List<String> = emptyList(),
        val seriesId: String? = null,
    ) {
        fun historyId() = id.takeIf { it.isNotBlank() && (seriesId != null || playUrls.isNotEmpty()) }
    }

    companion object {
        private const val TAG = "PlaybackProgressStore"
        private const val TABLE = "playback_progress"
        private const val MAX_RECORDS = 400
        private const val LEGACY_PREFERENCES = "hongguo_tv_playback_progress"
        private val json = Json { ignoreUnknownKeys = true }

        // SQLiteOpenHelper runs schema changes and the import inside a single transaction.
        fun createTable(db: SQLiteDatabase, context: Context) {
            db.execSQL(
                """
                CREATE TABLE playback_progress (
                    video_id TEXT PRIMARY KEY NOT NULL,
                    series_id TEXT,
                    position_ms INTEGER NOT NULL,
                    duration_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    series_summary TEXT,
                    legacy_episode_id TEXT
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE INDEX playback_progress_series ON playback_progress (series_id, updated_at_ms DESC)")
            db.execSQL("CREATE INDEX playback_progress_recent ON playback_progress (updated_at_ms DESC)")

            val prefs = context.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
            val stored = prefs.getString("progress", null) ?: return
            val records = try {
                (json.parseToJsonElement(stored) as? JsonObject)?.get("values") as? JsonObject
            } catch (_: SerializationException) {
                null
            }
            if (records == null) {
                Log.w(TAG, "Could not read legacy playback progress")
                return
            }
            for ((videoId, element) in records) {
                if (videoId.isBlank()) continue
                val progress = try {
                    json.decodeFromJsonElement<LegacyProgress>(element)
                } catch (_: SerializationException) {
                    Log.w(TAG, "Skipped invalid legacy playback progress entry")
                    continue
                }
                val historyId = progress.video?.historyId()
                val values = progressValues(progress.positionMs, progress.durationMs, progress.updatedAtMs).apply {
                    put("video_id", videoId)
                    put("series_id", progress.series?.summary?.id ?: progress.video?.seriesId)
                    if (historyId != null) {
                        val series = progress.series
                        if (series == null) put("legacy_episode_id", historyId)
                        else put("series_summary", json.encodeToString(HistorySeries.serializer(), series))
                    }
                }
                db.insertOrThrow(TABLE, null, values)
            }
        }

        fun deleteLegacyProgress(context: Context) {
            if (context.deleteSharedPreferences(LEGACY_PREFERENCES)) {
                Log.d(TAG, "Legacy playback progress preferences cleared")
            } else {
                Log.w(TAG, "Could not delete legacy playback progress preferences")
            }
        }

        private fun progressValues(positionMs: Long, durationMs: Long, updatedAtMs: Long) = ContentValues().apply {
            put("position_ms", positionMs)
            put("duration_ms", durationMs)
            put("updated_at_ms", updatedAtMs)
        }
    }
}
