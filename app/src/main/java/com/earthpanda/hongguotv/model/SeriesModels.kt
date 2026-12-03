package com.earthpanda.hongguotv.model

import kotlinx.serialization.Serializable

enum class SeriesType { SHORT, COMIC, AI }

@Serializable
data class SeriesSummary(
    val id: String,
    val title: String,
    val coverUrl: String?,
    val episodeCount: Int,
    val rank: Int? = null,
)

data class SeriesPage(
    val series: List<SeriesSummary>,
    val cursor: Long,
    val hasMore: Boolean,
)

data class SeriesDetail(
    val summary: SeriesSummary,
    val synopsis: String,
    val episodes: List<SeriesEpisode>,
)

data class SeriesEpisode(val number: Int, val video: ShortVideo, val playable: Boolean = true)

internal data class SeriesStart(val episode: SeriesEpisode, val kind: Kind) {
    enum class Kind { PLAY, RESUME, NEXT, REPLAY }
}

internal fun chooseSeriesStart(
    episodes: List<SeriesEpisode>,
    progress: Map<String, PlaybackProgress>,
): SeriesStart? {
    val playable = episodes.filter { it.playable }
    val first = playable.firstOrNull() ?: return null
    val last = playable.filter { it.video.id in progress }
        .maxByOrNull { progress.getValue(it.video.id).updatedAtMs }
        ?: return SeriesStart(first, SeriesStart.Kind.PLAY)
    val saved = progress.getValue(last.video.id)
    if (saved.durationMs > 0 && saved.positionMs >= saved.durationMs) {
        val next = playable.firstOrNull { it.number > last.number }
        return if (next != null) SeriesStart(next, SeriesStart.Kind.NEXT)
            else SeriesStart(last, SeriesStart.Kind.REPLAY)
    }
    return SeriesStart(last, SeriesStart.Kind.RESUME)
}
