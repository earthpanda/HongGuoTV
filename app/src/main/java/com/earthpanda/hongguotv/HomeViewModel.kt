package com.earthpanda.hongguotv

import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.INITIAL_FEED_PAGES
import com.earthpanda.hongguotv.data.LocalLibrary
import com.earthpanda.hongguotv.data.appendUniqueFeedItems
import com.earthpanda.hongguotv.data.isNearFeedEnd
import com.earthpanda.hongguotv.data.nextPageOffset
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.contract.FeedRequestTimeoutException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

internal enum class HomeSection(val type: SeriesType? = null, val board: RankingBoard? = null) {
    RECOMMEND, SHORT(SeriesType.SHORT), COMIC(SeriesType.COMIC), AI(SeriesType.AI),
    RANKING(board = RankingBoard.HOT), RANKING_REAL(board = RankingBoard.REAL),
    RANKING_COMIC(board = RankingBoard.COMIC), RANKING_AI(board = RankingBoard.AI),
    SEARCH, FAVORITES, HISTORY, SETTINGS;

    val isBrowseFeed get() = this == RECOMMEND || usesCatalogGrid
    val usesCatalogGrid get() = type != null || isRanking

    val isLibrary get() = this == FAVORITES || this == HISTORY
    val isMine get() = isLibrary || this == SETTINGS
    val isRanking get() = board != null
    val columns get() = VIDEO_GRID_COLUMNS
}

internal data class HomePageState(
    val section: HomeSection = HomeSection.RECOMMEND,
    val cards: List<CardItem> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
    val noNewCards: Boolean = false,
    val keyword: String = "",
    val requestTimedOut: Boolean = false,
    val searchVerificationRequired: Boolean = false,
)

