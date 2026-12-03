package com.earthpanda.hongguotv

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.appendUniqueFeedItems
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesPlaybackIssue
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.chooseSeriesStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class SeriesPlaybackUnavailable(@get:StringRes val messageId: Int) : Exception()

@StringRes
internal fun SeriesDetail.playbackUnavailableMessage(): Int = when (playbackIssue) {
    SeriesPlaybackIssue.SOURCE_NOT_CONFIGURED -> R.string.series_full_playback_not_configured
    SeriesPlaybackIssue.DIRECTORY_UNAVAILABLE -> R.string.series_full_playback_unavailable
    null -> R.string.series_no_episodes
}

internal data class SeriesPlaybackQueue(val detail: SeriesDetail, val items: List<CardItem>, val index: Int)

internal data class PlaybackCommentsState(
    val videoId: String? = null,
    val items: List<ShortComment> = emptyList(),
    val cursor: Long = 0,
    val total: Long = 0,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal class PlaybackDataViewModel(
    private val api: ContentGateway,
    initialItems: List<CardItem>,
    initialIndex: Int,
) : ViewModel() {
    var items = initialItems
    var index = initialIndex
    var seriesDetail: SeriesDetail? = null
        private set
    private val mutableComments = MutableStateFlow(PlaybackCommentsState())
    val comments = mutableComments.asStateFlow()
    private var commentJob: Job? = null
    suspend fun resumePosition(video: ShortVideo): Long =
        maxOf(api.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs)

    suspend fun resolveLive(room: LiveRoom) = api.resolveLive(room)

    suspend fun loadSeriesQueue(seriesId: String, episodeId: String?) {
        val queue = readSeriesQueue(seriesId, episodeId)
        setQueue(queue.items, queue.index, queue.detail)
    }

    suspend fun readSeriesQueue(seriesId: String, episodeId: String? = null): SeriesPlaybackQueue {
        val series = api.seriesDetail(seriesId)
        val episodes = series.episodes.sortedBy { it.number }
        val queue = episodes.filter { it.playable }.mapNotNull { cardForVideo(it.video) }
        if (queue.isEmpty()) throw SeriesPlaybackUnavailable(series.playbackUnavailableMessage())
        val targetId = episodeId ?: chooseSeriesStart(
            episodes, api.localProgress(queue.map { it.id }),
        )?.episode?.video?.id
        val selectedIndex = queue.indexOfFirst { it.id == targetId }
        check(selectedIndex >= 0) { "该分集暂不可播放" }
        return SeriesPlaybackQueue(series, queue, selectedIndex)
    }

    suspend fun recommendationPreview(series: SeriesSummary): CardItem? =
        api.recommendationPreview(series.id)?.let { url ->
            CardItem("${series.id}:preview", series.title, "", series.coverUrl, url, series = series)
        }

    fun setQueue(queue: List<CardItem>, selectedIndex: Int, detail: SeriesDetail?) {
        seriesDetail = detail
        items = queue
        index = selectedIndex
    }

    suspend fun resolveEpisode(video: ShortVideo): List<String> =
        video.seriesId?.let { api.episodePlayback(it, video.id) } ?: video.playUrls

    fun supportsEpisodeSocial(video: ShortVideo): Boolean = api.supportsEpisodeSocial(video)

    fun openComments(videoId: String) {
        closeComments()
        mutableComments.value = PlaybackCommentsState(videoId = videoId, hasMore = true)
        loadComments()
    }

    fun loadComments() {
        val current = mutableComments.value
        val videoId = current.videoId ?: return
        if (current.loading || !current.hasMore) return
        mutableComments.value = current.copy(loading = true, failed = false)
        commentJob = viewModelScope.launch {
            try {
                val next = api.comments(videoId, current.cursor)
                ensureActive()
                val merged = appendUniqueFeedItems(current.items, next.comments, ShortComment::id)
                mutableComments.value = current.copy(
                    items = merged,
                    cursor = next.cursor,
                    hasMore = next.hasMore && next.cursor > current.cursor && merged.size > current.items.size,
                    total = maxOf(current.total, next.total),
                    failed = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                mutableComments.value = current.copy(failed = true)
            }
        }
    }

    fun closeComments() {
        commentJob?.cancel()
        commentJob = null
        mutableComments.value = PlaybackCommentsState()
    }
    suspend fun danmaku(videoId: String, durationMs: Long) = api.danmaku(videoId, durationMs)
    suspend fun saveProgress(video: ShortVideo, positionMs: Long, durationMs: Long) =
        api.saveLocalProgress(video, positionMs, durationMs)
}
