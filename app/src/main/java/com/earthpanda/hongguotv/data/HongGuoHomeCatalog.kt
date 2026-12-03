package com.earthpanda.hongguotv.data

import android.util.LruCache
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal class HongGuoHomeCatalog(
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build(),
    private val site: HttpUrl = "https://hongguoduanju.com/".toHttpUrl(),
) {
    private data class CategoryKey(val type: SeriesType, val page: Int)
    private data class CachedPage(val page: SeriesPage, val loadedAtNs: Long)

    private val categoryCache = LruCache<CategoryKey, CachedPage>(24)

    /** Recommendation takes a 1-based page. Lists take 0 initially and the returned cursor thereafter. */
    suspend fun recommendations(page: Int): SeriesPage = coroutineScope {
        require(page >= 1)
        val pages = SeriesType.entries.map { type -> async { categoryPage(type, page) } }.awaitAll()
        val rows = buildList {
            for (index in 0 until pages.maxOf { it.series.size }) {
                pages.forEach { batch -> batch.series.getOrNull(index)?.let(::add) }
            }
        }.distinctBy(SeriesSummary::id)
        SeriesPage(rows, page.toLong(), rows.isNotEmpty() && pages.any { it.hasMore })
    }

    suspend fun series(type: SeriesType, cursor: Long = 0): SeriesPage =
        categoryPage(type, requestPage(cursor))

    suspend fun ranking(cursor: Long = 0, board: RankingBoard = RankingBoard.HOT): SeriesPage {
        val page = requestPage(cursor)
        val data = loadPage("rank/${board.path}", page)
        val content = data["rank_${board.path}/page"].objectValue()?.get("content").objectValue()
            ?: throw IOException("红果榜单暂不可用")
        return readPage(content, "rankList", page) { row ->
            val rank = row.int("rank")?.takeIf { it > 0 } ?: return@readPage null
            summary(row.text("seriesId"), row.text("title"), row.text("cover"), row.int("episodeCount"), rank)
                ?.copy(heat = row.text("heatText").trim().takeIf(String::isNotEmpty))
        }
    }

    private suspend fun categoryPage(type: SeriesType, page: Int): SeriesPage {
        val key = CategoryKey(type, page)
        categoryCache.get(key)?.let { cached ->
            if (System.nanoTime() - cached.loadedAtNs < CATEGORY_CACHE_LIFETIME_NS) return cached.page
        }
        val path = when (type) {
            SeriesType.SHORT -> "real-drama"
            SeriesType.COMIC -> "comic-drama"
            SeriesType.AI -> "ai-drama"
        }
        val data = loadPage("category/$path", page)
        val content = data["category_$"].objectValue() ?: throw IOException("红果分类暂不可用")
        val result = readPage(content, "recommendList", page) { row ->
            summary(row.text("series_id"), row.text("series_name"), row.text("series_cover"), row.int("episode_cnt"))
        }
        categoryCache.put(key, CachedPage(result, System.nanoTime()))
        return result
    }

    private fun requestPage(cursor: Long): Int {
        require(cursor in 0 until Int.MAX_VALUE.toLong())
        return (cursor + 1).toInt()
    }

    private fun readPage(
        content: JsonObject,
        listKey: String,
        page: Int,
        mapRow: (JsonObject) -> SeriesSummary?,
    ): SeriesPage {
        if (content.text("isSuccess") != "true") throw IOException("红果剧单暂不可用")
        val sourceRows = content[listKey] as? JsonArray ?: throw IOException("红果剧单数据结构已变化")
        val pagination = content["pagination"].objectValue() ?: throw IOException("红果分页数据缺失")
        val currentPage = pagination.int("pageNum") ?: throw IOException("红果页码无效")
        val totalPages = pagination.int("totalPages") ?: throw IOException("红果总页数无效")
        if (currentPage != page || totalPages < 0) throw IOException("红果分页数据无效")
        val rows = sourceRows.mapNotNull { it.objectValue()?.let(mapRow) }.distinctBy(SeriesSummary::id)
        if (sourceRows.isNotEmpty() && rows.isEmpty()) throw IOException("红果剧卡数据结构已变化")
        return SeriesPage(rows, page.toLong(), rows.isNotEmpty() && currentPage < totalPages)
    }

    private fun summary(id: String, title: String, cover: String, count: Int?, rank: Int? = null): SeriesSummary? {
        if (!SERIES_ID.matches(id) || title.isBlank()) return null
        val coverUrl = cover.takeIf(String::isNotBlank)?.let(site::resolve)
        return SeriesSummary(
            id = id,
            title = title.trim(),
            coverUrl = coverUrl?.takeIf { it.isHttps }?.toString(),
            episodeCount = count?.coerceAtLeast(0) ?: 0,
            rank = rank,
        )
    }

    private suspend fun loadPage(path: String, page: Int): JsonObject {
        val url = requireNotNull(site.resolve(path)).newBuilder().addQueryParameter("page", page.toString()).build()
        return routerData(readPageHtml(url))
    }

    suspend fun detailPage(seriesId: String): JsonObject {
        require(SERIES_ID.matches(seriesId))
        val url = requireNotNull(site.resolve("detail")).newBuilder().addQueryParameter("series_id", seriesId).build()
        return routerData(readPageHtml(url))["detail_page"].objectValue()?.get("seriesDetail").objectValue()
            ?: throw IOException("红果剧集详情暂不可用")
    }

    suspend fun publicFirstEpisode(seriesId: String): String? {
        require(SERIES_ID.matches(seriesId))
        val html = readPageHtml(requireNotNull(site.resolve("player/$seriesId")))
        return JSON_LD.findAll(html).mapNotNull { match ->
            val video = runCatching { Json.parseToJsonElement(match.groupValues[1]).objectValue() }.getOrNull()
                ?: return@mapNotNull null
            if (video.text("@type") != "VideoObject") return@mapNotNull null
            video.text("contentUrl").takeIf { it.startsWith("https://") }
        }.firstOrNull()
    }

    private suspend fun readPageHtml(url: HttpUrl): String {
        val request = Request.Builder().url(url).header("Accept", "text/html").build()
        return client.newCall(request).readHtml()
    }

    private fun routerData(html: String): JsonObject {
        val payload = ROUTER_DATA.find(html)?.groupValues?.get(1) ?: throw IOException("红果网页数据暂不可用")
        val root = try {
            Json.parseToJsonElement(payload).objectValue()
        } catch (error: IllegalArgumentException) {
            throw IOException("红果网页数据格式已变化", error)
        }
        return root?.get("loaderData").objectValue() ?: throw IOException("红果剧单数据暂不可用")
    }

    private suspend fun Call.readHtml(): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw IOException("红果官网请求失败 HTTP ${it.code}")
                        it.body?.string() ?: throw IOException("红果官网返回空响应")
                    }
                })
            }
        })
    }

    private fun JsonElement?.objectValue() = this as? JsonObject
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private companion object {
        const val CATEGORY_CACHE_LIFETIME_NS = 60_000_000_000L
        val SERIES_ID = Regex("[0-9]{1,30}")
        val JSON_LD = Regex("""<script\b[^>]*\btype=["']application/ld\+json["'][^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
        // The page serializes router data on one line before the rest of the script.
        val ROUTER_DATA = Regex("""\b_ROUTER_DATA\s*=\s*(\{[^\r\n]*\})[ \t]*;[ \t]*\r?$""", RegexOption.MULTILINE)
    }
}
