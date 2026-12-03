package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.model.ShortVideo
import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class HongGuoContentGateway(
    private val catalog: HongGuoHomeCatalog,
    private val demo: DemoContentGateway,
    private val progressStore: PlaybackProgressStore,
) : ContentGateway by demo {
    private val loaded = linkedMapOf<String, SeriesSummary>()
    private val details = mutableMapOf<String, SeriesDetail>()

    override suspend fun recommendations(page: Int) = remember(catalog.recommendations(page))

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
        val row = catalog.detailPage(seriesId)
        val title = row.text("series_name")
        if (row.text("series_id") != seriesId || title.isBlank()) throw IOException("红果剧集详情暂不可用")
        val series = SeriesSummary(
            id = seriesId,
            title = title,
            coverUrl = row.text("series_cover").toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString(),
            episodeCount = ((row["episode_cnt"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
        )
        val visibleIds = (row["vid_list"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull }
        val episodes = visibleIds.mapIndexedNotNull { index, vid ->
            if (vid.isNullOrBlank()) return@mapIndexedNotNull null
            SeriesEpisode(
                number = index + 1,
                video = ShortVideo(
                    id = "$seriesId:$vid",
                    description = "$title 第${index + 1}集",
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
                playable = index == 0,
            )
        }
        return SeriesDetail(series, row.text("series_intro"), episodes).also { detail ->
            synchronized(details) {
                if (details.size >= 50 && seriesId !in details) details.remove(details.keys.first())
                details[seriesId] = detail
            }
        }
    }

    override suspend fun episodePlayback(seriesId: String, episodeId: String): List<String> {
        if (seriesId.startsWith("demo-")) return demo.episodePlayback(seriesId, episodeId)
        val detail = synchronized(details) { details[seriesId] } ?: seriesDetail(seriesId)
        val first = detail.episodes.firstOrNull() ?: return emptyList()
        if (first.video.id != episodeId || !first.playable) return emptyList()
        return listOfNotNull(catalog.publicFirstEpisode(seriesId))
    }

    override suspend fun saveLocalProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        if (video.seriesId?.startsWith("demo-") != false) {
            demo.saveLocalProgress(video, positionMs, durationMs)
            return
        }
        val detail = synchronized(details) { details[video.seriesId] }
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
}
