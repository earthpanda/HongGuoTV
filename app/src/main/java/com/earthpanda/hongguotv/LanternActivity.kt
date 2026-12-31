package com.earthpanda.hongguotv

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.leanback.widget.VerticalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.earthpanda.hongguotv.data.ContinueWatchingEntry
import com.earthpanda.hongguotv.data.isNearFeedEnd
import com.earthpanda.hongguotv.databinding.ActivityLanternBinding
import com.earthpanda.hongguotv.databinding.ItemAccountVideoBinding
import com.earthpanda.hongguotv.homecontent.DeskAction
import com.example.appupdater.AppUpdater
import com.example.appupdater.AppRecommendations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import com.earthpanda.hongguotv.model.ShortVideo
import com.earthpanda.hongguotv.model.LiveRoom
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.HomeSection as Section

internal data class CardItem(
    val id: String,
    val title: String,
    val author: String,
    val cover: String?,
    val url: String = "",
    val video: ShortVideo? = null,
    val liveRoom: LiveRoom? = null,
    val live: Boolean = false,
    val series: SeriesSummary? = null,
    val watching: ContinueWatchingEntry? = null,
)
internal object PlaybackQueue {
    var items = emptyList<CardItem>()
    var index = 0
}

class LanternActivity : DesignPointsActivity() {
    private companion object {
        const val TAB_LOAD_DELAY_MS = 500L
    }

