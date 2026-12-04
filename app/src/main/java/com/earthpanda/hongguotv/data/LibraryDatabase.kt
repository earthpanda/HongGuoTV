package com.earthpanda.hongguotv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.earthpanda.hongguotv.model.SeriesSummary
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Local library database. Call from an IO dispatcher. */
internal class LibraryDatabase(private val context: Context) : SQLiteOpenHelper(context, "library.db", null, 2) {
    private val legacy = context.getSharedPreferences("hongguo_tv_library", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE favorites (
                added_order INTEGER PRIMARY KEY,
                series_id TEXT NOT NULL UNIQUE,
                summary TEXT NOT NULL
            )
            """.trimIndent(),
        )
        PlaybackProgressStore.createTable(db, context)
        // SQLiteOpenHelper creates the schema and imports the existing list in one transaction.
        val stored = legacy.getString("favorites", null) ?: return
        val series = try {
            json.decodeFromString<List<SeriesSummary>>(stored)
        } catch (error: SerializationException) {
            Log.w("FavoritesDatabase", "Could not read legacy favorites", error)
            return
        }
        series.distinctBy(SeriesSummary::id).asReversed().forEach { insert(db, it) }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) {
            "Missing library database migration from $oldVersion to $newVersion"
        }
        PlaybackProgressStore.createTable(db, context)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // SQLiteOpenHelper commits the migration before onOpen, including on first launch after an upgrade.
        PlaybackProgressStore.deleteLegacyProgress(context)
    }

    fun all(): List<SeriesSummary> = readableDatabase.rawQuery(
        "SELECT summary FROM favorites ORDER BY added_order DESC", null,
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(json.decodeFromString<SeriesSummary>(cursor.getString(0))) }
    }

    fun contains(seriesId: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM favorites WHERE series_id = ?", arrayOf(seriesId),
    ).use { it.moveToFirst() }

    fun setFavorite(series: SeriesSummary, favorite: Boolean) {
        val db = writableDatabase
        if (favorite) insert(db, series)
        else db.delete("favorites", "series_id = ?", arrayOf(series.id))
    }

    fun toggle(series: SeriesSummary): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val added = db.delete("favorites", "series_id = ?", arrayOf(series.id)) == 0
            if (added) insert(db, series)
            db.setTransactionSuccessful()
            return added
        } finally {
            db.endTransaction()
        }
    }

    private fun insert(db: SQLiteDatabase, series: SeriesSummary) {
        val values = ContentValues().apply {
            put("series_id", series.id)
            put("summary", json.encodeToString(series))
        }
        db.insertWithOnConflict("favorites", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }
}
