package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.BuildConfig
import com.earthpanda.hongguotv.safeUpstream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Client for the configured content service API v1. */
internal class SeriesEpisodeService private constructor(private val baseUrl: HttpUrl) {
    data class Episode(
        val id: String,
        val number: Int,
        val title: String,
        val playable: Boolean,
        val mediaUrl: String? = null,
    )
    data class Directory(val title: String, val description: String, val cover: String?, val episodes: List<Episode>)

    private val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).followRedirects(false).build()

    suspend fun directory(seriesId: String): Directory {
        val payload = read("api", "series", seriesId)
        val title = payload.text("title")
        if (payload.text("id") != seriesId || title.isBlank()) throw IOException("剧集目录与当前剧集不匹配")
        val entries = payload["episodes"] as? JsonArray ?: throw IOException("缺少分集目录")
        val episodes = entries.map { value ->
            val episode = value as? JsonObject ?: throw IOException("分集格式无效")
            val id = episode.text("id")
            val number = (episode["number"] as? JsonPrimitive)?.intOrNull
            if (!EPISODE_ID.matches(id) || number == null || number <= 0) throw IOException("分集编号无效")
            val flag = episode["playable"]
            val playable = if (flag == null) true else (flag as? JsonPrimitive)?.booleanOrNull
                ?: throw IOException("分集播放状态无效")
            Episode(
                id = id,
                number = number,
                title = episode.text("title"),
                playable = playable,
                mediaUrl = episode.mediaUrlOrNull(),
            )
        }.sortedBy(Episode::number)
        if (episodes.map(Episode::id).toSet().size != episodes.size ||
            episodes.map(Episode::number).toSet().size != episodes.size
        ) throw IOException("分集目录存在重复分集")
        return Directory(title, payload.text("description"), payload.text("cover").toHttpUrlOrNull()
            ?.takeIf(::safeUpstream)?.toString(), episodes)
    }

    suspend fun mediaUrl(episodeId: String): String {
        require(EPISODE_ID.matches(episodeId))
        val payload = read("api", "episodes", episodeId, "play")
        val media = payload.mediaUrlOrNull()
            ?: throw IOException("分集播放地址无效")
        return media
    }

    private suspend fun read(vararg segments: String): JsonObject {
        val request = Request.Builder().url(url(*segments)).header("Accept", "application/json").build()
        return try {
            Json.parseToJsonElement(client.newCall(request).readBody()) as? JsonObject
                ?: throw IOException("内容服务响应格式无效")
        } catch (error: IllegalArgumentException) {
            throw IOException("内容服务响应格式无效", error)
        }
    }

    private fun url(vararg segments: String): HttpUrl = baseUrl.newBuilder().apply {
        segments.forEach(::addPathSegment)
    }.build()

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /**
     * The authorized source may return a relative path or an already signed CDN URL.
     * Keep URL validation in this boundary so the player only receives HTTPS media
     * addresses and never follows a URL supplied through an untrusted field.
     */
    private fun JsonObject.mediaUrlOrNull(): String? {
        val value = sequenceOf("url", "streamUrl", "playbackUrl", "path")
            .map { text(it) }
            .firstOrNull(String::isNotBlank)
            ?: return null
        val media = baseUrl.resolve(value) ?: return null
        if (!safeUpstream(media)) return null
        val contentType = text("contentType")
        if (contentType.isNotBlank() && !contentType.startsWith("video/")) return null
        return media.newBuilder().fragment(null).build().toString()
    }

    companion object {
        private val EPISODE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        private val configuredUrl = BuildConfig.EPISODE_SERVICE_URL.toHttpUrlOrNull()?.takeIf {
            (safeUpstream(it) || BuildConfig.DEBUG && it.scheme == "http" && it.host == "127.0.0.1") &&
                it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        }

        fun configured(): SeriesEpisodeService? = configuredUrl?.let(::SeriesEpisodeService)

        fun acceptsDebugMedia(url: HttpUrl): Boolean =
            BuildConfig.DEBUG && configuredUrl?.let { base ->
                base.scheme == "http" && base.host == "127.0.0.1" &&
                    url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
                    url.username.isEmpty() && url.password.isEmpty() &&
                    url.pathSegments.dropLast(4) == base.pathSegments.dropLastWhile(String::isEmpty) &&
                    url.pathSegments.takeLast(4).let {
                        it.size == 4 && it[0] == "api" && it[1] == "episodes" && EPISODE_ID.matches(it[2]) && it[3] == "stream"
                    }
            } == true
    }
}