internal class HomeViewModel(
    private val api: ContentGateway,
    private val library: LocalLibrary,
    private val mappingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private class SearchVerificationRequired : Exception()

    private companion object {
        val timingLogger: Logger = Logger.getLogger("LanternHttpTiming")
        const val LIBRARY_PAGE_SIZE = VIDEO_GRID_COLUMNS * 2
    }
    private class Page(
        val section: HomeSection,
        val keyword: String,
    ) {
        var state = HomePageState(section, keyword = keyword)
        var recommendationPage = 1
        var cursor = 0L
        var searchId = ""
        var searchBacktrace = ""
        var loadJob: Job? = null
        var initialPagesRemaining = INITIAL_FEED_PAGES
    }

    private data class Result(
        val cards: List<CardItem>,
        val hasMore: Boolean,
        val cursor: Long = 0,
        val searchId: String = "",
        val searchBacktrace: String = "",
    )

    private val cachedFeeds = mutableMapOf<HomeSection, Page>()
    private val mutableState = MutableStateFlow(HomePageState())
    val state = mutableState.asStateFlow()
    private var page: Page? = null
    private var libraryCards = emptyList<CardItem>()
    private var libraryLoad: Job? = null
    private var categoryPrefetch: Job? = null
    private val libraryLimits = mutableMapOf<HomeSection, Int>()
    fun show(section: HomeSection, keyword: String = "") {
        if (section.isLibrary) {
            suspendPageLoading()
            refreshLibrary(section)
            return
        }
        libraryLoad?.cancel()
        if (section.isBrowseFeed && page?.section == section) {
            retryEmptyFeed()
            return
        }
        val next = when {
            section.isBrowseFeed -> cachedFeeds.getOrPut(section) { Page(section, keyword) }
            else -> Page(section, keyword)
        }
        val previous = page
        page = next
        previous?.let(::stopLoading)
        mutableState.value = next.state
        if (!next.state.loading && next.state.hasMore &&
            (next.initialPagesRemaining > 0 || next.state.cards.isEmpty())
        ) {
            load(next)
        }
    }

    fun suspendPageLoading() {
        libraryLoad?.cancel()
        val previous = page ?: return
        page = null
        stopLoading(previous)
    }

    fun refreshLibrary(section: HomeSection, onRefreshed: (() -> Unit)? = null) {
        if (!section.isLibrary) return
        if (onRefreshed == null && libraryLoad?.isActive == true && mutableState.value.section == section) return
        libraryLoad?.cancel()
        val limit = libraryLimits[section] ?: LIBRARY_PAGE_SIZE * INITIAL_FEED_PAGES
        if (mutableState.value.section != section || mutableState.value.cards.isEmpty()) {
            libraryCards = emptyList()
            mutableState.value = HomePageState(section, loading = true, hasMore = false)
        }
        libraryLoad = viewModelScope.launch {
            try {
                libraryCards = if (section == HomeSection.HISTORY) {
                    library.continueWatching().map { cardForSeries(it.series).copy(watching = it) }
                } else {
                    library.favorites().map(::cardForSeries)
                }
            } catch (error: SQLiteException) {
                Log.e("LocalLibrary", "Could not load ${section.name}", error)
                mutableState.value = mutableState.value.copy(loading = false, error = error.message.orEmpty())
                return@launch
            }
            publishLibrary(section, libraryLimits[section] ?: limit)
            onRefreshed?.invoke()
        }
    }

    private fun publishLibrary(section: HomeSection, limit: Int) {
        libraryLimits[section] = limit
        mutableState.value = HomePageState(
            section, cards = libraryCards.take(limit), hasMore = libraryCards.size > limit,
        )
    }

    private fun stopLoading(page: Page) {
        page.loadJob?.cancel()
        page.loadJob = null
        update(page, page.state.copy(loading = false))
    }

    fun retryEmptyFeed() {
        val active = page ?: return
        if (!active.state.loading && active.state.hasMore &&
            (active.initialPagesRemaining > 0 || active.state.cards.isEmpty() || active.state.error != null)
        ) {
            load(active)
        }
    }

    fun requestMore(lastSeenIndex: Int) {
        val current = mutableState.value
        if (current.section.isLibrary) {
            if (current.hasMore && isNearFeedEnd(current.cards.size, lastSeenIndex, current.section.columns)) {
                publishLibrary(current.section, current.cards.size + LIBRARY_PAGE_SIZE)
            }
            return
        }
        val active = page ?: return
        if (active.state.hasMore && !active.state.loading &&
            isNearFeedEnd(active.state.cards.size, lastSeenIndex, active.section.columns)
        ) {
            load(active)
        }
    }

    private fun load(active: Page) {
        update(active, active.state.copy(loading = true, error = null, noNewCards = false, requestTimedOut = false))
        active.loadJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val firstSize = active.state.cards.size
                val count = maxOf(1, active.initialPagesRemaining)
                repeat(count) { index ->
                    val started = System.nanoTime()
                    val oldCards = active.state.cards
                    val (result, cards) = withContext(mappingDispatcher) {
                        val result = fetch(active)
                        result to appendUniqueFeedItems(oldCards, result.cards, CardItem::id)
                    }
                    coroutineContext.ensureActive()
                    active.cursor = result.cursor
                    active.searchId = result.searchId
                    active.searchBacktrace = result.searchBacktrace
                    if (active.initialPagesRemaining > 0) active.initialPagesRemaining--
                    if (active.section == HomeSection.RECOMMEND) active.recommendationPage++
                    val moreInBatch = result.hasMore && index + 1 < count
                    update(active, active.state.copy(
                        cards = cards,
                        hasMore = result.hasMore,
                        loading = moreInBatch,
                        noNewCards = !moreInBatch && cards.size == firstSize,
                    ))
                    if (cards.isNotEmpty() && active.section.usesCatalogGrid && categoryPrefetch == null) {
                        prefetchCategories(active.section.type ?: active.section.board?.type)
                    }
                    if (active.section.isBrowseFeed) {
                        timingLogger.info("${active.section.name.lowercase()} received=${result.cards.size} " +
                            "total=${cards.size} elapsed=${(System.nanoTime() - started) / 1_000_000}")
                    }
                    if (!moreInBatch) return@launch
                }
            } catch (_: SearchVerificationRequired) {
                update(active, active.state.copy(loading = false, hasMore = false, searchVerificationRequired = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                coroutineContext.ensureActive()
                update(active, active.state.copy(loading = false,
                    error = error.message ?: "网络或平台暂不可用",
                    requestTimedOut = error is FeedRequestTimeoutException))
            }
        }.also { it.start() }
    }

    private fun update(page: Page, state: HomePageState) {
        page.state = state
        if (this.page === page) mutableState.value = state
    }

    private fun prefetchCategories(currentType: SeriesType?) {
        categoryPrefetch = viewModelScope.launch(mappingDispatcher) {
            supervisorScope {
                for (type in SeriesType.entries.filter { it != currentType }) {
                    launch {
                        try {
                            var cursor = 0L
                            repeat(INITIAL_FEED_PAGES) {
                                val page = api.series(type, cursor)
                                if (!page.hasMore || page.cursor <= cursor) return@launch
                                cursor = page.cursor
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.d("LanternHttpTiming", "Category prefetch failed for $type", error)
                        }
                    }
                }
            }
        }
    }

    private fun catalogResult(response: SeriesPage, cursor: Long): Result {
        val next = nextPageOffset(cursor, response.cursor, response.hasMore, response.series.size)
        val cards = response.series.map(::cardForSeries)
        return Result(cards, hasMore = next != null, cursor = next ?: cursor)
    }

    private suspend fun fetch(page: Page): Result = when (page.section) {
        HomeSection.RECOMMEND -> {
            val response = api.recommendations(page.recommendationPage)
            Result(response.series.map(::cardForSeries), hasMore = response.hasMore)
        }
        HomeSection.SHORT, HomeSection.COMIC, HomeSection.AI ->
            catalogResult(api.series(requireNotNull(page.section.type), page.cursor), page.cursor)
        HomeSection.RANKING, HomeSection.RANKING_REAL, HomeSection.RANKING_COMIC, HomeSection.RANKING_AI ->
            catalogResult(api.ranking(page.cursor, requireNotNull(page.section.board)), page.cursor)
        HomeSection.SEARCH -> {
            val response = api.search(page.keyword, page.cursor, page.searchId, page.searchBacktrace)
            if (response.verificationRequired) throw SearchVerificationRequired()
            val hasMore = response.hasMore && response.cursor > page.cursor
            Result(response.series.map(::cardForSeries), hasMore, response.cursor, response.searchId, response.backtrace)
        }
        HomeSection.FAVORITES, HomeSection.HISTORY -> error("本机片单直接从本机存储加载")
        HomeSection.SETTINGS -> error("设置无需加载片单")
    }
}
