package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesStart
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.chooseSeriesStart

internal class SeriesPlaybackUnavailable : Exception()

internal class SeriesPlaybackRepository(private val content: ContentGateway) {
    data class WatchState(val progress: Map<String, PlaybackProgress>, val start: SeriesStart?)
    data class Queue(val detail: SeriesDetail, val videos: List<ShortVideo>, val selectedIndex: Int)

    suspend fun loadDetail(seriesId: String): SeriesDetail {
        val detail = content.seriesDetail(seriesId)
        return detail.copy(episodes = detail.episodes.sortedBy(SeriesEpisode::number))
    }

    suspend fun watchState(episodes: List<SeriesEpisode>): WatchState {
        val progress = content.localProgress(episodes.map { it.video.id })
        return WatchState(progress, chooseSeriesStart(episodes.filter(::canPlay), progress))
    }

    suspend fun loadQueue(seriesId: String, episodeId: String? = null): Queue {
        val detail = loadDetail(seriesId)
        val playable = detail.episodes.filter(::canPlay)
        if (playable.isEmpty()) throw SeriesPlaybackUnavailable()

        val target = episodeId ?: watchState(playable).start?.episode?.video?.id
        val index = playable.indexOfFirst { it.video.id == target }
        check(index >= 0) { "该分集暂不可播放" }
        return Queue(detail, playable.map(SeriesEpisode::video), index)
    }

    suspend fun resolveEpisode(
        video: ShortVideo, previousSource: ResolvedEpisodeSource? = null,
    ): ResolvedEpisodeSource? =
        video.seriesId?.let { content.episodePlaybackSource(it, video.id, previousSource) }

    suspend fun resumeProgress(video: ShortVideo): PlaybackProgress {
        val saved = content.localProgress(video.id)
        return PlaybackProgress(
            positionMs = maxOf(saved?.positionMs ?: 0L, video.remoteProgressMs),
            durationMs = saved?.durationMs?.takeIf { it > 0 } ?: video.durationMs,
        )
    }

    suspend fun saveProgress(video: ShortVideo, positionMs: Long, durationMs: Long) =
        content.saveLocalProgress(video, positionMs, durationMs)

    private fun canPlay(episode: SeriesEpisode): Boolean =
        episode.playable && (episode.video.seriesId != null || episode.video.playUrls.any(String::isNotBlank))
}
