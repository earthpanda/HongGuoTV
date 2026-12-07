package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class AppSearchSource(private val api: HongGuoAppApi) {
    private data class Cursor(val offset: Int, val searchId: String, val passback: String)
    private val lock = Mutex()
    private val cursors = LinkedHashMap<String, MutableMap<Int, Cursor>>(16, 0.75f, true)

    suspend fun search(query: String, page: Int): SeriesPage = lock.withLock {
        if (query.isBlank() || query.length > 80) throw IOException("搜索关键词无效")
        val state = cursors.getOrPut(query) { mutableMapOf() }
        if (page == 1) state.clear()
        if (cursors.size > 16) cursors.remove(cursors.keys.first())
        val cursor = if (page == 1) Cursor(0, "", "") else state[page] ?: throw IOException("备用搜索分页已过期")
        val params = mapOf("bookshelf_search_plan" to "4", "use_correct" to "true", "user_is_login" to "0",
            "query" to query, "count" to "20", "offset" to cursor.offset.toString(), "tab_type" to "11",
            "search_id" to cursor.searchId, "passback" to cursor.passback)
        val root = api.catalogRequest("/reading/bookapi/search/tab/v", params)
        val tabs = root.optJSONObject("data")?.optJSONArray("search_tabs") ?: root.optJSONArray("search_tabs")
            ?: throw IOException("搜索响应缺少分类")
        val tab = (0 until tabs.length()).mapNotNull(tabs::optJSONObject).firstOrNull { it.optInt("tab_type") == 11 }
            ?: throw IOException("搜索响应缺少剧集")
        val videos = mutableListOf<JSONObject>()
        fun collect(value: Any?, depth: Int) {
            if (depth > 6) return
            when (value) {
                is JSONArray -> (0 until value.length()).forEach { collect(value.opt(it), depth + 1) }
                is JSONObject -> {
                    val id = value.optString("series_id_str").ifBlank { value.optString("series_id") }
                    if (ID.matches(id)) videos.add(value)
                    for (key in listOf("video_data", "cell_data", "data", "items")) collect(value.opt(key), depth + 1)
                    val lynx = value.optString("lynx_data").takeIf { it.startsWith("{") || it.startsWith("[") }
                    if (lynx != null) try { collect(org.json.JSONTokener(lynx).nextValue(), depth + 1) } catch (_: JSONException) { }
                }
            }
        }
        collect(tab.optJSONArray("data"), 0)
        val rows = videos.mapNotNull { row ->
            val id = row.optString("series_id_str").ifBlank { row.optString("series_id") }
            val title = row.optString("series_title").ifBlank { row.optString("title").ifBlank { row.optString("series_name") } }
            val count = row.optInt("episode_cnt")
            if (title.isBlank() || count <= 0 || row.optBoolean("disable_play")) return@mapNotNull null
            SeriesSummary(id, title, appCoverUrl(row.optString("series_cover").ifBlank { row.optString("cover") }), count)
        }.distinctBy(SeriesSummary::id)
        val offset = tab.optInt("next_offset", -1)
        val more = tab.optBoolean("has_more") && offset > cursor.offset && rows.isNotEmpty()
        if (more) state[page + 1] = Cursor(offset, tab.optString("search_id"), tab.optString("passback"))
        SeriesPage(rows, page.toLong(), more)
    }

    private companion object { val ID = Regex("[0-9]{1,30}") }
}
