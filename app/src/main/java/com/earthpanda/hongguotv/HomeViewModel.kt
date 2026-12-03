package com.earthpanda.hongguotv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.INITIAL_FEED_PAGES
import com.earthpanda.hongguotv.data.LocalLibrary
import com.earthpanda.hongguotv.data.appendUniqueFeedItems
import com.earthpanda.hongguotv.data.isNearFeedEnd
import com.earthpanda.hongguotv.data.nextPageOffset
import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesType
import com.earthpanda.hongguotv.contract.FeedRequestTimeoutException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class HomeSection(val type: SeriesType? = null) {
    RECOMMEND, SHORT(SeriesType.SHORT), COMIC(SeriesType.COMIC), AI(SeriesType.AI), RANKING, SEARCH, FAVORITES, HISTORY;

    val isBrowseFeed get() = this == RECOMMEND || usesCatalogGrid
    val usesCatalogGrid get() = type != null || this == RANKING

    val isLibrary get() = this == FAVORITES || this == HISTORY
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
        const val SERIES_PREFETCH_DELAY_MS = 150L
        const val SERIES_PREFETCH_MAX_AGE_NS = 60_000_000_000L
    }
    private class Page(
        val section: HomeSection,
        val keyword: String,
    ) {
        var state = HomePageState(section, keyword = keyword)
        var remainingInitialPages = if (section.isBrowseFeed) INITIAL_FEED_PAGES else 1
        var recommendationPage = 1
        var cursor = 0L
        var searchId = ""
        var searchBacktrace = ""
        var loadJob: Job? = null
        var pendingEndIndex: Int? = null
        var firstPageLoadedAtNs: Long? = null
        val requestMutex = Mutex()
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
    private val requestMutex = Mutex()
    private var page: Page? = null
    private var seriesPrefetch: Page? = null
    fun show(section: HomeSection, keyword: String = "") {
        if (section.isLibrary) {
            page?.let {
                stopLoading(it)
                page = null
            }
            refreshLibrary(section)
            return
        }
        if (section.isBrowseFeed && page?.section == section) {
            retryEmptyFeed()
            return
        }
        if (section == HomeSection.SHORT) {
            seriesPrefetch?.let { prefetched ->
                val loadedAt = prefetched.firstPageLoadedAtNs
                val expired = loadedAt != null && System.nanoTime() - loadedAt >= SERIES_PREFETCH_MAX_AGE_NS
                if (expired || (!prefetched.state.loading && prefetched.state.cards.isEmpty())) {
                    discardSeriesPrefetch()
                }
            }
            seriesPrefetch = null
        }
        val next = when {
            section.isBrowseFeed -> cachedFeeds.getOrPut(section) { Page(section, keyword) }
            else -> Page(section, keyword)
        }
        val previous = page
        page = next
        previous?.let(::stopLoading)
        mutableState.value = next.state
        if (!next.state.loading && next.remainingInitialPages > 0 && next.state.hasMore) {
            load(next, next.remainingInitialPages)
        }
    }

    fun refreshLibrary(section: HomeSection) {
        val cards = when (section) {
            HomeSection.HISTORY -> library.continueWatching().map { cardForSeries(it.series).copy(watching = it) }
            HomeSection.FAVORITES -> library.favorites().map(::cardForSeries)
            else -> return
        }
        mutableState.value = HomePageState(section, cards = cards, hasMore = false)
    }

    fun prefetchSeries() {
        if (cachedFeeds.containsKey(HomeSection.SHORT)) return
        val series = Page(HomeSection.SHORT, keyword = "")
        cachedFeeds[HomeSection.SHORT] = series
        seriesPrefetch = series
        load(series, series.remainingInitialPages, SERIES_PREFETCH_DELAY_MS)
    }

    private fun discardSeriesPrefetch() {
        val prefetched = seriesPrefetch ?: return
        stopLoading(prefetched)
        cachedFeeds.remove(HomeSection.SHORT)
        seriesPrefetch = null
    }

    private fun stopLoading(page: Page) {
        page.loadJob?.cancel()
        page.loadJob = null
        page.pendingEndIndex = null
        update(page, page.state.copy(loading = false))
    }

    fun retryEmptyFeed() {
        val active = page ?: return
        if ((active.state.cards.isEmpty() || active.state.error != null) && !active.state.loading && active.state.hasMore) {
            load(active, active.remainingInitialPages.coerceAtLeast(1))
        }
    }

    fun requestMore(lastSeenIndex: Int) {
        val active = page ?: return
        if (!active.state.hasMore || lastSeenIndex < 0) return
        if (active.state.loading) {
            if (active.remainingInitialPages > 0) {
                active.pendingEndIndex = maxOf(active.pendingEndIndex ?: lastSeenIndex, lastSeenIndex)
            }
            return
        }
        if (nearEnd(active, lastSeenIndex)) load(active, pagesToRequest(active))
    }

    private fun nearEnd(page: Page, lastSeenIndex: Int) =
        isNearFeedEnd(page.state.cards.size, lastSeenIndex)

    private fun pagesToRequest(page: Page) = when {
        page.remainingInitialPages > 0 -> page.remainingInitialPages
        page.section.isBrowseFeed -> 2
        else -> 1
    }

    private fun load(active: Page, count: Int, delayMs: Long = 0) {
        update(active, active.state.copy(loading = true, error = null,
            noNewCards = false, requestTimedOut = false))
        active.loadJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (delayMs > 0) delay(delayMs)
                var batchSize = count
                do {
                    for (index in 1..batchSize) {
                        val started = System.nanoTime()
                        val oldCards = active.state.cards
                        val mutex = if (active.section.isBrowseFeed) active.requestMutex else requestMutex
                        val result = mutex.withLock {
                            if (delayMs > 0 && active.remainingInitialPages == INITIAL_FEED_PAGES) {
                                fetchPrefetchedFirstPage(active)
                            } else {
                                fetch(active)
                            }
                        }
                        val cards = withContext(mappingDispatcher) {
                            appendUniqueFeedItems(oldCards, result.cards) { it.id }
                        }
                        coroutineContext.ensureActive()
                        if (active === seriesPrefetch && active.firstPageLoadedAtNs == null) {
                            active.firstPageLoadedAtNs = System.nanoTime()
                        }
                        active.cursor = result.cursor
                        active.searchId = result.searchId
                        active.searchBacktrace = result.searchBacktrace
                        if (active.section == HomeSection.RECOMMEND) active.recommendationPage++
                        if (active.remainingInitialPages > 0) active.remainingInitialPages--
                        update(active, active.state.copy(cards = cards, hasMore = result.hasMore,
                            noNewCards = cards.size == oldCards.size))
                        if (active.section.isBrowseFeed) {
                            timingLogger.info("${active.section.name.lowercase()} batch=$index/$batchSize " +
                                "received=${result.cards.size} total=${cards.size} elapsed=${(System.nanoTime() - started) / 1_000_000}")
                        }
                        if (!result.hasMore) break
                    }
                    val endIndex = active.pendingEndIndex
                    active.pendingEndIndex = null
                    val continuePaging = endIndex != null && active.state.hasMore && nearEnd(active, endIndex)
                    batchSize = if (continuePaging) pagesToRequest(active) else 0
                } while (batchSize > 0)
                update(active, active.state.copy(loading = false))
            } catch (_: SearchVerificationRequired) {
                active.pendingEndIndex = null
                update(active, active.state.copy(loading = false, hasMore = false, searchVerificationRequired = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                active.pendingEndIndex = null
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

    private suspend fun fetchPrefetchedFirstPage(active: Page): Result {
        val result = try {
            fetch(active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (page !== active) throw error
            return fetch(active)
        }
        return if (page === active && result.cards.isEmpty()) fetch(active) else result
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
        HomeSection.RANKING -> catalogResult(api.ranking(page.cursor), page.cursor)
        HomeSection.SEARCH -> {
            val response = api.search(page.keyword, page.cursor, page.searchId, page.searchBacktrace)
            if (response.verificationRequired) throw SearchVerificationRequired()
            val hasMore = response.hasMore && response.cursor > page.cursor
            Result(response.series.map(::cardForSeries), hasMore, response.cursor, response.searchId, response.backtrace)
        }
        HomeSection.FAVORITES, HomeSection.HISTORY -> error("本机片单直接从本机存储加载")
    }
}
