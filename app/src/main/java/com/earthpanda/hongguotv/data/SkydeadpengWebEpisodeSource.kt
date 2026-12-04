package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.safeUpstream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal class SkydeadpengWebEpisodeSource(private val catalog: HongGuoHomeCatalog) : EpisodeSource {
    override val id = "skydeadpeng-web"
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
        val number = episode.number ?: return EpisodeSourceResult.Unavailable
        if (number < 1 || !ID.matches(episode.seriesId) || !ID.matches(episode.episodeId)) {
            return EpisodeSourceResult.Unavailable
        }
        return try {
            resolvePublicEpisode(episode.seriesId, number)
        } catch (error: HongGuoWebHttpException) {
            EpisodeSourceResult.Failed("http_${error.status}")
        } catch (_: SocketTimeoutException) {
            EpisodeSourceResult.Failed("timeout")
        } catch (_: IOException) {
            EpisodeSourceResult.Failed("web_io")
        } catch (_: IllegalArgumentException) {
            EpisodeSourceResult.Failed("invalid_json")
        }
    }

    private suspend fun resolvePublicEpisode(seriesId: String, number: Int): EpisodeSourceResult {
        val detail = catalog.detailPage(seriesId)
        val publicCount = detail.value("accessible_episode_cnt")?.intOrNull ?: 0
        if (!detail.matchesId("series_id", seriesId) || number > publicCount) return EpisodeSourceResult.Unavailable
        val token = detail.episodeAt(number)?.takeIf(WEB_ID::matches) ?: return EpisodeSourceResult.Unavailable

        val playerUrl = SITE.newBuilder().addPathSegments("player/$seriesId/$token").build()
        val pageRequest = Request.Builder().url(playerUrl).header("Accept", "text/html").build()
        val loaders = catalog.routerData(client.newCall(pageRequest).readBody())
        val page = loaders["player_(series_id)/(vid)/page"] as? JsonObject
            ?: return EpisodeSourceResult.Unavailable
        val pageDetail = page["seriesDetail"] as? JsonObject
        if (page.value("isSuccess") != JsonPrimitive(true) ||
            !page.matchesId("series_id", seriesId) || !page.matchesId("vid", token) ||
            pageDetail?.matchesId("series_id", seriesId) != true || pageDetail.episodeAt(number) != token
        ) return EpisodeSourceResult.Unavailable

        val permissions = page["req"] as? JsonObject ?: return EpisodeSourceResult.Unavailable
        if (permissions.value("pcLoginRequired") == JsonPrimitive(true) ||
            permissions.value("pcAuthenticatedPlayback") == JsonPrimitive(true)
        ) return EpisodeSourceResult.Denied(403)
        if (permissions.value("pcLoginRequired") != JsonPrimitive(false) ||
            permissions.value("pcAuthenticatedPlayback") != JsonPrimitive(false) ||
            permissions.value("encryptedBrowserAllowed") != JsonPrimitive(false) ||
            page.value("protectedPlayback") != JsonPrimitive(true)
        ) return EpisodeSourceResult.Unavailable
        val seo = page["publicVideoSeo"] as? JsonObject
        if (seo?.matchesId("seriesId", seriesId) != true || !seo.matchesId("itemId", token) ||
            seo.value("available") != JsonPrimitive(true)
        ) return EpisodeSourceResult.Unavailable

        val request = Request.Builder().url(FALLBACK_URL)
            .header("Accept", "application/json")
            .header("Origin", "https://hongguoduanju.com")
            .header("Referer", playerUrl.toString())
            .post(JsonObject(mapOf("item_id" to JsonPrimitive(token))).toString().toRequestBody(JSON))
            .build()
        val response = try {
            client.newCall(request).readBody()
        } catch (error: HongGuoWebHttpException) {
            if (error.status == 401 || error.status == 403) return EpisodeSourceResult.Denied(error.status)
            throw error
        }
        val model = Json.parseToJsonElement(response) as? JsonObject
            ?: return EpisodeSourceResult.Failed("invalid_json")
        val status = (model["base_resp"] as? JsonObject)?.value("StatusCode")
        if (status?.isString != false || status.intOrNull != 0) {
            return EpisodeSourceResult.Failed("guest_rejected")
        }
        if (NON_PUBLIC_FLAGS.any { it in model && model.value(it) != JsonPrimitive(false) }) {
            return EpisodeSourceResult.Failed("non_public_media")
        }
        if (("item_id" in model && !model.matchesId("item_id", token)) ||
            ("series_id" in model && !model.matchesId("series_id", seriesId))
        ) return EpisodeSourceResult.Failed("unexpected_episode")
        val expiresAtSeconds = model.value("url_expire")?.longOrNull ?: 0
        if (expiresAtSeconds <= System.currentTimeMillis() / 1000) return EpisodeSourceResult.Failed("expired_url")
        val url = model.value("main_url")?.content?.toHttpUrlOrNull()?.takeIf { url ->
            safeUpstream(url) && MEDIA_DOMAINS.any { url.host == it || url.host.endsWith(".$it") }
        } ?: return EpisodeSourceResult.Failed("no_urls")
        return EpisodeSourceResult.Available(listOf(url.toString()))
    }

    private fun JsonObject.value(key: String) = this[key] as? JsonPrimitive
    private fun JsonObject.matchesId(key: String, id: String) = value(key)?.content == id
    private fun JsonObject.episodeAt(number: Int) =
        ((this["vid_list"] as? JsonArray)?.getOrNull(number - 1) as? JsonPrimitive)?.content

    private companion object {
        val SITE = "https://hongguoduanju.com/".toHttpUrl()
        val FALLBACK_URL = SITE.newBuilder().addPathSegments("api/video/protected/fallback-play-info").build()
        val JSON = "application/json; charset=utf-8".toMediaType()
        val ID = Regex("[0-9]{1,30}")
        val WEB_ID = Regex("(?:[0-9]{1,30}|v1_[A-Za-z0-9_-]{16,200})")
        val NON_PUBLIC_FLAGS = setOf("is_trial_video", "is_preview", "encrypt", "encrypted", "login_required")
        val MEDIA_DOMAINS = setOf("qznovelvod.com", "fqnovelvod.com", "douyinvod.com")
    }
}
