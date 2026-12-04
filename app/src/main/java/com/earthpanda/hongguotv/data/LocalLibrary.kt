package com.earthpanda.hongguotv.data

import android.content.Context
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    private val favoritesDatabase = FavoritesDatabase(context.applicationContext)

    suspend fun favorites(): List<SeriesSummary> = withContext(Dispatchers.IO) { favoritesDatabase.all() }

    suspend fun isFavorite(seriesId: String): Boolean = withContext(Dispatchers.IO) { favoritesDatabase.contains(seriesId) }

    suspend fun setFavorite(series: SeriesSummary, favorite: Boolean) = withContext(Dispatchers.IO) {
        favoritesDatabase.setFavorite(series, favorite)
    }

    suspend fun toggleFavorite(series: SeriesSummary): Boolean = withContext(Dispatchers.IO) {
        favoritesDatabase.toggle(series)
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