    private lateinit var binding: ActivityLanternBinding
    private lateinit var loadingIndicator: PageLoadingIndicator
    private val homeViewModel by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer {
                val container = (application as HongGuoTvApplication).container
                HomeViewModel(container.content, container.library)
            }
        })[HomeViewModel::class.java]
    }
    private var section = Section.SHORT
    private var mineSection = Section.HISTORY
    private var rankingSection = Section.RANKING
    private var tabLoadJob: Job? = null
    private var historyShortcutJob: Job? = null
    private var nextAutoLoadMs = 0L
    private lateinit var recommendation: RecommendationPlayback
    private val catalogGrids = mutableMapOf<Section, VerticalGridView>()
    private lateinit var visibleGrid: VerticalGridView
    private val libraryAdapter = HomeRowAdapter(::playCard, ::openHistoryDetails)
    private data class LibrarySelection(val section: Section, val id: String, val index: Int)
    private var librarySelection: LibrarySelection? = null
    private val navigationImagePause by lazy { NavigationImagePause(this) }
    private val favoriteMenu by lazy { SeriesFavoriteMenu(this) }
    private val listEntryAnchors = mutableMapOf<Section, View>()
    private val browsePositions = mutableMapOf<Section, Int>()
    private val rankingTabs by lazy {
        mapOf(
            Section.RANKING to binding.rankingBoards.rankingHot,
            Section.RANKING_REAL to binding.rankingBoards.rankingReal,
            Section.RANKING_COMIC to binding.rankingBoards.rankingComic,
            Section.RANKING_AI to binding.rankingBoards.rankingAi,
        )
    }
    private var lastSearchKeyword = ""
    private val searchEnabled get() = resources.getBoolean(R.bool.lantern_search_enabled)
    private val searchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(SearchActivity.EXTRA_KEYWORD)?.let { lastSearchKeyword = it }
    }
    private val libraryLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val selection = librarySelection
        librarySelection = null
        if (selection != null && selection.section == section) {
            refreshLibraryFocus(selection)
        }
    }
    private val activeGrid get() = visibleGrid
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU && tabLoadJob == null && handleCardMenu(event)) return true
            if (section == Section.RECOMMEND && binding.recommendationHost.isShown) {
                if (recommendation.onKey(event)) return true
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                    event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && binding.recommend.hasFocus() &&
                    !binding.catalogRetry.isShown
                ) return recommendation.focusControls()
            }
            if (section.isRanking && event.action == KeyEvent.ACTION_DOWN && moveThroughRankingTabs(event)) return true
            if (tabLoadJob != null &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
            ) {
                return true
            }
            val grid = activeGrid
            if (grid.hasFocus() || event.action == KeyEvent.ACTION_UP) {
                grid.onContentGridKey(event)
                navigationImagePause.onKeyEvent(event, grid)
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                section.isMine && binding.mine.hasFocus()
            ) {
                if (event.repeatCount > 0 || tabForSection(section).requestFocus()) return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                event.repeatCount == 0 && section.isBrowseFeed && tabForSection(section).hasFocus()
            ) {
                if (binding.catalogRetry.isShown && binding.catalogRetry.requestFocus()) return true
                val position = browsePositions[section]?.takeIf { it in homeViewModel.state.value.cards.indices }
                if (position != null) {
                    focusCard(section, position)
                    return true
                }
            }
            if (event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
            ) {
                val row = grid.findFocus()?.let(grid::findContainingViewHolder)?.bindingAdapterPosition
                    ?: RecyclerView.NO_POSITION
                val up = event.keyCode == KeyEvent.KEYCODE_DPAD_UP
                if (up && row == 0) {
                    // A held Up stops at the first row. A fresh press returns to the list's entry control.
                    if (event.repeatCount > 0) return true
                    if (returnFocusAboveList()) {
                        grid.cancelContentGridKey()
                        return true
                    }
                }
                if (!up && row >= 0 && row + 1 == grid.adapter?.itemCount) requestMoreFromList(row, userRequested = true)
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun moveThroughRankingTabs(event: KeyEvent): Boolean {
        val board = rankingTabs.getValue(section)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && binding.rankingBoards.rankingAi.hasFocus()) return true
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && board.hasFocus()) {
            return event.repeatCount > 0 || binding.ranking.requestFocus()
        }
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_DOWN) return false
        if (binding.ranking.hasFocus()) return event.repeatCount > 0 || board.requestFocus()
        if (!board.hasFocus()) return false
        if (event.repeatCount == 0 && tabLoadJob == null) {
            if (binding.catalogRetry.isShown && binding.catalogRetry.requestFocus()) return true
            val page = homeViewModel.state.value
            if (page.section == section && page.cards.isNotEmpty()) {
                focusCard(section, (browsePositions[section] ?: 0).coerceAtMost(page.cards.lastIndex))
            }
        }
        return true
    }

    private fun returnFocusAboveList(): Boolean {
        if (section.isRanking) return rankingTabs.getValue(section).requestFocus()
        if (section.isLibrary) return tabForSection(section).requestFocus()
        val anchor = listEntryAnchors[section]
        if (anchor != null && anchor.isShown && anchor.requestFocus()) return true
        return tabForSection(section).requestFocus()
    }

    private fun restoreLibraryFocus(target: Section, index: Int) {
        if (section != target) return
        if (index < 0) {
            tabForSection(target).requestFocus()
            return
        }
        focusCard(target, index)
    }

    private fun refreshLibraryFocus(selection: LibrarySelection) {
        homeViewModel.refreshLibrary(selection.section) {
            val page = homeViewModel.state.value
            val index = page.cards.indexOfFirst { it.id == selection.id }
                .takeIf { it >= 0 } ?: selection.index.coerceAtMost(page.cards.lastIndex)
            renderPage(page) { restoreLibraryFocus(selection.section, index) }
        }
    }

    private fun handleCardMenu(event: KeyEvent): Boolean {
        val targetSection = section
        val grid = activeGrid
        val adapter = grid.adapter as? HomeRowAdapter ?: return false
        val index = adapter.focusedIndex(grid) ?: return false
        val page = homeViewModel.state.value
        if (page.section != targetSection) return false
        val series = page.cards.getOrNull(index)?.series ?: return false
        val onHistoryRemoved: (() -> Unit)? = if (targetSection == Section.HISTORY) {
            { refreshLibraryFocus(LibrarySelection(targetSection, series.id, index)) }
        } else null
        return favoriteMenu.handleKey(event, target = {
            grid.findFocus()?.takeIf {
                section == targetSection && grid === activeGrid && adapter.focusedIndex(grid) == index &&
                    homeViewModel.state.value.cards.getOrNull(index)?.id == series.id
            }?.let { it to series }
        }, onHistoryRemoved = onHistoryRemoved) {
            if (section == Section.FAVORITES && targetSection == section && tabLoadJob == null) {
                refreshLibraryFocus(LibrarySelection(section, series.id, index))
            }
        }
    }

    private fun focusCard(target: Section, index: Int) {
        activeGrid.setSelectedPosition(index / target.columns, ViewHolderTask { holder ->
            if (section == target) {
                (holder as? HomeRowAdapter.Holder)?.cards?.getOrNull(index % target.columns)?.root?.requestFocus()
            }
        })
    }

    private fun tabForSection(section: Section): View =
        when (section) {
            Section.RECOMMEND -> binding.recommend
            Section.SHORT -> binding.realDrama
            Section.COMIC -> binding.comicDrama
            Section.AI -> binding.aiDrama
            Section.RANKING, Section.RANKING_REAL, Section.RANKING_COMIC, Section.RANKING_AI -> binding.ranking
            Section.SEARCH -> binding.search
            Section.FAVORITES -> binding.favorites
            Section.HISTORY -> binding.history
            Section.SETTINGS -> binding.settings
        }
    private fun playCard(index: Int) {
        val page = homeViewModel.state.value
        if (page.section != section) return
        val card = page.cards.getOrNull(index) ?: return
        val series = card.series ?: return
        val destination = when (section) {
            Section.HISTORY -> TvPlayerActivity.seriesIntent(this, series.id)
            else -> SeriesDetailActivity.intent(this, series.id)
        }
        if (section.isLibrary) {
            librarySelection = LibrarySelection(section, card.id, index)
            libraryLauncher.launch(destination)
        } else {
            startActivity(destination)
        }
    }

    private fun openHistoryDetails(index: Int): Boolean {
        val page = homeViewModel.state.value
        if (section != Section.HISTORY || page.section != section) return false
        val card = page.cards.getOrNull(index) ?: return false
        val series = card.series ?: return false
        librarySelection = LibrarySelection(section, card.id, index)
        libraryLauncher.launch(SeriesDetailActivity.intent(this, series.id, fromHistory = true))
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && launchDeskDestination(intent)) return
        lastSearchKeyword = savedInstanceState?.getString(SearchActivity.EXTRA_KEYWORD).orEmpty()
        binding = ActivityLanternBinding.inflate(layoutInflater)
        binding.search.isVisible = searchEnabled
        setContentView(binding.root)
        showFullscreen()
        val container = (application as HongGuoTvApplication).container
        val playbackData = ViewModelProvider(this, viewModelFactory {
            initializer { PlaybackDataViewModel(container.content, container.seriesPlayback, emptyList(), 0) }
        })[PlaybackDataViewModel::class.java]
        recommendation = RecommendationPlayback(
            this, binding.recommendationPlayer, binding.recommendationStatus, homeViewModel, playbackData,
            onControlsVisibility = ::showRecommendationControls,
            onFocusTabs = { binding.recommend.requestFocus() },
            tabsHaveFocus = { binding.homeTabs.hasFocus() },
        )
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (section == Section.RECOMMEND && recommendation.onBack()) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
        binding.root.post { if (!isFinishing && !isDestroyed) PlaybackBootstrap.prepare(applicationContext, lifecycleScope) }
        loadingIndicator = PageLoadingIndicator(this, binding.homeStatus, followStatusLoading = false)
        visibleGrid = binding.list
        binding.list.configureHomeGrid()
        binding.list.adapter = libraryAdapter
        val browseTabs = Section.entries.filter { it.isBrowseFeed && (!it.isRanking || it == Section.RANKING) }
        val entryControls = browseTabs.map(::tabForSection).toSet() + binding.search
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
            if (newFocus != null && activeGrid.findFocus() === newFocus) {
                if (oldFocus != null && oldFocus in entryControls) listEntryAnchors[section] = oldFocus
                if (section.isBrowseFeed) {
                    val holder = activeGrid.findContainingViewHolder(newFocus) as? HomeRowAdapter.Holder
                    val row = holder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                    val column = holder?.cards?.indexOfFirst { it.root === newFocus } ?: -1
                    if (row != RecyclerView.NO_POSITION && column >= 0) {
                        browsePositions[section] = row * section.columns + column
                    }
                }
            }
        }
        binding.list.requestCardPrewarm()
        browseTabs.forEach { target ->
            val tab = tabForSection(target)
            val select = { selectFeed(if (target.isRanking) rankingSection else target) }
            tab.setOnClickListener {
                select()
                if (target == Section.RECOMMEND && binding.recommendationHost.isShown && !binding.catalogRetry.isShown) {
                    recommendation.focusControls()
                }
            }
            tab.setOnFocusChangeListener { _, focused -> if (focused) select() }
        }
        rankingTabs.forEach { (target, tab) ->
            tab.nextFocusUpId = binding.ranking.id
            tab.setOnClickListener { selectFeed(target) }
            tab.setOnFocusChangeListener { _, focused -> if (focused) selectFeed(target) }
        }
        binding.search.setOnClickListener { showSearch() }
        binding.catalogRetry.setOnClickListener { homeViewModel.retryEmptyFeed() }
        binding.mine.setOnClickListener { selectMine() }
        binding.currentVersion.text = getString(R.string.library_current_version, BuildConfig.VERSION_NAME)
        val distribution = (application as HongGuoTvApplication).distribution
        binding.checkUpdate.setOnClickListener {
            AppUpdater.checkAndPrompt(this, lifecycleScope, distribution = distribution)
        }
        binding.appRecommendations.isVisible = distribution != null && BuildConfig.DISTRIBUTION_SIGNERS.isNotBlank()
        if (distribution != null && BuildConfig.DISTRIBUTION_SIGNERS.isNotBlank()) {
            binding.checkUpdate.nextFocusDownId = binding.appRecommendations.id
            binding.appRecommendations.setOnClickListener {
                AppRecommendations.show(this, lifecycleScope, distribution)
            }
        }
        listOf(Section.HISTORY, Section.FAVORITES, Section.SETTINGS).forEach { target ->
            val tab = tabForSection(target)
            tab.nextFocusUpId = binding.mine.id
            tab.setOnClickListener { selectMineTab(target) }
            tab.setOnFocusChangeListener { _, focused ->
                if (focused) selectMineTab(target)
            }
        }
        binding.realDrama.requestFocus()
        binding.mine.setOnFocusChangeListener { _, focused -> if (focused) selectMine() }
        renderTabSelection()
        handleHomeShortcut(intent)
        if (tabLoadJob == null) load()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                homeViewModel.state.collect { renderPage(it) }
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::recommendation.isInitialized) recommendation.onTouch()
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        if (section == Section.RECOMMEND && binding.recommendationHost.isVisible) recommendation.setActive(true)
    }

    override fun onStop() {
        historyShortcutJob?.cancel()
        recommendation.releasePlayback()
        super.onStop()
    }

    override fun onDestroy() {
        if (::recommendation.isInitialized) recommendation.release()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword)
        super.onSaveInstanceState(outState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        historyShortcutJob?.cancel()
        if (handleHomeShortcut(intent)) return
        when (intent.getStringExtra("open_tab")) {
            "series", "short" -> binding.realDrama.requestFocus()
            "comic" -> binding.comicDrama.requestFocus()
            "ai" -> binding.aiDrama.requestFocus()
            "ranking" -> { selectFeed(rankingSection); binding.ranking.requestFocus() }
            "search" -> showSearch()
            "mine" -> { selectMine(); binding.mine.requestFocus() }
            "recommend" -> { selectFeed(Section.RECOMMEND); binding.recommend.requestFocus() }
        }
        intent.removeExtra("open_tab")
    }

    private fun launchDeskDestination(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        val destination = deskDestination(DeskAction.parse(intent.getStringExtra(DeskAction.EXTRA))) ?: return false
        startActivity(destination)
        finish()
        return true
    }

    private fun deskDestination(action: DeskAction?): Intent? = when (action) {
        is DeskAction.Resume -> TvPlayerActivity.seriesIntent(this, action.seriesId)
        is DeskAction.Series -> SeriesDetailActivity.intent(this, action.seriesId)
        else -> null
    }

    private fun handleHomeShortcut(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        val action = DeskAction.parse(intent.getStringExtra(DeskAction.EXTRA)) ?: return false
        intent.removeExtra(DeskAction.EXTRA)
        deskDestination(action)?.let { startActivity(it); return true }
        when (action) {
            DeskAction.Shuffle -> openShortcutFeed(Section.RECOMMEND)
            DeskAction.ShortDrama -> openShortcutFeed(Section.SHORT)
            DeskAction.Ranking -> openShortcutFeed(rankingSection)
            DeskAction.LatestHistory -> openLatestHistory()
            is DeskAction.Resume, is DeskAction.Series -> Unit
        }
        return true
    }

    private fun openShortcutFeed(target: Section) {
        selectFeed(target)
        tabForSection(target).requestFocus()
    }

    private fun openLatestHistory() {
        val library = (application as HongGuoTvApplication).container.library
        historyShortcutJob = lifecycleScope.launch {
            val latest = try {
                library.continueWatching().firstOrNull()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("LocalLibrary", "Could not open latest viewing history", error)
                Toast.makeText(this@LanternActivity, R.string.library_history_error, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (latest == null) {
                openShortcutFeed(Section.RECOMMEND)
            } else {
                startActivity(TvPlayerActivity.seriesIntent(this@LanternActivity, latest.series.id))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (tabLoadJob == null && section.isLibrary && librarySelection == null) homeViewModel.refreshLibrary(section)
        activeGrid.requestContentCovers()
    }
    override fun onPause() {
        navigationImagePause.release()
        if (::visibleGrid.isInitialized) activeGrid.cancelContentGridKey()
        super.onPause()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::visibleGrid.isInitialized) return
        if (hasFocus) {
            activeGrid.requestContentCovers()
        } else {
            navigationImagePause.release()
            activeGrid.cancelContentGridKey()
        }
    }
    private fun selectFeed(target: Section) {
        if (section == target) {
            if (tabLoadJob == null) homeViewModel.retryEmptyFeed()
            return
        }
        if (target.isRanking) rankingSection = target
        section = target
        scheduleTabLoad()
    }

    private fun selectMine() {
        if (section.isMine) return
        section = mineSection
        scheduleTabLoad()
    }

    private fun selectMineTab(target: Section) {
        if (!section.isMine || section == target) return
        section = target
        mineSection = target
        load()
        if (target.isLibrary) binding.list.setSelectedPosition(0)
    }

    private fun showSearch() {
        if (!searchEnabled) return
        searchLauncher.launch(Intent(this, SearchActivity::class.java)
            .putExtra(SearchActivity.EXTRA_KEYWORD, lastSearchKeyword))
    }

    private fun scheduleTabLoad() {
        renderTabSelection()
        tabLoadJob?.cancel()
        if (section != Section.RECOMMEND) {
            recommendation.setActive(false)
            binding.recommendationHost.isVisible = false
            showRecommendationControls(false)
        }
        homeViewModel.suspendPageLoading()
        if (activeGrid.isVisible) {
            activeGrid.stopScroll()
            activeGrid.cancelContentGridKey()
            activeGrid.visibility = View.INVISIBLE
        }
        navigationImagePause.release()
        binding.libraryTabs.isVisible = false
        binding.settingsPanel.isVisible = false
        binding.libraryEmpty.isVisible = false
        binding.catalogEmpty.isVisible = false
        binding.catalogRetry.isVisible = false
        loadingIndicator.setLoading(false)
        tabLoadJob = lifecycleScope.launch {
            delay(TAB_LOAD_DELAY_MS)
            tabLoadJob = null
            load()
        }
    }

    private fun renderTabSelection() {
        Section.entries.filter { it.isBrowseFeed }.forEach { target ->
            if (!target.isRanking) tabForSection(target).isSelected = section == target
        }
        binding.ranking.isSelected = section.isRanking
        binding.rankingBoards.root.isVisible = section.isRanking
        rankingTabs.forEach { (target, tab) -> tab.isSelected = section == target }
        binding.mine.isSelected = section.isMine
    }

    private fun showRecommendationControls(visible: Boolean) {
        val embedded = section == Section.RECOMMEND && binding.recommendationHost.isVisible
        if (embedded && !visible && binding.homeTabs.hasFocus()) recommendation.focus()
        binding.homeTabs.isVisible = !embedded || visible
        if (embedded && visible) binding.homeTabs.setBackgroundResource(R.drawable.player_home_tabs_scrim)
        else binding.homeTabs.background = null
    }

    private fun load() {
        binding.libraryTabs.isVisible = section.isMine
        binding.favorites.isSelected = section == Section.FAVORITES
        binding.history.isSelected = section == Section.HISTORY
        binding.settings.isSelected = section == Section.SETTINGS
        binding.settingsPanel.isVisible = section == Section.SETTINGS
        binding.libraryEmpty.isVisible = false
        binding.catalogEmpty.isVisible = false
        binding.catalogRetry.isVisible = false
        nextAutoLoadMs = 0
        if (section == Section.SETTINGS) {
            homeViewModel.suspendPageLoading()
            activeGrid.stopScroll()
            activeGrid.cancelContentGridKey()
            activeGrid.visibility = View.INVISIBLE
            navigationImagePause.release()
            loadingIndicator.setLoading(false)
            return
        }
        if (section == Section.RECOMMEND) {
            binding.recommendationHost.isVisible = true
            showRecommendationControls(false)
            recommendation.setActive(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            homeViewModel.show(section)
            renderPage(homeViewModel.state.value)
            return
        }
        val grid = if (section.usesCatalogGrid) catalogGrids.getOrPut(section, ::createCatalogGrid) else binding.list
        if (grid !== visibleGrid) {
            visibleGrid.stopScroll()
            visibleGrid.cancelContentGridKey()
            visibleGrid.visibility = View.INVISIBLE
            visibleGrid = grid
            navigationImagePause.release()
        }
        grid.visibility = View.VISIBLE
        grid.requestCardPrewarm()
        grid.requestContentCovers()
        homeViewModel.show(section)
        renderPage(homeViewModel.state.value)
    }

    private fun createCatalogGrid(): VerticalGridView {
        val grid = layoutInflater.inflate(R.layout.view_catalog_grid, binding.homeGridHost, false) as VerticalGridView
        grid.id = View.generateViewId()
        grid.configureHomeGrid()
        grid.adapter = HomeRowAdapter(::playCard, ranking = section.isRanking)
        binding.homeGridHost.addView(grid, 1)
        return grid
    }

    private fun VerticalGridView.configureHomeGrid() {
        configureContentGrid(rows = true)
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (recyclerView === activeGrid && newState == RecyclerView.SCROLL_STATE_IDLE) {
                    navigationImagePause.resumeWhenIdle(recyclerView)
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView !== activeGrid || dy < 0 || !(section.isBrowseFeed || section.isLibrary)) return
                val lastRow = (0 until recyclerView.childCount).maxOfOrNull {
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(it))
                } ?: return
                requestMoreFromList(lastRow)
            }
        })
    }

    private fun requestMoreFromList(lastRow: Int, userRequested: Boolean = false) {
        if (tabLoadJob != null) return
        val page = homeViewModel.state.value
        if (page.section != section || page.loading || !page.hasMore || page.cards.isEmpty() || lastRow < 0) return
        val columns = section.columns
        val lastCard = ((lastRow + 1) * columns - 1).coerceAtMost(page.cards.lastIndex)
        if (!isNearFeedEnd(page.cards.size, lastCard, columns)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!userRequested && (now < nextAutoLoadMs || page.error != null || page.noNewCards)) return
        nextAutoLoadMs = now + 1500
        homeViewModel.requestMore(lastCard)
    }

    private fun renderPage(page: HomePageState, onLibraryCommitted: (() -> Unit)? = null) {
        if (tabLoadJob != null || page.section != section) return
        loadingIndicator.setLoading(section != Section.RECOMMEND && page.loading && page.cards.isEmpty())
        if (section.isBrowseFeed) {
            val empty = !page.loading && page.cards.isEmpty()
            val retryHadFocus = binding.catalogRetry.hasFocus()
            binding.catalogEmpty.isVisible = empty && page.error == null
            binding.catalogRetry.isVisible = empty && page.error != null
            val entry = rankingTabs[section] ?: tabForSection(section)
            binding.catalogRetry.nextFocusUpId = entry.id
            if (retryHadFocus && !binding.catalogRetry.isVisible) entry.requestFocus()
        }
        when (section) {
            Section.RECOMMEND -> {
                recommendation.show(page)
            }
            Section.HISTORY, Section.FAVORITES -> {
                binding.libraryEmpty.isVisible = page.cards.isEmpty() && !page.loading
                binding.libraryEmpty.setText(
                    when {
                        page.error != null && section == Section.HISTORY -> R.string.library_history_error
                        page.error != null -> R.string.library_favorite_error
                        section == Section.HISTORY -> R.string.library_empty_history
                        else -> R.string.library_empty_favorites
                    },
                )
                libraryAdapter.submit(page.cards, onLibraryCommitted)
            }
            Section.SHORT, Section.COMIC, Section.AI,
            Section.RANKING, Section.RANKING_REAL, Section.RANKING_COMIC, Section.RANKING_AI ->
                (activeGrid.adapter as HomeRowAdapter).submit(page.cards)
            Section.SEARCH, Section.SETTINGS -> Unit
        }
        val status = when {
            section.isLibrary -> ""
            page.requestTimedOut -> page.error.orEmpty()
            page.error != null -> "加载失败：\${page.error}"
            page.cards.isEmpty() && page.loading -> "正在加载…"
            page.cards.isEmpty() -> "暂无内容，请重试"
            page.noNewCards && !page.loading && section.isBrowseFeed -> "暂时没有新内容，可重试"
            else -> (tabForSection(section) as android.widget.TextView).text
        }
        if (binding.homeStatus.text != status) binding.homeStatus.text = status
    }
}

