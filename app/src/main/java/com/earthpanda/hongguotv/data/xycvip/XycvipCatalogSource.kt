package com.earthpanda.hongguotv.data.xycvip

import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.SeriesType
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** xycvip's catalogue uses the same numeric red-fruit IDs as the existing playback chain. */
internal class XycvipCatalogSource(private val runtime: XycvipEpisodeSource) {
    suspend fun category(type: SeriesType, page: Int): SeriesPage {
        val genre = when (type) {
            SeriesType.SHORT -> "short_play"
            SeriesType.COMIC -> "comic_series"
            SeriesType.AI -> "ai_series"
        }
        return page("catalogPage", JSONArray().put(page).put(genre), page, type)
    }

    suspend fun ranking(board: RankingBoard, page: Int): SeriesPage {
        val id = when (board) {
            RankingBoard.HOT -> "hongguo-app:all:ranklist_hot_play_sc"
            RankingBoard.REAL -> "hongguo-app:human:human_hot_play"
            RankingBoard.COMIC -> "hongguo-app:comic_series_rank:comic_series_hot_play"
            RankingBoard.AI -> "hongguo-app:ai_playlet:ai_playlet_hot_play"
        }
        return page("rankingPage", JSONArray().put(id).put(page), page, board.type, ranked = true)
    }

    suspend fun search(query: String, page: Int): SeriesPage =
        page("search", JSONArray().put(page).put(query), page, null)

    private suspend fun page(method: String, args: JSONArray, page: Int, type: SeriesType?, ranked: Boolean = false): SeriesPage {
        val response = try {
            runtime.call(method, args)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw IOException("备用剧单暂不可用", error)
        } catch (error: LinkageError) {
            throw IOException("备用剧单运行环境不可用", error)
        }
        val result = response.optJSONObject("value") ?: throw IOException("备用剧单返回失败")
        val items = result.optJSONArray("items") ?: throw IOException("备用剧单格式无效")
        val rows = (0 until items.length()).mapNotNull { index ->
            val row = items.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optString("sourceId").ifBlank { row.optString("id").substringAfterLast(':') }
            val title = row.optString("title").ifBlank { row.optString("name") }
            if (!ID.matches(id) || title.isBlank()) return@mapNotNull null
            val cover = row.optString("cover").ifBlank { row.optString("coverUrl") }
                .toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString()
            val rank = row.optInt("rank").takeIf { ranked && it > 0 }
            if (ranked && rank == null) return@mapNotNull null
            SeriesSummary(id, title, cover, row.optInt("episodeCount").coerceAtLeast(0), rank,
                row.optString("heat").takeIf(String::isNotBlank), type)
        }.distinctBy(SeriesSummary::id)
        if (items.length() > 0 && rows.isEmpty()) throw IOException("备用剧单无有效剧集")
        return SeriesPage(rows, page.toLong(), result.optBoolean("hasMore") && rows.isNotEmpty())
    }

    private companion object { val ID = Regex("[0-9]{1,30}") }
}
