package com.earthpanda.hongguotv.data

import android.util.Log
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesStart
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.chooseSeriesStart
import java.io.IOException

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

    suspend fun continuation(
        detail: SeriesDetail,
        excludedIds: Set<String>,
        prepareFirstEpisode: suspend (ShortVideo) -> Boolean,
    ): Queue? {
        val nextSeason = content.nextSeason(detail)
        if (nextSeason != null) {
            val type = nextSeason.type ?: content.knownSeriesType(nextSeason.id) ?: try {
                findHomeType(nextSeason.id) ?: content.knownSeriesType(detail.summary.id)
            } catch (_: IOException) {
                null
            }
            return firstEpisodeQueue(nextSeason.copy(type = type)).also { prepareFirstEpisode(it.videos.first()) }
        }

        val type = detail.summary.type ?: content.knownSeriesType(detail.summary.id) ?: try {
            findHomeType(detail.summary.id)
        } catch (_: IOException) {
            null
        }
        if (type == null) {
            Log.i("LanternPlayback", "series continuation recommendation fallback from=${detail.summary.id}")
        }
        val readPage: suspend (Long) -> SeriesPage = if (type == null) {
            { cursor -> content.recommendations((cursor + 1).toInt()) }
        } else {
            { cursor -> content.series(type, cursor) }
        }
        var cursor = 0L
        var inspected = 0
        val seen = (excludedIds + detail.summary.id).toMutableSet()
        repeat(INITIAL_FEED_PAGES) {
            val page = readPage(cursor)
            for (candidate in page.series) {
                if (!seen.add(candidate.id)) continue
                if (++inspected > 5) return null
                try {
                    val queue = firstEpisodeQueue(candidate)
                    val currentGroup = detail.seasonGroupId
                    val sameGroup = currentGroup.isNotBlank() && currentGroup != "0" &&
                        queue.detail.seasonGroupId == currentGroup
                    if (!sameGroup && prepareFirstEpisode(queue.videos.first())) return queue
                } catch (_: IOException) {
                    continue
                } catch (_: SeriesPlaybackUnavailable) {
                    continue
                }
            }
            if (!page.hasMore || page.cursor <= cursor) return null
            cursor = page.cursor
        }
        return null
    }

    private suspend fun firstEpisodeQueue(summary: SeriesSummary): Queue {
        val detail = loadDetail(summary.id)
        val playable = detail.episodes.filter(::canPlay)
        if (playable.firstOrNull()?.number != 1) throw SeriesPlaybackUnavailable()
        val typedDetail = detail.copy(summary = detail.summary.copy(type = summary.type ?: detail.summary.type))
        return Queue(typedDetail, playable.map(SeriesEpisode::video), 0)
    }

    private suspend fun findHomeType(seriesId: String): SeriesType? {
        for (page in 1..INITIAL_FEED_PAGES) {
            val feed = content.recommendations(page)
            feed.series.firstOrNull { it.id == seriesId }?.type?.let { return it }
            if (!feed.hasMore) break
        }
        return null
    }

    suspend fun resolveEpisode(
        video: ShortVideo, previousSource: ResolvedEpisodeSource? = null,
        prefetch: Boolean = false,
    ): ResolvedEpisodeSource? =
        video.seriesId?.let { content.episodePlaybackSource(it, video.id, previousSource, prefetch) }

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