internal fun cardForVideo(video: ShortVideo): CardItem? {
    val url = video.playUrls.firstOrNull { it.isNotBlank() }.orEmpty()
    if (url.isEmpty() && video.seriesId == null) return null
    return CardItem(video.id, video.description, video.authorName, video.coverUrl, url, video = video)
}

internal fun cardForSeries(series: SeriesSummary) =
    CardItem(series.id, series.title, "", series.coverUrl, series = series)

private val CARD_DIFF = object : DiffUtil.ItemCallback<CardItem>() {
    override fun areItemsTheSame(oldItem: CardItem, newItem: CardItem) =
        oldItem.id == newItem.id && (oldItem.liveRoom != null) == (newItem.liveRoom != null)
    override fun areContentsTheSame(oldItem: CardItem, newItem: CardItem) = oldItem == newItem
}

internal class VideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<VideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val card: HomeRowAdapter.Card) : RecyclerView.ViewHolder(card.root), CardCoverHolder {
        override fun loadPendingCover() = card.loadPendingContent()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val card = HomeRowAdapter.createCard(parent)
        card.root.layoutParams = RecyclerView.LayoutParams(
            parent.resources.designPoints(VIDEO_CARD_WIDTH_PT),
            parent.resources.designPoints(VIDEO_CARD_HEIGHT_PT),
        )
        return Holder(card)
    }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.card.bind(item)
        scheduleAttachedCover(holder)
        holder.itemView.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.card.recycle()
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.card.tile.animate().cancel()
        return !holder.itemView.hasTransientState()
    }
}

