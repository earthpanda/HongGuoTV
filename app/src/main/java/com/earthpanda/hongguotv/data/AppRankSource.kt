package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** App rank-list endpoint, independent of website parsing and the JavaScript runtime. */
internal class AppRankSource(private val api: HongGuoAppApi) {
    private data class Cursor(val cellId: String, val offset: Int, val session: String, val version: String, val count: Int)
    private val locks = RankingBoard.entries.associateWith { Mutex() }
    private val cursors = RankingBoard.entries.associateWith { mutableMapOf<Int, Cursor>() }

    suspend fun ranking(board: RankingBoard, page: Int): SeriesPage = locks.getValue(board).withLock {
        val state = cursors.getValue(board)
        if (page == 1) state.clear()
        val group = when (board) {
            RankingBoard.HOT -> "all"; RankingBoard.REAL -> "human"
            RankingBoard.COMIC -> "comic_series_rank"; RankingBoard.AI -> "ai_playlet"
        }
        val sub = when (board) {
            RankingBoard.HOT -> "ranklist_hot_play_sc"; RankingBoard.REAL -> "human_hot_play"
            RankingBoard.COMIC -> "comic_series_hot_play"; RankingBoard.AI -> "ai_playlet_hot_play"
        }
        val common = mapOf("scene" to "10", "from" to "video_ranklist", "bookstore_tab_type" to "26",
            "selected_items" to group, "sub_selected_items" to sub,
            "panel_selected_items" to "", "background_selected_items" to "")
        val prior = if (page == 1) Cursor("", 0, "", "", 0) else state[page]
            ?: throw IOException("备用榜单分页已过期")
        val data: JSONObject
        val cell: JSONObject
        if (page == 1) {
            val root = api.catalogRequest("/reading/bookapi/plan/v", common)
            val entries = root.optJSONArray("data") ?: throw IOException("榜单响应缺少数据")
            cell = (0 until entries.length()).mapNotNull(entries::optJSONObject)
                .firstOrNull { it.optString("cell_id_str").isNotBlank() && it.optJSONArray("cell_data") != null }
                ?: throw IOException("榜单响应缺少列表")
            val outer = cell.optJSONObject("cell_selector")?.optJSONObject("outer_row")?.optJSONArray("items")
                ?: throw IOException("榜单响应缺少分类")
            val selected = (0 until outer.length()).mapNotNull(outer::optJSONObject).firstOrNull { it.optBoolean("is_selected") }
                ?: throw IOException("榜单分类未选中")
            val subs = selected.optJSONObject("sub_cell_selector")?.optJSONObject("outer_row")?.optJSONArray("items")
                ?: throw IOException("榜单类型缺失")
            val selectedSub = (0 until subs.length()).mapNotNull(subs::optJSONObject).firstOrNull { it.optBoolean("is_selected") }
            if (selected.optString("selector_item_id") != group || selectedSub?.optString("selector_item_id") != sub) {
                throw IOException("榜单类型不匹配")
            }
            data = JSONObject()
        } else {
            val params = common + mapOf("tab_type" to "26", "cell_id" to prior.cellId, "offset" to prior.offset.toString(),
                "session_id" to prior.session, "rank_version" to prior.version, "limit" to "40", "change_type" to "1")
            data = api.catalogRequest("/reading/bookapi/bookmall/cell/change/v", params).optJSONObject("data")
                ?: throw IOException("榜单响应缺少数据")
            cell = data.optJSONObject("cell_view") ?: throw IOException("榜单响应缺少列表")
        }
        val videos = mutableListOf<JSONObject>()
        fun collect(node: JSONObject) {
            node.optJSONArray("video_data")?.let { rows -> (0 until rows.length()).mapNotNull(rows::optJSONObject).forEach(videos::add) }
            node.optJSONArray("cell_data")?.let { rows -> (0 until rows.length()).mapNotNull(rows::optJSONObject).forEach(::collect) }
        }
        collect(cell)
        val seen = mutableSetOf<String>()
        val rows = videos.mapNotNull { row ->
            val id = row.optString("series_id_str").ifBlank { row.optString("series_id") }
            val title = row.optString("title")
            if (!ID.matches(id) || title.isBlank() || row.optBoolean("disable_play") || !seen.add(id)) return@mapNotNull null
            SeriesSummary(id, title, appCoverUrl(row.optString("cover")), row.optInt("episode_cnt").coerceAtLeast(0),
                type = board.type)
        }.mapIndexed { index, item -> item.copy(rank = prior.count + index + 1) }
        if (rows.isEmpty()) throw IOException("榜单响应没有可播放剧集")
        val offset = data.optInt("next_offset", cell.optInt("next_offset", -1))
        val more = data.optBoolean("has_more", true) && cell.optBoolean("has_more", true) && offset > prior.offset
        if (more) state[page + 1] = Cursor(cell.optString("cell_id_str").ifBlank { prior.cellId }, offset,
            data.optString("session_id").ifBlank { cell.optString("session_id") },
            data.optString("rank_version").ifBlank { cell.optString("rank_version") }, prior.count + rows.size)
        SeriesPage(rows, page.toLong(), more)
    }

    private companion object { val ID = Regex("[0-9]{1,30}") }
}
