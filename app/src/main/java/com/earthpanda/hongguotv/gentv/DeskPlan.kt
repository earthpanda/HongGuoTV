package com.earthpanda.hongguotv.gentv

import com.earthpanda.hongguotv.data.ContinueWatchingEntry
import com.earthpanda.hongguotv.model.SeriesSummary

/** What the GenTV desk should draw. Pure data so the choice of content can be tested without Android. */
internal sealed interface DeskArt {
    /** 4:5 lead poster, bottom-aligned so the host's title has a clear top. */
    data class Lead(val cover: String) : DeskArt
    /** 16:10 card that fans a few posters beside the 随心看 call to action. */
    data class Shuffle(val covers: List<String>) : DeskArt
    /** 16:10 cover-only card: sharp poster, blurred poster behind, baked label/title/heat. */
    data class Feature(val cover: String, val label: String, val title: String, val heat: String) : DeskArt
    /** 16:10 list thumbnail led by a large rank numeral. */
    data class Ranked(val cover: String, val rank: Int) : DeskArt
    /** 16:10 list thumbnail with a play mark and a baked progress bar. */
    data class Resume(val cover: String, val fraction: Float) : DeskArt
    /** 16:10 cover for hosts without media_grid: poster centred on its own blurred backdrop. */
    data class Poster(val cover: String, val rank: Int?) : DeskArt
    /** Full-screen blurred, darkened backdrop from the lead poster. */
    data class Backdrop(val cover: String) : DeskArt
    /** White glyph on transparent, for text cards when nothing else is ready. */
    data class Glyph(val kind: GlyphKind) : DeskArt
}

internal enum class GlyphKind { PLAY, HISTORY, FLAME }

internal data class DeskTile(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val art: DeskArt? = null,
    val progress: Float? = null,
    val actionId: String,
    val group: String? = null,
)

internal data class DeskLayout(
    val template: String,
    val title: String,
    val tiles: List<DeskTile>,
    val backdrop: DeskArt.Backdrop?,
    val personal: Boolean,
)

internal data class DeskInputs(
    val history: List<ContinueWatchingEntry>,
    val hot: List<SeriesSummary>,
    val real: List<SeriesSummary>,
    val comic: List<SeriesSummary>,
    val ai: List<SeriesSummary>,
)

/** Desktop actions that GenTV hands back through `com.gentv.tv.home.ACTION_ID`. */
internal sealed interface DeskAction {
    data class Resume(val seriesId: String) : DeskAction
    data class Series(val seriesId: String) : DeskAction
    data object Shuffle : DeskAction
    data object Ranking : DeskAction
    data object LatestHistory : DeskAction
    data object ShortDrama : DeskAction

    companion object {
        const val EXTRA = "com.gentv.tv.home.ACTION_ID"
        private val SERIES_ID = Regex("[0-9]{1,30}")

        fun parse(actionId: String?): DeskAction? {
            if (actionId == null) return null
            val (kind, value) = actionId.split(':', limit = 2).let { it[0] to it.getOrNull(1) }
            return when (kind) {
                "resume" -> value?.takeIf(SERIES_ID::matches)?.let(::Resume)
                "series" -> value?.takeIf(SERIES_ID::matches)?.let(::Series)
                // Shortcut IDs published by 0.1.1 stay valid for hosts that kept them.
                "recommend", "shuffle" -> Shuffle
                "rank" -> Ranking
                "history" -> LatestHistory
                "short-drama" -> ShortDrama
                else -> null
            }
        }

        fun resume(seriesId: String) = "resume:$seriesId"
        fun series(seriesId: String) = "series:$seriesId"
        const val SHUFFLE = "shuffle"
        const val RANKING = "rank"
        const val HISTORY = "history"
    }
}

/**
 * Chooses desk content by intent strength: the series the viewer is mid-way through, then what everyone is
 * watching now, then the one-press 随心看 feed. Nothing appears twice.
 */
