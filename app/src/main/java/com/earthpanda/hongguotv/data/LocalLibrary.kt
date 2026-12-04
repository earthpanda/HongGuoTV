package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.HistorySeries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ContinueWatchingEntry(
    val series: SeriesSummary,
    val episodeNumber: Int,
    val progress: PlaybackProgress,
)

internal class LocalLibrary(
    private val database: LibraryDatabase,
    private val progressStore: PlaybackProgressStore,
    private val legacySeries: (String) -> HistorySeries?,
) {
    suspend fun favorites(): List<SeriesSummary> = withContext(Dispatchers.IO) { database.all() }

    suspend fun isFavorite(seriesId: String): Boolean = withContext(Dispatchers.IO) { database.contains(seriesId) }

    suspend fun setFavorite(series: SeriesSummary, favorite: Boolean) = withContext(Dispatchers.IO) {
        database.setFavorite(series, favorite)
    }

    suspend fun toggleFavorite(series: SeriesSummary): Boolean = withContext(Dispatchers.IO) {
        database.toggle(series)
    }

    suspend fun continueWatching(): List<ContinueWatchingEntry> = progressStore.history(legacySeries)

    suspend fun removeHistory(seriesId: String) = progressStore.removeHistory(seriesId, legacySeries)
}
