package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class AppCatalogSource(private val api: HongGuoAppApi) {
    private data class Cursor(val offset: Int, val session: String)
    private val locks = SeriesType.entries.associateWith { Mutex() }
    private val cursors = SeriesType.entries.associateWith { mutableMapOf<Int, Cursor>() }

    suspend fun category(type: SeriesType, page: Int): SeriesPage = locks.getValue(type).withLock {
        val state = cursors.getValue(type)
        if (page == 1) state.clear()
        val cursor = if (page == 1) Cursor(0, "") else state[page] ?: throw IOException("备用剧单分页已过期")
        val genre = when (type) {
            SeriesType.SHORT -> "short_play"
            SeriesType.COMIC -> "comic_series"
            SeriesType.AI -> "ai_series"
        }
        var failure: IOException? = null
        for (host in HOSTS) {
            try {
                val data = api.catalogPage(genre, cursor.offset, cursor.session, host)
                val items = data.optJSONArray("video_data") ?: throw IOException("分类响应缺少列表")
                val rows = (0 until items.length()).mapNotNull { index ->
                    val row = items.optJSONObject(index) ?: return@mapNotNull null
                    val id = row.optString("series_id_str").ifBlank { row.optString("series_id") }
                    val title = row.optString("series_title").ifBlank { row.optString("series_name").ifBlank { row.optString("title") } }
                    if (!ID.matches(id) || title.isBlank() || row.optBoolean("disable_play")) return@mapNotNull null
                    val rawCover = row.optString("series_cover").ifBlank { row.optString("cover") }
                    val cover = appCoverUrl(rawCover)
                    SeriesSummary(id, title, cover, row.optInt("episode_cnt").coerceAtLeast(0), type = type)
                }.distinctBy(SeriesSummary::id)
                if (items.length() > 0 && rows.isEmpty()) throw IOException("分类响应缺少有效剧集")
                val next = data.optInt("next_offset", -1)
                val more = data.optBoolean("has_more") && rows.isNotEmpty() && next > cursor.offset
                if (more) state[page + 1] = Cursor(next, data.optString("session_id"))
                return@withLock SeriesPage(rows, page.toLong(), more)
            } catch (error: HongGuoAppApi.PlaybackHttpException) {
                if (error.status in setOf(401, 403, 429)) throw error
                failure = error
            } catch (error: IOException) {
                failure = error
            }
        }
        throw IOException("备用分类暂不可用", failure)
    }

    private companion object {
        val ID = Regex("[0-9]{1,30}")
        val HOSTS = listOf("api5-normal-sinfonlinea.fqnovel.com", "api5-normal-sinfonlineb.fqnovel.com")
    }
}

internal fun appCoverUrl(raw: String): String? {
    val url = raw.toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return null
    if (url.host.endsWith(".fqnovelpic.com")) {
        val hash = url.encodedPath.substringAfter("/novel-pic/", "").substringBefore('~')
        if (hash.matches(Regex("[0-9a-f]{16,64}"))) {
            return "https://p3-novel.byteimg.com/novel-pic/$hash~tplv-shrink:640:0.image"
        }
    }
    return url.toString()
}