internal object DeskPlanner {
    const val GRID_LIMIT = 9
    const val ROW_LIMIT = 6
    /** Covers in a full grid: lead, shuffle, feature and one list of three. Eight would still fit the host queue. */
    const val GRID_IMAGES = 6

    fun grid(inputs: DeskInputs, hour: Int): DeskLayout? {
        val used = mutableSetOf<String>()
        val history = inputs.history.filter { it.series.coverUrl != null }
        val hot = inputs.hot.filter { it.coverUrl != null }
        val tiles = mutableListOf<DeskTile>()

        val lead = history.firstOrNull()?.let(::resumeLead)
            ?: hot.firstOrNull()?.let { hotLead(it, rank = it.rank ?: 1) }
            ?: return null
        tiles += lead.first
        used += lead.second

        tiles += shuffleTile(inputs, used)

        // Lists first, so the feature card can come from whichever board the lists leave out.
        val hotRows = hot.filter { it.id !in used }.take(3)
        used += hotRows.map(SeriesSummary::id)
        val moreHistory = history.drop(1).filter { it.series.id !in used }.take(3)
        used += moreHistory.map { it.series.id }
        val boards = listOf("真人剧热播" to inputs.real, "漫剧热播" to inputs.comic, "AI剧热播" to inputs.ai)
        // The genre list whose top rows overlap the hot list least, so its rank numerals start near 1.
        val genreList = if (moreHistory.isNotEmpty()) null else boards
            .map { (label, list) -> label to list.withIndex().filter { (_, s) -> s.coverUrl != null && s.id !in used }.take(3) }
            .filter { it.second.size == 3 }
            .minByOrNull { (_, rows) -> rows.sumOf { (index, s) -> s.rank ?: (index + 1) } }
        genreList?.second?.forEach { used += it.value.id }

        // Among the boards the lists leave out, feature the best-ranked series not shown yet.
        val featureSource = boards.filter { it.first != genreList?.first }
            .mapNotNull { (label, list) ->
                list.withIndex().firstOrNull { (_, s) -> s.coverUrl != null && s.id !in used }
                    ?.let { (index, s) -> Triple(label, s, s.rank ?: (index + 1)) }
            }
            .minByOrNull { it.third }
            ?.let { it.first to it.second }
            ?: hot.firstOrNull { it.coverUrl != null && it.id !in used }?.let { "热播榜" to it }
        featureSource?.let { (label, series) ->
            used += series.id
            tiles += DeskTile(
                id = "feature-${series.id}",
                title = clean(series.title),
                subtitle = heatLine(series),
                art = DeskArt.Feature(series.coverUrl!!, "$label NO.${series.rank ?: 1}", clean(series.title), series.heat.orEmpty()),
                actionId = DeskAction.series(series.id),
            )
        }
        // Slot 3 must be filled before lists start, otherwise the host would promote a list row into it.
        if (tiles.size < 3) return DeskLayout("media_grid", greeting(hour), tiles, backdrop(lead.first), history.isNotEmpty())

        // The list with covers sits beside the cards; the text chart closes the row on the right.
        moreHistory.forEach { entry ->
            tiles += DeskTile(
                id = "resume-${entry.series.id}",
                title = shortTitle(entry.series.title),
                subtitle = "看到第 ${entry.episodeNumber} 集",
                art = DeskArt.Resume(entry.series.coverUrl!!, seriesFraction(entry)),
                progress = seriesFraction(entry),
                actionId = DeskAction.resume(entry.series.id),
                group = "接着看",
            )
        }
        genreList?.let { (label, rows) ->
            rows.forEach { (index, series) ->
                tiles += DeskTile(
                    id = "genre-${series.id}",
                    title = shortTitle(series.title),
                    subtitle = series.heat?.trim()?.takeIf(String::isNotEmpty) ?: heatLine(series),
                    art = DeskArt.Ranked(series.coverUrl!!, series.rank ?: (index + 1)),
                    actionId = DeskAction.series(series.id),
                    group = label,
                )
            }
        }
        // The chart is typographic: rank and heat in words. GenTV drops images past its queue while a neighbouring
        // tile is still decoding, so the grid keeps to six covers and never shows an empty thumbnail.
        hotRows.forEach { series ->
            tiles += DeskTile(
                id = "hot-${series.id}",
                title = shortTitle(series.title),
                subtitle = listOfNotNull(
                    "NO.${series.rank ?: (hot.indexOf(series) + 1)}",
                    series.heat?.trim()?.takeIf(String::isNotEmpty),
                ).joinToString(" · "),
                actionId = DeskAction.series(series.id),
                group = "热播榜",
            )
        }
        return DeskLayout("media_grid", greeting(hour), tiles.take(GRID_LIMIT), backdrop(lead.first), history.isNotEmpty())
    }

