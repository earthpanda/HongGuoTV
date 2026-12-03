package com.earthpanda.hongguotv.data

import android.util.Log
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesPlaybackIssue
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.model.ShortVideo
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class HongGuoContentGateway(
    private val catalog: HongGuoHomeCatalog,
    private val demo: DemoContentGateway,
    private val progressStore: PlaybackProgressStore,
    private val episodeService: SeriesEpisodeService?,
) : ContentGateway by demo {
    private data class CachedDetail(val detail: SeriesDetail, val loadedAtNs: Long)

    private val loaded = linkedMapOf<String, SeriesSummary>()
    private val details = linkedMapOf<String, CachedDetail>()

    override suspend fun recommendations(page: Int) = remember(catalog.recommendations(page))

    override suspend fun recommendationPreview(seriesId: String) = catalog.recommendationPreview(seriesId)

    override suspend fun series(type: SeriesType, cursor: Long) = remember(catalog.series(type, cursor))

    override suspend fun ranking(cursor: Long, board: RankingBoard) = remember(catalog.ranking(cursor, board))

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage {
        val term = keyword.trim()
        val matches = synchronized(loaded) { loaded.values.filter { it.title.contains(term, ignoreCase = true) } }
        val start = cursor.coerceIn(0, matches.size.toLong()).toInt()
        val end = (start + 40).coerceAtMost(matches.size)
        return SearchPage(matches.subList(start, end), end.toLong(), end < matches.size, "", "")
    }

    override suspend fun seriesDetail(seriesId: String): SeriesDetail {
        if (seriesId.startsWith("demo-")) return demo.seriesDetail(seriesId)
        synchronized(details) { details[seriesId] }?.let {
            if (it.detail.episodes.isNotEmpty() && System.nanoTime() - it.loadedAtNs < DIRECTORY_TTL_NS) return it.detail
        }
        val (row, directory) = coroutineScope {
            val website = async {
                try {
                    catalog.detailPage(seriesId).takeIf { it.text("series_id") == seriesId }
                } catch (_: IOException) {
                    null
                }
            }
            val service = async {
                try {
                    episodeService?.directory(seriesId)
                } catch (error: IOException) {
                    Log.w(LOG_TAG, "directory failed type=${error.javaClass.simpleName}")
                    null
                }
            }
            website.await() to service.await()
        }
        val title = row?.text("series_name")?.takeIf(String::isNotBlank) ?: directory?.title
            ?: throw IOException("红果剧集详情暂不可用")
        val count = ((row?.get("episode_cnt") as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
        val fullEpisodes = directory?.episodes.orEmpty().takeIf { it.size >= count }.orEmpty()
        Log.i(
            LOG_TAG,
            "detail sourceConfigured=${episodeService != null} declared=$count " +
                "directory=${directory?.episodes?.size ?: 0} playable=${fullEpisodes.count { it.playable }}",
        )
        val series = SeriesSummary(
            id = seriesId,
            title = title,
            coverUrl = row?.text("series_cover")?.toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString() ?: directory?.cover,
            episodeCount = maxOf(count, fullEpisodes.size),
        )
        val episodes = fullEpisodes.map { episode ->
            SeriesEpisode(
                number = episode.number,
                video = ShortVideo(
                    id = "$seriesId:full:${episode.id}",
                    description = "$title ${episode.title.ifBlank { "第 ${episode.number} 集" }}",
                    authorName = "",
                    authorSecUid = "",
                    authorAvatarUrl = null,
                    playUrls = emptyList(),
                    coverUrl = series.coverUrl,
                    durationMs = 0,
                    likeCount = 0,
                    commentCount = 0,
                    seriesId = seriesId,
                ),
                playable = episode.playable,
            )
        }
        return SeriesDetail(
            summary = series,
            synopsis = row?.text("series_intro")?.takeIf(String::isNotBlank) ?: directory?.description.orEmpty(),
            episodes = episodes,
            playbackIssue = when {
                count == 0 || fullEpisodes.isNotEmpty() -> null
                episodeService == null -> SeriesPlaybackIssue.SOURCE_NOT_CONFIGURED
                else -> SeriesPlaybackIssue.DIRECTORY_UNAVAILABLE
            },
        ).also { detail ->
            synchronized(details) {
                if (details.size >= 50 && seriesId !in details) details.remove(details.keys.first())
                details[seriesId] = CachedDetail(detail, System.nanoTime())
            }
        }
    }

    override fun supportsEpisodeSocial(video: ShortVideo): Boolean = video.id.startsWith("demo-")

    override suspend fun comments(videoId: String, cursor: Long) =
        if (videoId.startsWith("demo-")) demo.comments(videoId, cursor) else CommentPage(emptyList(), cursor, false, 0)

    override suspend fun danmaku(videoId: String, durationMs: Long) =
        if (videoId.startsWith("demo-")) demo.danmaku(videoId, durationMs) else emptyList()

    override suspend fun episodePlayback(seriesId: String, episodeId: String): List<String> {
        if (seriesId.startsWith("demo-")) return demo.episodePlayback(seriesId, episodeId)
        val detail = synchronized(details) { details[seriesId]?.detail } ?: seriesDetail(seriesId)
        val episode = detail.episodes.firstOrNull { it.playable && it.video.id == episodeId } ?: return emptyList()
        val service = episodeService ?: return emptyList()
        return try {
            val url = service.mediaUrl(episodeId.substringAfterLast(':'))
            Log.i(LOG_TAG, "media resolved episode=${episode.number}")
            listOf(url)
        } catch (error: IOException) {
            Log.w(LOG_TAG, "media failed episode=${episode.number} type=${error.javaClass.simpleName}")
            throw error
        }
    }

    override suspend fun saveLocalProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        if (video.seriesId?.startsWith("demo-") != false) {
            demo.saveLocalProgress(video, positionMs, durationMs)
            return
        }
        val detail = synchronized(details) { details[video.seriesId]?.detail }
        val historySeries = detail?.let { series ->
            series.episodes.firstOrNull { it.video.id == video.id }?.let { HistorySeries(series.summary, it.number) }
        }
        progressStore.save(video, positionMs, durationMs, historySeries)
    }

    private fun remember(page: SeriesPage): SeriesPage {
        synchronized(loaded) {
            page.series.forEach { series -> loaded.putIfAbsent(series.id, series.copy(rank = null)) }
        }
        return page
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private companion object {
        const val LOG_TAG = "SeriesContent"
        const val DIRECTORY_TTL_NS = 30_000_000_000L
    }
}
