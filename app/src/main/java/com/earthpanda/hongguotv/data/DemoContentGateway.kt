package com.earthpanda.hongguotv.data

import android.content.Context
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.contract.SessionExpiredException
import com.earthpanda.hongguotv.model.CollectionPage
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.DanmakuMessage
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.UserProfile
import com.earthpanda.hongguotv.model.VideoPage

internal const val DEMO_MEDIA_URI = "demo://hongguotv/sample"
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
    private val episodes = listOf(
        "街角放映室", "小镇值班室", "深夜书店", "周末来信", "山间邮局",
    ).flatMapIndexed { seriesIndex, title ->
        (1..5).map { episode ->
            ShortVideo(
                id = "demo-${seriesIndex + 1}-$episode",
                description = "$title 第${episode}集",
                authorName = CREATOR_NAME,
                authorSecUid = CREATOR_ID,
                authorAvatarUrl = null,
                playUrls = listOf(DEMO_MEDIA_URI),
                coverUrl = "android.resource://com.earthpanda.hongguotv/drawable/demo_cover_${seriesIndex + 1}",
                videoWidth = 360,
                videoHeight = 640,
                durationMs = 24_000,
                likeCount = 0,
                commentCount = 1,
            )
        }
    }
    private val featured = episodes.sortedBy { it.id.substringAfterLast('-') }
    private val savedEpisodes = featured.take(3)

    override fun hasSession() = account.isOpen()

    override suspend fun recommendations(page: Int) =
        featured.page((page.toLong() - 1).coerceAtLeast(0) * PAGE_SIZE)

    override suspend fun series(cursor: Long) = episodes.page(cursor)

    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String): SearchPage {
        val results = episodes.filter { it.description.contains(keyword.trim(), ignoreCase = true) }.page(cursor)
        return SearchPage(results.videos, results.cursor, results.hasMore, "", "", fallbackAllowed = false)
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
        return progressStore.history().map { it.video }.page(cursor)
    }

    override suspend fun comments(videoId: String, cursor: Long): CommentPage {
        val sample = ShortComment("sample-comment", "这是本地演示评论。", "演示用户", null, 0, 0, "")
        return CommentPage(if (cursor == 0L) listOf(sample) else emptyList(), 1L, false, 1)
    }

    override suspend fun danmaku(videoId: String, durationMs: Long) =
        listOf(DanmakuMessage("sample-danmaku", "本地样片", 2_000))

    override suspend fun resolveLive(room: LiveRoom): Nothing = error("演示内容没有直播")

    override suspend fun localProgress(videoId: String) = progressStore.load(listOf(videoId))[videoId]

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
}
