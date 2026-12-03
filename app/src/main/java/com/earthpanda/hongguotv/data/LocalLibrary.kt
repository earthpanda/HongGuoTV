package com.earthpanda.hongguotv.data

import android.content.Context
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortVideo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class ContinueWatchingEntry(
    val series: SeriesSummary,
    val episodeNumber: Int,
    val progress: PlaybackProgress,
)

internal class LocalLibrary(
    context: Context,
    private val progressStore: PlaybackProgressStore,
    private val legacySeries: (ShortVideo) -> HistorySeries?,
) {
    private val preferences = context.getSharedPreferences("hongguo_tv_library", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private var savedSeries = preferences.getString("favorites", null)?.let { stored ->
        runCatching { json.decodeFromString<List<SeriesSummary>>(stored) }.getOrNull()
    }.orEmpty()

    @Synchronized
    fun favorites(): List<SeriesSummary> = savedSeries

    @Synchronized
    fun isFavorite(seriesId: String): Boolean = savedSeries.any { it.id == seriesId }

    @Synchronized
    fun setFavorite(series: SeriesSummary, favorite: Boolean) {
        val existing = savedSeries.filterNot { it.id == series.id }
        val updated = if (favorite) listOf(series) + existing else existing
        if (updated == savedSeries) return
        preferences.edit().putString("favorites", json.encodeToString(updated)).apply()
        savedSeries = updated
    }

    fun continueWatching(): List<ContinueWatchingEntry> = progressStore.history()
        .mapNotNull { entry ->
            val series = entry.series ?: legacySeries(entry.video) ?: return@mapNotNull null
            ContinueWatchingEntry(series.summary, series.episodeNumber, entry.progress)
        }
        .distinctBy { it.series.id }

    fun removeHistory(seriesId: String) {
        progressStore.removeHistory(seriesId) { video -> legacySeries(video)?.summary?.id }
    }
}
