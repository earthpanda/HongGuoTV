package com.earthpanda.hongguotv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.SeriesPlaybackRepository
import com.earthpanda.hongguotv.data.appendUniqueFeedItems
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.model.ShortVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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
    private val seriesPlayback: SeriesPlaybackRepository,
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
    suspend fun resumePosition(video: ShortVideo): Long = seriesPlayback.resumePosition(video)

    suspend fun resolveLive(room: LiveRoom) = api.resolveLive(room)

    suspend fun loadSeriesQueue(seriesId: String, episodeId: String?) {
        val queue = readSeriesQueue(seriesId, episodeId)
        setQueue(queue.items, queue.index, queue.detail)
    }

    suspend fun readSeriesQueue(seriesId: String, episodeId: String? = null): SeriesPlaybackQueue {
        val queue = seriesPlayback.loadQueue(seriesId, episodeId)
        val cards = queue.videos.map { checkNotNull(cardForVideo(it)) }
        return SeriesPlaybackQueue(queue.detail, cards, queue.selectedIndex)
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

    suspend fun resolveEpisode(video: ShortVideo): List<String> = seriesPlayback.resolveEpisode(video)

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
        seriesPlayback.saveProgress(video, positionMs, durationMs)
}