    /** For hosts without `mediaGrid`: one row, lead first, every cover 16:10. */
    fun row(inputs: DeskInputs, hour: Int): DeskLayout? {
        val used = mutableSetOf<String>()
        val history = inputs.history.filter { it.series.coverUrl != null }
        val tiles = mutableListOf<DeskTile>()
        history.firstOrNull()?.let { entry ->
            used += entry.series.id
            tiles += DeskTile(
                id = "resume-${entry.series.id}",
                title = clean(entry.series.title),
                subtitle = "接着看 · ${episodeLine(entry)}",
                art = DeskArt.Poster(entry.series.coverUrl!!, null),
                progress = seriesFraction(entry),
                actionId = DeskAction.resume(entry.series.id),
            )
        }
        tiles += shuffleTile(inputs, used)
        inputs.hot.filter { it.coverUrl != null && it.id !in used }.take(ROW_LIMIT - tiles.size).forEachIndexed { index, series ->
            tiles += DeskTile(
                id = "hot-${series.id}",
                title = clean(series.title),
                subtitle = heatLine(series),
                art = DeskArt.Poster(series.coverUrl!!, series.rank ?: (index + 1)),
                actionId = DeskAction.series(series.id),
            )
        }
        if (tiles.size < 2) return null
        val backdropCover = history.firstOrNull()?.series?.coverUrl ?: inputs.hot.firstOrNull()?.coverUrl
        return DeskLayout("media_row", greeting(hour), tiles, backdropCover?.let(DeskArt::Backdrop), history.isNotEmpty())
    }

    /** Shown at once on a cold start, before any poster is on disk. Glyph text cards, no network. */
    fun starter(hasHistory: Boolean): DeskLayout = DeskLayout(
        template = "media_row",
        title = "红果短剧",
        tiles = buildList {
            if (hasHistory) add(DeskTile("starter-history", "接着看", "回到上次看到的那一集", DeskArt.Glyph(GlyphKind.HISTORY), actionId = DeskAction.HISTORY))
            add(DeskTile("starter-shuffle", "随心看", "打开就播，上下换剧", DeskArt.Glyph(GlyphKind.PLAY), actionId = DeskAction.SHUFFLE))
            add(DeskTile("starter-rank", "热播榜", "此刻大家都在看", DeskArt.Glyph(GlyphKind.FLAME), actionId = DeskAction.RANKING))
        },
        backdrop = null,
        personal = false,
    )

    fun greeting(hour: Int): String = when (hour) {
        in 6..10 -> "早安，先追一集"
        in 11..13 -> "午休刚好一集"
        in 14..17 -> "此刻正热播"
        in 18..22 -> "今晚追什么"
        else -> "夜深了，再看一集"
    }

    private fun resumeLead(entry: ContinueWatchingEntry): Pair<DeskTile, String> = DeskTile(
        id = "resume-${entry.series.id}",
        title = shortTitle(entry.series.title, withSeason = false),
        subtitle = "接着看 · ${episodeLine(entry)}",
        art = DeskArt.Lead(entry.series.coverUrl!!),
        progress = seriesFraction(entry),
        actionId = DeskAction.resume(entry.series.id),
    ) to entry.series.id

