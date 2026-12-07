package com.earthpanda.hongguotv.data

import android.util.LruCache
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.model.ShortVideo
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class HongGuoContentGateway(
    private val catalog: HongGuoHomeCatalog,
    private val demo: DemoContentGateway,
    private val progress: PlaybackProgressStore,
    private val episodeService: SeriesEpisodeService?,
    private val appApi: HongGuoAppApi,
    private val resolver: EpisodeSourceResolver,
) : ContentGateway by demo {
    private data class SearchResults(val query: String, val local: List<SeriesSummary>?)
    private data class CachedDetail(val detail: SeriesDetail, val expiresAt: Long)

    private val loaded = linkedMapOf<String, SeriesSummary>()
    private val searchResults = LruCache<String, SearchResults>(8)
    private val details = LruCache<String, CachedDetail>(50)

    override suspend fun recommendations(page: Int) = remember(catalog.recommendations(page))

    override suspend fun series(type: SeriesType, cursor: Long) = remember(catalog.series(type, cursor))

    override suspend fun ranking(cursor: Long, board: RankingBoard) = remember(catalog.ranking(cursor, board))

    override fun knownSeriesType(seriesId: String): SeriesType? =
        synchronized(loaded) { loaded[seriesId]?.type } ?: catalog.knownSeriesType(seriesId)

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage {
        val term = keyword.trim()
        if (term.isEmpty()) return SearchPage(emptyList(), 0, false, "", "")
        val id = if (cursor == 0L) UUID.randomUUID().toString() else searchId
        if (cursor < 0 || cursor >= Int.MAX_VALUE.toLong()) throw IOException("搜索页码无效")
        val cached = if (cursor == 0L) synchronized(loaded) {
            loaded.values.filter { it.title.contains(term, ignoreCase = true) }
        } else emptyList()
        val session = if (cursor == 0L) {
            val primary = try { catalog.primarySearchSuggestions(term) } catch (problem: IOException) {
                android.util.Log.w("CatalogSource", "list=search source=edwin-suggestions error=${problem.javaClass.simpleName}")
                null
            }
            if (primary != null) {
                val results = (primary.filter { it.title.contains(term, ignoreCase = true) } + cached)
                    .distinctBy(SeriesSummary::id)
                    .map { if (it.type == null) it.copy(type = knownSeriesType(it.id)) else it }
                SearchResults(term, results)
            } else SearchResults(term, null)
        } else searchResults.get(id)?.takeIf { it.query == term }
            ?: throw IOException("搜索结果已过期，请重新搜索")
        searchResults.put(id, session)
        session.local?.let { matches ->
            val start = cursor.coerceAtMost(matches.size.toLong()).toInt()
            val end = (start + 40).coerceAtMost(matches.size)
            val rows = matches.subList(start, end)
            remember(SeriesPage(rows, end.toLong(), end < matches.size))
            return SearchPage(rows, end.toLong(), end < matches.size, id, "")
        }
        val page = try { catalog.searchFallback(term, (cursor + 1).toInt()) } catch (problem: IOException) {
            if (cursor != 0L || cached.isEmpty()) throw problem
            SeriesPage(emptyList(), 1, false)
        }
        val matches = (page.series + cached).distinctBy(SeriesSummary::id)
            .map { if (it.type == null) it.copy(type = knownSeriesType(it.id)) else it }
        remember(SeriesPage(matches, page.cursor, page.hasMore))
        return SearchPage(matches, page.cursor, page.hasMore, id, "")
    }

    override suspend fun seriesDetail(seriesId: String): SeriesDetail {
        if (seriesId.startsWith("demo-")) return demo.seriesDetail(seriesId)
        details.get(seriesId)?.let {
            if (System.nanoTime() < it.expiresAt) {
                val detail = it.detail
                return if (detail.summary.type == null) {
                    detail.copy(summary = detail.summary.copy(type = knownSeriesType(seriesId)))
                } else detail
            }
        }
        val (row, appEpisodeIds, serviceDirectory) = coroutineScope {
            val website = async {
                try {
                    catalog.detailPage(seriesId).takeIf { it.text("series_id") == seriesId }
                } catch (_: IOException) {
                    null
                }
            }
            // 参考项目的完整分集目录：匿名注册设备 + 签名请求 App 接口。
            val appDirectory = async {
                try {
                    withContext(Dispatchers.IO) { appApi.directory(seriesId, 0) }
                } catch (_: Exception) {
                    null
                }
            }
            val directory = async {
                try {
                    episodeService?.directory(seriesId)
                } catch (_: IOException) {
                    null
                }
            }
            Triple(website.await(), appDirectory.await(), directory.await())
        }
        val known = synchronized(loaded) { loaded[seriesId] }
        val title = row?.text("series_name")?.takeIf(String::isNotBlank)
            ?: serviceDirectory?.title
            ?: known?.title
            ?: throw IOException("红果剧集详情暂不可用")
        val listedCount = (row?.get("episode_cnt") as? JsonPrimitive)?.intOrNull ?: known?.episodeCount ?: 0
        val series = SeriesSummary(
            id = seriesId,
            title = title,
            coverUrl = row?.text("series_cover")?.toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString() ?: serviceDirectory?.cover ?: known?.coverUrl,
            episodeCount = maxOf(
                listedCount,
                appEpisodeIds?.size ?: 0,
                serviceDirectory?.episodes?.lastOrNull()?.number ?: 0,
            ),
            type = knownSeriesType(seriesId),
        )
        val episodes = when {
            // App 目录返回的是真实分集 ID，播放时再据此取播放模型。
            !appEpisodeIds.isNullOrEmpty() -> appEpisodeIds.mapIndexed { index, id ->
                SeriesEpisode(
                    number = index + 1,
                    video = ShortVideo(
                        id = "$seriesId:full:$id",
                        description = "$title 第 ${index + 1} 集",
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
                    playable = true,
                )
            }
            serviceDirectory != null -> serviceDirectory.episodes.map { episode ->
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
            else -> emptyList()
        }
        return SeriesDetail(
            summary = series,
            synopsis = row?.text("series_intro")?.takeIf(String::isNotBlank) ?: serviceDirectory?.description.orEmpty(),
            episodes = episodes,
            tags = (row?.get("tags") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) },
            recordNumber = row?.text("record_number").orEmpty(),
            seasonGroupId = (row?.get("season_info") as? JsonObject)?.text("series_group_id").orEmpty(),
            episodeDirectoryUnavailable = episodes.isEmpty() && (listedCount > 0 || row == null),
        ).also { detail ->
            if (!detail.episodeDirectoryUnavailable) {
                details.put(seriesId, CachedDetail(detail, System.nanoTime() + DIRECTORY_TTL_NS))
            }
        }
    }

    override suspend fun relatedSeries(detail: SeriesDetail): List<SeriesSummary> =
        catalog.relatedSeasons(detail.summary, detail.seasonGroupId)

    override suspend fun nextSeason(detail: SeriesDetail): SeriesSummary? =
        catalog.nextSeason(detail.summary, detail.seasonGroupId)

    override suspend fun seriesAuthorWorks(detail: SeriesDetail): List<SeriesSummary> =
        if (detail.summary.id.startsWith("demo-")) demo.seriesAuthorWorks(detail) else emptyList()

    override fun supportsEpisodeSocial(video: ShortVideo): Boolean = video.id.startsWith("demo-")

    override suspend fun comments(videoId: String, cursor: Long) =
        if (videoId.startsWith("demo-")) demo.comments(videoId, cursor) else CommentPage(emptyList(), cursor, false, 0)

    override suspend fun danmaku(videoId: String, durationMs: Long) =
        if (videoId.startsWith("demo-")) demo.danmaku(videoId, durationMs) else emptyList()

    override suspend fun episodePlayback(seriesId: String, episodeId: String): List<String> =
        episodePlaybackSource(seriesId, episodeId)?.urls.orEmpty()

    override val preferredEpisodeSourceId get() = resolver.preferredSourceId

    override suspend fun episodePlaybackSource(
        seriesId: String, episodeId: String, previousSource: ResolvedEpisodeSource?,
        prefetch: Boolean,
    ): ResolvedEpisodeSource? {
        if (seriesId.startsWith("demo-")) return demo.episodePlaybackSource(seriesId, episodeId, previousSource, prefetch)
        val detail = details.get(seriesId)?.detail ?: seriesDetail(seriesId)
        val episode = detail.episodes.firstOrNull { it.playable && it.video.id == episodeId } ?: return null
        val rawId = episodeId.substringAfterLast(':')
        return resolver.resolve(EpisodeRef(seriesId, rawId, episode.number), previousSource, prefetch)
    }

    override suspend fun saveLocalProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        val seriesId = video.seriesId
        if (seriesId == null || seriesId.startsWith("demo-")) {
            demo.saveLocalProgress(video, positionMs, durationMs)
            return
        }
        val detail = details.get(seriesId)?.detail
        val episode = detail?.episodes?.firstOrNull { it.video.id == video.id }
        val history = if (detail != null && episode != null) HistorySeries(detail.summary, episode.number) else null
        progress.save(video, positionMs, durationMs, history)
    }

    private fun remember(page: SeriesPage): SeriesPage {
        synchronized(loaded) {
            page.series.forEach { series ->
                val previous = loaded[series.id]
                if (previous == null || previous.type == null && series.type != null) {
                    loaded[series.id] = series.copy(rank = null)
                }
            }
        }
        return page
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private companion object {
        const val DIRECTORY_TTL_NS = 30_000_000_000L
    }
}
