package com.earthpanda.hongguotv.contract

import com.earthpanda.hongguotv.model.CollectionPage
import com.earthpanda.hongguotv.model.CommentPage
import com.earthpanda.hongguotv.model.DanmakuMessage
import com.earthpanda.hongguotv.model.LivePlayback
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SearchPage
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.UserProfile
import com.earthpanda.hongguotv.model.VideoPage

/** UI-facing data contract. Reads do not mutate account data; writes require an explicit call. */
interface ContentGateway {
    fun hasSession(): Boolean
    suspend fun recommendations(page: Int): SeriesPage
    suspend fun series(cursor: Long = 0): SeriesPage
    suspend fun search(keyword: String, cursor: Long = 0, searchId: String = "", backtrace: String = ""): SearchPage
    suspend fun seriesDetail(seriesId: String): SeriesDetail
    suspend fun episodePlayback(seriesId: String, episodeId: String): List<String>
    suspend fun selfProfile(): UserProfile
    suspend fun authorProfile(authorSecUid: String): UserProfile
    suspend fun authorVideos(authorSecUid: String, cursor: Long = 0): VideoPage
    suspend fun authorLikedVideos(authorSecUid: String, cursor: Long = 0): VideoPage =
        throw UnsupportedOperationException("喜欢列表暂不可用")
    suspend fun selfLikedVideos(accountSecUid: String, cursor: Long = 0): VideoPage =
        authorLikedVideos(accountSecUid, cursor)
    suspend fun authorCollections(authorSecUid: String, cursor: Long = 0): CollectionPage
    suspend fun collectionVideos(collectionId: String, cursor: Long = 0): VideoPage
    suspend fun favorites(cursor: Long = 0): VideoPage
    suspend fun history(cursor: Long = 0): VideoPage
    suspend fun comments(videoId: String, cursor: Long = 0): CommentPage
    suspend fun danmaku(videoId: String, durationMs: Long): List<DanmakuMessage>
    suspend fun resolveLive(room: LiveRoom): LivePlayback
    suspend fun localProgress(videoId: String): PlaybackProgress?
    suspend fun localProgress(videoIds: Collection<String>): Map<String, PlaybackProgress>
    suspend fun saveLocalProgress(video: ShortVideo, positionMs: Long, durationMs: Long)
}

internal class SessionExpiredException : Exception("登录已失效")
internal class FeedRequestTimeoutException : Exception("列表请求超时，请稍后重试")
