package com.earthpanda.hongguotv.data

import android.util.LruCache
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.data.xycvip.XycvipCatalogSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    private val scriptCatalog: XycvipCatalogSource? = null,
    private val appCatalog: AppCatalogSource? = null,
    private val appRank: AppRankSource? = null,
    private val appSearch: AppSearchSource? = null,
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build(),
    private val site: HttpUrl = "https://hongguoduanju.com/".toHttpUrl(),
) {
    private data class CategoryKey(val type: SeriesType, val page: Int)
    private data class CachedPage(val page: SeriesPage, val loadedAtNs: Long)

    private val categoryCache = LruCache<CategoryKey, CachedPage>(24)
    private val categoryLocks = SeriesType.entries.associateWith { Mutex() }
    private val fallback = CatalogFallback()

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
        val sources = mutableListOf(CatalogFallback.Source("edwin-website") { websiteRanking(board, it) })
        scriptCatalog?.let { source -> sources.add(CatalogFallback.Source("xycvip-app") { source.ranking(board, it) }) }
        appRank?.let { source -> sources.add(CatalogFallback.Source("app-ranking") { source.ranking(board, it) }) }
        return fallback.page("rank:${board.name}", page, sources)
    }

    private suspend fun websiteRanking(board: RankingBoard, page: Int): SeriesPage {
        val data = loadPage("rank/${board.path}", page)
        val content = data["rank_${board.path}/page"].objectValue()?.get("content").objectValue()
            ?: throw IOException("红果榜单暂不可用")
        return readPage(content, "rankList", page) { row ->
            val rank = row.int("rank")?.takeIf { it > 0 } ?: return@readPage null
            summary(row.text("seriesId"), row.text("title"), row.text("cover"), row.int("episodeCount"), rank)
                ?.copy(heat = row.text("heatText").trim().takeIf(String::isNotEmpty), type = board.type)
        }
    }

    private suspend fun categoryPage(type: SeriesType, page: Int): SeriesPage = categoryLocks.getValue(type).withLock {
        val key = CategoryKey(type, page)
        categoryCache.get(key)?.let { cached ->
            if (System.nanoTime() - cached.loadedAtNs < CATEGORY_CACHE_LIFETIME_NS) return cached.page
        }
        val sources = mutableListOf(CatalogFallback.Source("edwin-website") { websiteCategory(type, it) })
        scriptCatalog?.let { source -> sources.add(CatalogFallback.Source("xycvip-app") { source.category(type, it) }) }
        appCatalog?.let { source -> sources.add(CatalogFallback.Source("app-landpage") { source.category(type, it) }) }
        val result = fallback.page("category:${type.name}", page, sources)
        categoryCache.put(key, CachedPage(result, System.nanoTime()))
        result
    }

    private suspend fun websiteCategory(type: SeriesType, page: Int): SeriesPage {
        val path = when (type) {
            SeriesType.SHORT -> "real-drama"
            SeriesType.COMIC -> "comic-drama"
            SeriesType.AI -> "ai-drama"
        }
        val data = loadPage("category/$path", page)
        val content = data["category_$"].objectValue() ?: throw IOException("红果分类暂不可用")
        return readPage(content, "recommendList", page) { row ->
            summary(row.text("series_id"), row.text("series_name"), row.text("series_cover"), row.int("episode_cnt"))
                ?.copy(type = type)
        }
    }

    fun knownSeriesType(seriesId: String): SeriesType? =
        categoryCache.snapshot().entries.firstOrNull { (_, cached) ->
            cached.page.series.any { it.id == seriesId }
        }?.key?.type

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

    suspend fun searchSuggestions(query: String): List<SeriesSummary> =
        findSeries("incent_resource/suggestion", "suggest_list", query, "app_id" to "8662", "count" to "50")

    suspend fun primarySearchSuggestions(query: String): List<SeriesSummary> =
        findSeries("incent_resource/suggestion", "suggest_list", query, "app_id" to "8662", "count" to "50", strict = true)

    suspend fun searchFallback(query: String, page: Int): SeriesPage {
        val sources = mutableListOf(CatalogFallback.Source("edwin-search") { websiteSearch(query, it) })
        scriptCatalog?.let { source -> sources.add(CatalogFallback.Source("xycvip-search") { source.search(query, it) }) }
        appSearch?.let { source -> sources.add(CatalogFallback.Source("app-search") { source.search(query, it) }) }
        return fallback.page("search:$query", page, sources, emptyIsFailure = false)
    }

    private suspend fun websiteSearch(query: String, page: Int): SeriesPage {
        val url = requireNotNull(site.resolve("api/search/result")).newBuilder()
            .addQueryParameter("query", query).addQueryParameter("page", page.toString()).build()
        val request = Request.Builder().url(url).header("Accept", "application/json").header("Referer", site.toString())
            .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1")
            .header("Accept-Language", "zh-CN,zh;q=0.9").build()
        val data = try { Json.parseToJsonElement(client.newCall(request).readBody()).objectValue() }
            catch (error: IllegalArgumentException) { throw IOException("搜索返回格式无效", error) }
            ?: throw IOException("搜索返回格式无效")
        val items = data["searchList"] as? JsonArray ?: throw IOException("搜索返回缺少结果")
        val rows = items.mapNotNull { it.objectValue()?.get("video_data").objectValue() }.mapNotNull { row ->
            summary(row.text("series_id"), row.text("series_title"), row.text("series_cover"), row.int("episode_cnt"))
        }.distinctBy(SeriesSummary::id)
        if (items.isNotEmpty() && rows.isEmpty()) throw IOException("搜索返回缺少剧集")
        return SeriesPage(rows, page.toLong(), data.text("hasMore") == "true" && rows.isNotEmpty())
    }

    suspend fun nextSeason(series: SeriesSummary, groupId: String): SeriesSummary? {
        if (!SERIES_ID.matches(groupId) || groupId == "0") return null
        val baseTitle = series.title.replace(SEASON_SUFFIX, "").trim()
        if (baseTitle.isBlank()) return null
        val currentSeason = seasonNumber(series.title)
        val candidates = findSeries(
            "incent_resource/suggestion", "suggest_list", baseTitle, "app_id" to "8662", "count" to "50", strict = true,
        )
        if (candidates.none { it.id == series.id }) throw IOException("暂时无法确认剧集季数")
        for (candidate in candidates.filter {
            it.id != series.id && it.title.replace(SEASON_SUFFIX, "").trim() == baseTitle &&
                seasonNumber(it.title) > currentSeason
        }.distinctBy(SeriesSummary::id).sortedBy { seasonNumber(it.title) }) {
            val row = detailPage(candidate.id)
            if (row.text("series_id") != candidate.id) throw IOException("红果剧集详情暂不可用")
            if (row["season_info"].objectValue()?.text("series_group_id") == groupId) {
                if (seasonNumber(candidate.title) != currentSeason + 1) throw IOException("暂时无法确认下一季")
                return candidate.copy(type = series.type ?: knownSeriesType(candidate.id))
            }
        }
        return null
    }

    suspend fun relatedSeasons(series: SeriesSummary, groupId: String): List<SeriesSummary> = coroutineScope {
        if (!SERIES_ID.matches(groupId) || groupId == "0") return@coroutineScope emptyList()
        val baseTitle = series.title.replace(SEASON_SUFFIX, "").trim()
        if (baseTitle.isBlank()) return@coroutineScope emptyList()

        val results = async {
            findSeries("api/search/result", "searchList", baseTitle, "page" to "1")
        }
        val suggestions = async {
            searchSuggestions(baseTitle)
        }
        val candidates = (results.await() + suggestions.await()).distinctBy(SeriesSummary::id).filter {
            it.id != series.id && it.title.replace(SEASON_SUFFIX, "").trim() == baseTitle
        }
        val permits = Semaphore(4)
        candidates.map { candidate ->
            async {
                permits.withPermit {
                    try {
                        val row = detailPage(candidate.id)
                        val season = row["season_info"].objectValue()
                        if (row.text("series_id") == candidate.id && season?.text("series_group_id") == groupId) {
                            summary(row.text("series_id"), row.text("series_name"), row.text("series_cover"), row.int("episode_cnt"))
                        } else null
                    } catch (_: IOException) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull().sortedBy { seasonNumber(it.title) }
    }

    private suspend fun findSeries(
        path: String,
        listKey: String,
        query: String,
        vararg parameters: Pair<String, String>,
        strict: Boolean = false,
    ): List<SeriesSummary> {
        val url = requireNotNull(site.resolve(path)).newBuilder().apply {
            addQueryParameter("query", query)
            parameters.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("Referer", site.toString()).build()
        val data = try {
            Json.parseToJsonElement(client.newCall(request).readBody()).objectValue()
        } catch (error: IOException) {
            if (strict) throw error
            return emptyList()
        } catch (error: IllegalArgumentException) {
            if (strict) throw IOException("红果剧集搜索返回格式有误", error)
            return emptyList()
        }
        val rows = data?.get(listKey) as? JsonArray
        if (rows == null && strict) throw IOException("红果剧集搜索返回格式有误")
        return rows.orEmpty().mapNotNull { item ->
            val row = item.objectValue()?.get("video_data").objectValue() ?: return@mapNotNull null
            summary(row.text("series_id"), row.text("series_title"), row.text("series_cover"), row.int("episode_cnt"))
        }
    }

    private fun seasonNumber(title: String): Int {
        val number = SEASON_SUFFIX.find(title)?.groupValues?.get(1) ?: return 1
        number.toIntOrNull()?.let { return it }
        var total = 0
        var digit = 0
        for (character in number) {
            when (character) {
                '十', '百' -> {
                    total += digit.coerceAtLeast(1) * if (character == '十') 10 else 100
                    digit = 0
                }
                '两' -> digit = 2
                '〇' -> digit = 0
                else -> digit = "零一二三四五六七八九".indexOf(character)
            }
        }
        return total + digit
    }

    private suspend fun readPageHtml(url: HttpUrl): String {
        val request = Request.Builder().url(url).header("Accept", "text/html").build()
        return client.newCall(request).readBody()
    }

    internal fun routerData(html: String): JsonObject {
        val payload = ROUTER_DATA.find(html)?.groupValues?.get(1) ?: throw IOException("红果网页数据暂不可用")
        val root = try {
            Json.parseToJsonElement(payload).objectValue()
        } catch (error: IllegalArgumentException) {
            throw IOException("红果网页数据格式已变化", error)
        }
        return root?.get("loaderData").objectValue() ?: throw IOException("红果剧单数据暂不可用")
    }

    private fun JsonElement?.objectValue() = this as? JsonObject
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private companion object {
        const val CATEGORY_CACHE_LIFETIME_NS = 60_000_000_000L
        val SERIES_ID = Regex("[0-9]{1,30}")
        val SEASON_SUFFIX = Regex("""[\s:：·\-]*第?([0-9零〇一二两三四五六七八九十百]+)[季部]\s*(?:[（(]?完结篇[）)]?)?$""")
        // The page serializes router data on one line before the rest of the script.
        val ROUTER_DATA = Regex("""\b_ROUTER_DATA\s*=\s*(\{[^\r\n]*\})[ \t]*;[ \t]*\r?$""", RegexOption.MULTILINE)
    }
}

internal suspend fun Call.readBody(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            continuation.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw HongGuoWebHttpException(it.code)
                    it.body?.string() ?: throw IOException("红果内容服务返回空响应")
                }
            })
        }
    })
}

internal class HongGuoWebHttpException(val status: Int) : IOException("红果内容请求失败 HTTP $status")
