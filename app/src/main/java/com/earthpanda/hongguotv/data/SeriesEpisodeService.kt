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

/** Client for the reference project's content service API v1. */
internal class SeriesEpisodeService private constructor(private val baseUrl: HttpUrl) {
    data class Episode(val id: String, val number: Int, val title: String, val playable: Boolean)
    data class Directory(val title: String, val description: String, val cover: String?, val episodes: List<Episode>)

    private val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).followRedirects(false).build()

    suspend fun directory(seriesId: String): Directory {
        val payload = read("api", "series", seriesId)
        val title = payload.text("title")
        if (payload.text("id") != seriesId || title.isBlank()) throw IOException("剧集目录与当前剧集不匹配")
        val episodes = (payload["episodes"] as? JsonArray)?.map { value ->
            val episode = value as? JsonObject ?: throw IOException("分集格式无效")
            val id = episode.text("id")
            val number = (episode["number"] as? JsonPrimitive)?.intOrNull
            if (!EPISODE_ID.matches(id) || number == null || number <= 0) throw IOException("分集编号无效")
            val flag = episode["playable"]
            val playable = if (flag == null) true else (flag as? JsonPrimitive)?.booleanOrNull
                ?: throw IOException("分集播放状态无效")
            Episode(id, number, episode.text("title"), playable)
        }?.sortedBy(Episode::number).orEmpty()
        if (episodes.isEmpty() || episodes.map(Episode::id).toSet().size != episodes.size ||
            episodes.withIndex().any { (index, episode) -> episode.number != index + 1 }
        ) throw IOException("分集目录缺集或重复")
        return Directory(title, payload.text("description"), payload.text("cover").toHttpUrlOrNull()
            ?.takeIf(::safeUpstream)?.toString(), episodes)
    }

    suspend fun mediaUrl(episodeId: String): String {
        require(EPISODE_ID.matches(episodeId))
        val payload = read("api", "episodes", episodeId, "play")
        val expected = url("api", "episodes", episodeId, "stream")
        val path = payload.text("path")
        val media = baseUrl.resolve(path)
        if (payload.text("contentType") != "video/mp4" || media == null ||
            media.newBuilder().query(null).fragment(null).build() != expected
        ) throw IOException("分集播放地址无效")
        return media.newBuilder().fragment(null).build().toString()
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

    companion object {
        private val EPISODE_ID = Regex("[0-9]{1,30}")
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