    private fun hotLead(series: SeriesSummary, rank: Int): Pair<DeskTile, String> = DeskTile(
        id = "hot-${series.id}",
        title = shortTitle(series.title, withSeason = false),
        subtitle = listOfNotNull("热播榜 NO.$rank", series.heat?.trim()?.takeIf(String::isNotEmpty)).joinToString(" · "),
        art = DeskArt.Lead(series.coverUrl!!),
        actionId = DeskAction.series(series.id),
    ) to series.id

    private fun shuffleTile(inputs: DeskInputs, used: Set<String>): DeskTile {
        // One poster from each genre reads as "anything goes"; the hot list fills gaps.
        val covers = listOf(inputs.real, inputs.comic, inputs.ai, inputs.hot)
            .mapNotNull { list -> list.firstOrNull { it.coverUrl != null && it.id !in used }?.coverUrl }
            .plus(inputs.hot.mapNotNull(SeriesSummary::coverUrl))
            .distinct()
            .take(3)
        return DeskTile(
            id = "shuffle",
            title = "随心看",
            subtitle = "打开就播，上下换剧",
            art = DeskArt.Shuffle(covers),
            actionId = DeskAction.SHUFFLE,
        )
    }

    /**
     * GenTV decodes desk images on two threads with eight queue slots and drops what does not fit, and a tile the
     * viewer just left can still hold both threads. The grid keeps to [GRID_IMAGES] covers and leaves the owner's
     * wallpaper alone; the row keeps its backdrop.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun backdrop(lead: DeskTile): DeskArt.Backdrop? = null

    internal fun seriesFraction(entry: ContinueWatchingEntry): Float {
        val count = entry.series.episodeCount
        val inEpisode = entry.progress.fraction
        if (count <= 0) return inEpisode
        return ((entry.episodeNumber - 1).coerceAtLeast(0) + inEpisode).div(count).coerceIn(0f, 1f)
    }

    private fun episodeLine(entry: ContinueWatchingEntry): String {
        val count = entry.series.episodeCount
        return if (count > 0) "第 ${entry.episodeNumber} 集 / 共 $count 集" else "第 ${entry.episodeNumber} 集"
    }

    private fun heatLine(series: SeriesSummary): String? =
        listOfNotNull(
            series.heat?.trim()?.takeIf(String::isNotEmpty),
            series.episodeCount.takeIf { it > 0 }?.let { "$it 集" },
        ).joinToString(" · ").takeIf(String::isNotEmpty)

    /**
     * List rows are narrow: keep the series' own name before its tagline, plus the season.
     * "废土黑作坊：从造一级弹开始第三季" becomes "废土黑作坊 第三季".
     */
    internal fun shortTitle(title: String, withSeason: Boolean = true): String {
        val full = clean(title)
        val season = SEASON.find(full)?.value?.trim()
        val head = full.split(*TAGLINE_BREAKS).first().trim()
        if (head.length < 2 || head == full) return full
        // The lead's two large lines would strand a lone "季"; its poster already shows the season.
        return if (withSeason && season != null && !head.endsWith(season)) clean("$head $season") else head
    }

    private val SEASON = Regex("第[0-9零〇一二两三四五六七八九十百]+[季部]$")
    private val TAGLINE_BREAKS = arrayOf("：", ":", "，", ",", "！", "!", "？", "?", "——")

    /** GHCP refuses control and bidi-override characters; titles come from the network. */
    internal fun clean(text: String, max: Int = 40): String {
        val stripped = text.filterNot { it.isISOControl() || it in BIDI }.replace(Regex("\\s+"), " ").trim()
        return if (stripped.length <= max) stripped else stripped.take(max - 1) + "…"
    }

    private val BIDI = setOf(
        '؜', '‎', '‏', '‪', '‫', '‬', '‭', '‮',
        '⁦', '⁧', '⁨', '⁩',
    )
}