internal class AccountVideoAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<AccountVideoAdapter.Holder>() {
    private val differ = AsyncListDiffer(this, CARD_DIFF)
    private var latest = emptyList<CardItem>()
    fun submit(items: List<CardItem>) {
        if (latest == items) return
        latest = items.toList()
        differ.submitList(latest)
    }
    class Holder(val binding: ItemAccountVideoBinding) : RecyclerView.ViewHolder(binding.root), CardCoverHolder {
        val cover = CardCoverState(binding.cover)
        override fun loadPendingCover() = cover.load()
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemAccountVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)).also { holder ->
            configureCardFocus(holder.binding.root, holder.binding.tile)
        }
    override fun getItemCount() = differ.currentList.size
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = differ.currentList[position]
        holder.binding.title.text = item.title.ifBlank { "视频" }
        holder.binding.tile.setDuration(item.video?.durationMs)
        holder.cover.prepare(item.cover)
        scheduleAttachedCover(holder)
        applyCardFocus(holder.binding.tile, holder.binding.root.hasFocus(), animate = false)
        holder.binding.root.setOnClickListener {
            val index = holder.bindingAdapterPosition
            val shown = differ.currentList.getOrNull(index)
            val current = latest.getOrNull(index)
            if (index != RecyclerView.NO_POSITION && shown != null && current != null && CARD_DIFF.areItemsTheSame(shown, current)) onClick(index)
        }
    }
    override fun onViewRecycled(holder: Holder) {
        holder.cover.clear()
        applyCardFocus(holder.binding.tile, focused = false, animate = false)
        super.onViewRecycled(holder)
    }
    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.binding.tile.animate().cancel()
        return !holder.binding.root.hasTransientState()
    }
}

