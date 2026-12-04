package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.model.CollectionPage
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.DanmakuMessage
import com.earthpanda.hongguotv.model.HistorySeries
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.UserProfile
import com.earthpanda.hongguotv.model.VideoPage

internal const val DEMO_MEDIA_URI = "demo://hongguotv/sample"
internal const val DEMO_COLOR_BARS_URI = "demo://hongguotv/color-bars"
private const val PAGE_SIZE = 10
private const val CREATOR_ID = "demo-studio"
private const val CREATOR_NAME = "样片工作室"

internal class DemoContentGateway(
    private val progressStore: PlaybackProgressStore,
) : ContentGateway {
    private val catalog = listOf(
        "街角放映室" to "一间老放映室重新开门，街坊们陆续带来珍藏多年的胶片。",
        "小镇值班室" to "新来的值班员开始记下小镇夜里发生的故事。",
        "深夜书店" to "关门前的最后一位客人，总能从书架上找到一封来信。",
        "周末来信" to "一封寄错地址的信，让两个陌生人的周末有了交集。",
        "山间邮局" to "邮递员沿着山路送信，也把错过的消息带回村里。",
    ).mapIndexed { index, (title, synopsis) ->
        val number = index + 1
        val series = SeriesSummary(
            id = "demo-$number",
            title = title,
            coverUrl = "android.resource://com.earthpanda.hongguotv/drawable/demo_cover_$number",
            episodeCount = if (number == 1) 25 else 5,
        )
        val episodes = (1..series.episodeCount).map { episode ->
            SeriesEpisode(
                number = episode,
                video = ShortVideo(
                    id = "${series.id}-$episode",
                    description = "$title 第${episode}集",
                    authorName = CREATOR_NAME,
                    authorSecUid = CREATOR_ID,
                    authorAvatarUrl = null,
                    playUrls = emptyList(),
                    coverUrl = series.coverUrl,
                    videoWidth = 360,
                    videoHeight = 640,
                    durationMs = 24_000,
                    likeCount = 0,
                    commentCount = 1,
                    seriesId = series.id,
                ),
            )
        }
        SeriesDetail(series, synopsis, episodes)
    }
    private val summaries = catalog.map { it.summary }
    private val shelves = mapOf(
        SeriesType.SHORT to listOf(summaries[0], summaries[1]),
        SeriesType.COMIC to listOf(summaries[2], summaries[3]),
        SeriesType.AI to listOf(summaries[4]),
    )
    private val recommended = summaries.indices.flatMap { index ->
        shelves.values.mapNotNull { it.getOrNull(index) }
    }.distinctBy(SeriesSummary::id)
    private val ranked = listOf(summaries[1], summaries[0], summaries[4], summaries[2], summaries[3])
    private val bySeriesId = catalog.associateBy { it.summary.id }
    private val episodes = catalog.flatMap { detail -> detail.episodes.map(SeriesEpisode::video) }
    private val episodeSeries = buildMap {
        catalog.forEach { detail ->
            detail.episodes.forEach { episode ->
                put(episode.video.id, HistorySeries(detail.summary, episode.number))
            }
        }
    }

    fun historySeries(videoId: String): HistorySeries? = episodeSeries[videoId]

    override suspend fun recommendations(page: Int) =
        recommended.seriesPage((page.toLong() - 1).coerceAtLeast(0) * PAGE_SIZE)

    override suspend fun series(type: SeriesType, cursor: Long) = shelves.getValue(type).seriesPage(cursor)

    override suspend fun ranking(cursor: Long, board: RankingBoard) =
        (board.type?.let { shelves.getValue(it) } ?: ranked)
            .mapIndexed { index, summary -> summary.copy(rank = index + 1) }
            .seriesPage(cursor)

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage {
        val results = summaries.filter { it.title.contains(keyword.trim(), ignoreCase = true) }.seriesPage(cursor)
        return SearchPage(results.series, results.cursor, results.hasMore, "", "", fallbackAllowed = false)
    }

    override suspend fun seriesDetail(seriesId: String): SeriesDetail =
        bySeriesId[seriesId] ?: error("找不到这部剧")

    override suspend fun seriesAuthorWorks(detail: SeriesDetail): List<SeriesSummary> {
        val authorId = detail.episodes.firstOrNull()?.video?.authorSecUid
        if (authorId.isNullOrBlank()) return emptyList()
        return catalog.filter {
            it.summary.id != detail.summary.id && it.episodes.firstOrNull()?.video?.authorSecUid == authorId
        }.map(SeriesDetail::summary)
    }

    override suspend fun episodePlayback(seriesId: String, episodeId: String): List<String> {
        check(episodeSeries[episodeId]?.summary?.id == seriesId) { "找不到这个分集" }
        return listOf(if (seriesId == "demo-2") DEMO_COLOR_BARS_URI else DEMO_MEDIA_URI)
    }

    override suspend fun authorProfile(authorSecUid: String) =
        profile(CREATOR_NAME, CREATOR_ID, "红果 TV 本地样片").copy(awemeCount = episodes.size.toLong())

    override suspend fun authorVideos(authorSecUid: String, cursor: Long) = episodes.page(cursor)
    override suspend fun authorCollections(authorSecUid: String, cursor: Long) =
        CollectionPage(emptyList(), cursor, false)
    override suspend fun collectionVideos(collectionId: String, cursor: Long) = emptyList<ShortVideo>().page(cursor)

    override suspend fun comments(videoId: String, cursor: Long): CommentPage {
        val sample = ShortComment("sample-comment", "这是本地演示评论。", "演示用户", null, 0, 0, "")
        return CommentPage(if (cursor == 0L) listOf(sample) else emptyList(), 1L, false, 1)
    }

    override suspend fun danmaku(videoId: String, durationMs: Long) =
        listOf(DanmakuMessage("sample-danmaku", "本地样片", 2_000))

    override suspend fun resolveLive(room: LiveRoom): Nothing = error("演示内容没有直播")

    override suspend fun localProgress(videoId: String) = progressStore.load(listOf(videoId))[videoId]

    override suspend fun localProgress(videoIds: Collection<String>) = progressStore.load(videoIds)

    override suspend fun saveLocalProgress(video: ShortVideo, positionMs: Long, durationMs: Long) {
        progressStore.save(video, positionMs, durationMs, historySeries(video.id))
    }

    private fun profile(name: String, id: String, summary: String) =
        UserProfile(name, id, id, null, 0, 0, 0, 0, summary, uid = id)

    private fun List<ShortVideo>.page(cursor: Long): VideoPage {
        val start = cursor.coerceIn(0, size.toLong()).toInt()
        val end = (start + PAGE_SIZE).coerceAtMost(size)
        return VideoPage(subList(start, end), end.toLong(), end < size)
    }

    private fun List<SeriesSummary>.seriesPage(cursor: Long): SeriesPage {
        val start = cursor.coerceIn(0, size.toLong()).toInt()
        val end = (start + PAGE_SIZE).coerceAtMost(size)
        return SeriesPage(subList(start, end), end.toLong(), end < size)
    }
}
