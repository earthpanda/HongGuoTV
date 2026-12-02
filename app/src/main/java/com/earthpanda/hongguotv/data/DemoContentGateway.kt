package com.earthpanda.hongguotv.data

import android.content.Context
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.contract.SessionExpiredException
import com.earthpanda.hongguotv.model.CollectionPage
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.DanmakuMessage
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.UserProfile
import com.earthpanda.hongguotv.model.VideoPage

internal const val DEMO_MEDIA_URI = "demo://hongguotv/sample"
internal const val DEMO_COLOR_BARS_URI = "demo://hongguotv/color-bars"
private const val PAGE_SIZE = 10
private const val CREATOR_ID = "demo-studio"
private const val CREATOR_NAME = "样片工作室"

internal class DemoAccount(context: Context) {
    private val preferences = context.getSharedPreferences("demo_account", Context.MODE_PRIVATE)

    fun isOpen() = preferences.getBoolean("opened", false)

    fun openPreview() {
        preferences.edit().putBoolean("opened", true).apply()
    }

    fun signOut() {
        preferences.edit().remove("opened").apply()
    }
}

internal class DemoContentGateway(
    private val account: DemoAccount,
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
    private val bySeriesId = catalog.associateBy { it.summary.id }
    private val episodes = catalog.flatMap { detail -> detail.episodes.map(SeriesEpisode::video) }
    private val byEpisodeId = episodes.associateBy(ShortVideo::id)
    private val featured = episodes.sortedBy { it.id.substringAfterLast('-') }
    private val savedEpisodes = featured.take(3)

    override fun hasSession() = account.isOpen()

    override suspend fun recommendations(page: Int) =
        summaries.seriesPage((page.toLong() - 1).coerceAtLeast(0) * PAGE_SIZE)

    override suspend fun series(cursor: Long) = summaries.seriesPage(cursor)

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage {
        val results = summaries.filter { it.title.contains(keyword.trim(), ignoreCase = true) }.seriesPage(cursor)
        return SearchPage(results.series, results.cursor, results.hasMore, "", "", fallbackAllowed = false)
    }

    override suspend fun seriesDetail(seriesId: String): SeriesDetail =
        bySeriesId[seriesId] ?: error("找不到这部剧")

    override suspend fun episodePlayback(seriesId: String, episodeId: String): List<String> {
        check(byEpisodeId[episodeId]?.seriesId == seriesId) { "找不到这个分集" }
        return listOf(if (seriesId == "demo-2") DEMO_COLOR_BARS_URI else DEMO_MEDIA_URI)
    }

    override suspend fun selfProfile(): UserProfile {
        requirePreview()
        return profile("演示用户", "demo-user", "此设备上的样片观看记录")
    }

    override suspend fun authorProfile(authorSecUid: String) =
        profile(CREATOR_NAME, CREATOR_ID, "红果 TV 本地样片").copy(awemeCount = episodes.size.toLong())

    override suspend fun authorVideos(authorSecUid: String, cursor: Long) = episodes.page(cursor)
    override suspend fun authorCollections(authorSecUid: String, cursor: Long) =
        CollectionPage(emptyList(), cursor, false)
    override suspend fun collectionVideos(collectionId: String, cursor: Long) = emptyList<ShortVideo>().page(cursor)

    override suspend fun favorites(cursor: Long): VideoPage {
        requirePreview()
        return savedEpisodes.page(cursor)
    }

    override suspend fun history(cursor: Long): VideoPage {
        requirePreview()
        return progressStore.history().map { byEpisodeId[it.video.id] ?: it.video }.page(cursor)
    }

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
        progressStore.save(video, positionMs, durationMs)
    }

    private fun requirePreview() {
        if (!hasSession()) throw SessionExpiredException()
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
