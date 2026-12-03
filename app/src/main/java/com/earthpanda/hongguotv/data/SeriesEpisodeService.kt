package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.BuildConfig
import com.earthpanda.hongguotv.safeUpstream
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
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

    /** 主备取流入参：返回可表达多地址、空源与授权拒绝的单集结果。 */
    suspend fun resolvePlayback(episodeId: String): EpisodeSourceResult {
        if (!EPISODE_ID.matches(episodeId)) return EpisodeSourceResult.Unavailable
        val (status, body) = try {
            execute(url("api", "episodes", episodeId, "play"))
        } catch (_: IOException) {
            return EpisodeSourceResult.Unavailable
        }
        return when (status) {
            200 -> parsePlaybackBody(body, episodeId)
            401, 403 -> EpisodeSourceResult.Denied(status)
            else -> EpisodeSourceResult.Unavailable
        }
    }

    private suspend fun parsePlaybackBody(body: String, episodeId: String): EpisodeSourceResult {
        val payload = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return EpisodeSourceResult.Unavailable
        val primary = payload.mediaUrlOrNull()
        val backups = (payload["backupUrls"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
            ?.mapNotNull(::resolveMediaUrl)
            .orEmpty()
        val urls = (listOfNotNull(primary) + backups).distinct()
        if (urls.isNotEmpty()) return EpisodeSourceResult.Available(urls)
        // 没有直接地址时，最多跟进一次同源的备用解析入口。
        val fallback = payload.text("fallbackPath").ifBlank { payload.text("fallback_api") }
        val fbUrl = fallbackUrl(fallback, episodeId) ?: return EpisodeSourceResult.Unavailable
        val (status, fbBody) = try { execute(fbUrl) } catch (_: IOException) {
            return EpisodeSourceResult.Unavailable
        }
        if (status != 200) return EpisodeSourceResult.Unavailable
        val fbPayload = runCatching { Json.parseToJsonElement(fbBody) as? JsonObject }.getOrNull()
            ?: return EpisodeSourceResult.Unavailable
        val fbUrls = listOfNotNull(fbPayload.mediaUrlOrNull()).distinct()
        return if (fbUrls.isNotEmpty()) EpisodeSourceResult.Available(fbUrls)
        else EpisodeSourceResult.Unavailable
    }

    /** 发起一次请求并保留 HTTP 状态与正文，供上层按状态决定回退。可随协程取消。 */
    private suspend fun execute(url: HttpUrl): Pair<Int, String> = suspendCancellableCoroutine { cont ->
        val call = client.newCall(
            Request.Builder().url(url).header("Accept", "application/json").build(),
        )
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                cont.resumeWith(runCatching {
                    response.use { it.code to (it.body?.string().orEmpty()) }
                })
            }
        })
    }

    private fun resolveMediaUrl(value: String): String? {
        val media = baseUrl.resolve(value) ?: return null
        if (!safeUpstream(media)) return null
        return media.newBuilder().fragment(null).build().toString()
    }

    private fun fallbackUrl(value: String, episodeId: String): HttpUrl? {
        if (value.isBlank()) return null
        val resolved = baseUrl.resolve(value) ?: return null
        val sameOrigin = resolved.scheme == baseUrl.scheme &&
            resolved.host == baseUrl.host && resolved.port == baseUrl.port
        val expected = listOf("api", "episodes", episodeId, "playback-options")
        val validPath = resolved.pathSegments.size >= expected.size &&
            resolved.pathSegments.takeLast(expected.size) == expected
        return resolved.takeIf {
            sameOrigin && validPath &&
                it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
        }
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
        val contentType = text("contentType")
        if (contentType.isNotBlank() && !contentType.startsWith("video/")) return null
        return resolveMediaUrl(value)
    }

    companion object {
        private val EPISODE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        private val configuredUrl = BuildConfig.EPISODE_SERVICE_URL.toHttpUrlOrNull()?.takeIf(::validate)

        fun from(url: String): SeriesEpisodeService? =
            url.toHttpUrlOrNull()?.takeIf(::validate)?.let(::SeriesEpisodeService)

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

        private fun validate(url: HttpUrl): Boolean =
            (safeUpstream(url) || BuildConfig.DEBUG && url.scheme == "http" && url.host == "127.0.0.1") &&
                url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
    }
}