private val cardFocusInterpolator = android.view.animation.PathInterpolator(0.3f, 0.35f, 0.15f, 0.89f)

internal fun configureCardFocus(
    root: View,
    tile: View,
    showFocus: (Boolean, Boolean) -> Unit = { focused, animate -> applyCardFocus(tile, focused, animate) },
) {
    tile.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
        view.pivotX = (right - left) / 2f
        view.pivotY = (bottom - top).toFloat()
    }
    root.setOnFocusChangeListener { view, focused ->
        val behavior = view.contentGridScrollBehavior()
        if (behavior?.suppressFocusVisuals != true) {
            showFocus(focused, behavior?.isSinglePress != false)
        }
    }
}

internal fun applyCardFocus(tile: android.view.View, focused: Boolean, animate: Boolean) {
    val scale = if (focused) 1.05f else 1f
    val lift = if (focused) tile.resources.designPoints(16f).toFloat() else 0f
    tile.animate().cancel()
    if (animate) {
        tile.animate().scaleX(scale).scaleY(scale).translationZ(lift)
            .setInterpolator(cardFocusInterpolator)
            .setDuration(170).start()
    } else {
        tile.scaleX = scale
        tile.scaleY = scale
        tile.translationZ = lift
    }
}

internal fun formatVideoDuration(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%02d:%02d".format(seconds / 60, seconds % 60)
}
