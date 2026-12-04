package com.earthpanda.hongguotv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.earthpanda.hongguotv.databinding.ActivitySeriesDetailBinding
import com.earthpanda.hongguotv.databinding.ItemSeriesEpisodeBinding
import com.earthpanda.hongguotv.databinding.ViewSeriesShelfBinding
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesStart
import com.earthpanda.hongguotv.model.SeriesSummary
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SeriesDetailActivity : DesignPointsActivity() {
    internal companion object {
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_EPISODE_ID = "episode_id"
        private const val FOCUSED_EPISODE = "focused_episode"
        private const val FOCUSED_NUMBER = "focused_episode_number"
        private const val EXTRA_FROM_HISTORY = "from_history"
        private const val EPISODE_COLUMNS = 10
        private const val EPISODES_PER_GROUP = 40
        private const val EPISODE_ROW_HEIGHT = 78f
        private const val EPISODE_ROW_GAP = 24f

        fun intent(context: Context, seriesId: String, episodeId: String? = null, fromHistory: Boolean = false) =
            Intent(context, SeriesDetailActivity::class.java)
                .putExtra(EXTRA_SERIES_ID, seriesId)
                .putExtra(EXTRA_EPISODE_ID, episodeId)
                .putExtra(EXTRA_FROM_HISTORY, fromHistory)
    }

    private lateinit var binding: ActivitySeriesDetailBinding
    private lateinit var loadingIndicator: PageLoadingIndicator
    private val content get() = (application as HongGuoTvApplication).container.content
    private val seriesPlayback get() = (application as HongGuoTvApplication).container.seriesPlayback
    private val library get() = (application as HongGuoTvApplication).container.library
    private var detail: SeriesDetail? = null
    private var episodes = emptyList<SeriesEpisode>()
    private var episodesByNumber = emptyMap<Int, SeriesEpisode>()
    private var episodeCount = 0
    private var restoredNumber = 0
    private var primaryAction: SeriesStart? = null
    private var openedEpisode: String? = null
    private var activeGroup = 0
    private var currentEpisode: String? = null
    private var progress = emptyMap<String, PlaybackProgress>()
    private var startupWarmup: EpisodeStartupWarmup.Request? = null
    private val playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringExtra(EXTRA_EPISODE_ID)?.let {
            currentEpisode = it
            openedEpisode = it
        }
        lifecycleScope.launch {
            updatePrimaryAction()
            restoreFocus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val seriesId = intent.getStringExtra(EXTRA_SERIES_ID)
        if (seriesId.isNullOrBlank()) {
            finish()
            return
        }
        binding = ActivitySeriesDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        loadingIndicator = PageLoadingIndicator(this, binding.seriesStatus, followStatusLoading = false)
        openedEpisode = savedInstanceState?.getString(FOCUSED_EPISODE)
            ?: intent.getStringExtra(EXTRA_EPISODE_ID)
        restoredNumber = savedInstanceState?.getInt(FOCUSED_NUMBER) ?: 0
        binding.seriesEpisodes.apply {
            setNumColumns(EPISODE_COLUMNS)
            val gap = resources.designPoints(24f)
            val width = resources.displayMetrics.widthPixels - resources.designPoints(40f) * 2
            setColumnWidth((width - gap * (EPISODE_COLUMNS - 1)) / EPISODE_COLUMNS)
            setHorizontalSpacing(gap)
            setVerticalSpacing(resources.designPoints(EPISODE_ROW_GAP))
            itemAnimator = null
        }
        binding.seriesPlay.setOnClickListener { primaryAction?.episode?.let { play(it, fromEpisode = false) } }
        binding.seriesPlay.setOnFocusChangeListener { _, focused ->
            if (focused) preparePrimaryEpisode()
        }
        binding.seriesFavorite.setOnClickListener {
            val series = detail?.summary ?: return@setOnClickListener
            library.setFavorite(series, !library.isFavorite(series.id))
            renderFavorite()
        }
        binding.seriesRemoveHistory.setOnClickListener { confirmHistoryRemoval(seriesId) }
        binding.seriesRelatedAction.setOnClickListener { focusShelf(binding.seriesRelated.shelfCards) }
        binding.seriesAuthorAction.setOnClickListener { focusShelf(binding.seriesAuthorWorks.shelfCards) }
        binding.seriesRetry.setOnClickListener { loadSeries(seriesId) }
        loadSeries(seriesId)
    }

    override fun onResume() {
        super.onResume()
        preparePrimaryEpisode()
    }

    override fun onStop() {
        clearStartupWarmup()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::binding.isInitialized) {
            if (binding.seriesEpisodes.hasFocus() && binding.seriesEpisodes.selectedPosition >= 0) {
                val number = activeGroup * EPISODES_PER_GROUP + binding.seriesEpisodes.selectedPosition + 1
                outState.putInt(FOCUSED_NUMBER, number)
            }
            outState.putString(FOCUSED_EPISODE, openedEpisode)
        }
        super.onSaveInstanceState(outState)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized && binding.seriesActions.hasFocus() && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0
        ) {
            if (binding.seriesGroups.isVisible && binding.seriesGroupTabs.getChildAt(activeGroup).requestFocus()) {
                return true
            }
            if (episodeCount > 0) {
                focusEpisode((primaryAction?.episode?.number ?: 1) - 1)
                return true
            }
        }
        if (::binding.isInitialized && binding.seriesGroups.hasFocus() && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0
        ) {
            focusEpisode(activeGroup * EPISODES_PER_GROUP)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun loadSeries(seriesId: String) {
        binding.seriesRetry.isVisible = false
        binding.seriesStatus.isVisible = false
        loadingIndicator.setLoading(true)
        lifecycleScope.launch {
            val loaded = try {
                seriesPlayback.loadDetail(seriesId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                binding.seriesStatus.isVisible = true
                binding.seriesStatus.setText(R.string.series_load_error)
                binding.seriesRetry.isVisible = true
                binding.seriesRetry.requestFocus()
                return@launch
            } finally {
                loadingIndicator.setLoading(false)
            }
            detail = loaded
            episodes = loaded.episodes
            episodesByNumber = episodes.associateBy(SeriesEpisode::number)
            episodeCount = maxOf(loaded.summary.episodeCount, episodes.lastOrNull()?.number ?: 0)
            binding.seriesTitle.text = loaded.summary.title
            binding.seriesSynopsis.text = loaded.synopsis
            binding.seriesSynopsis.isVisible = loaded.synopsis.isNotBlank()
            binding.seriesCount.text = (listOf(getString(R.string.series_episode_count, loaded.summary.episodeCount)) +
                loaded.tags).joinToString(" · ")
            binding.seriesRecord.text = loaded.recordNumber
            binding.seriesRecord.isVisible = loaded.recordNumber.isNotBlank()
            CardImageLoader.loadCover(binding.seriesCover, loaded.summary.coverUrl)
            binding.seriesHeader.isVisible = true
            binding.seriesRemoveHistory.isVisible = intent.getBooleanExtra(EXTRA_FROM_HISTORY, false)
            renderFavorite()
            binding.seriesEpisodes.isVisible = episodeCount > 0
            binding.seriesEpisodeHeading.isVisible = episodeCount > 0
            setupGroups()
            binding.seriesStatus.isVisible = episodes.none { it.playable }
            binding.seriesStatus.setText(
                if (loaded.episodeDirectoryUnavailable) R.string.series_directory_unavailable else R.string.series_no_episodes,
            )
            binding.seriesRetry.isVisible = loaded.episodeDirectoryUnavailable
            updatePrimaryAction()
            restoreFocus()
            launch {
                loadShelf(binding.seriesRelated, binding.seriesRelatedAction, R.string.series_related) {
                    content.relatedSeries(loaded)
                }
            }
            launch {
                loadShelf(binding.seriesAuthorWorks, binding.seriesAuthorAction, R.string.series_author_works) {
                    content.seriesAuthorWorks(loaded)
                }
            }
        }
    }

    private suspend fun loadShelf(
        shelf: ViewSeriesShelfBinding,
        action: TextView,
        title: Int,
        fetch: suspend () -> List<SeriesSummary>,
    ) {
        val series = try {
            fetch()
        } catch (_: IOException) {
            return
        }.filter { it.id != detail?.summary?.id }.distinctBy(SeriesSummary::id)
        if (series.isEmpty()) return

        shelf.shelfTitle.text = if (title == R.string.series_related) {
            getString(title) + " · " + getString(R.string.series_seasons_count, series.size)
        } else {
            getString(title)
        }
        shelf.shelfCards.apply {
            setNumRows(1)
            setRowHeight(resources.designPoints(VIDEO_CARD_HEIGHT_PT))
            setHorizontalSpacing(resources.designPoints(VIDEO_CARD_GAP_PT))
            setHasFixedSize(true)
            itemAnimator = null
            adapter = ShelfAdapter(series) { startActivity(intent(this@SeriesDetailActivity, it.id)) }
        }
        shelf.root.isVisible = true
        action.isVisible = true
    }

    private fun focusShelf(grid: HorizontalGridView) {
        grid.setSelectedPosition(grid.selectedPosition.coerceAtLeast(0), ViewHolderTask {
            it.itemView.requestFocus()
        })
    }

    private fun renderFavorite() {
        val series = detail?.summary ?: return
        binding.seriesFavorite.setText(
            if (library.isFavorite(series.id)) R.string.library_unfavorite else R.string.library_favorite,
        )
    }

    private fun confirmHistoryRemoval(seriesId: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.library_remove_history)
            .setMessage(R.string.library_remove_history_hint)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.library_remove) { _, _ ->
                library.removeHistory(seriesId)
                finish()
            }
            .show()
    }

    private suspend fun updatePrimaryAction() {
        val state = seriesPlayback.watchState(episodes)
        progress = state.progress
        if (currentEpisode == null) currentEpisode = progress.maxByOrNull { it.value.updatedAtMs }?.key
        primaryAction = state.start
        val watchedNumber = episodes.firstOrNull { it.video.id == currentEpisode }?.number
        val episodeStatus = if (watchedNumber != null) {
            getString(R.string.series_episode_now, watchedNumber, episodeCount)
        } else {
            getString(R.string.series_episode_count, episodeCount)
        }
        val playable = episodes.filter(SeriesEpisode::playable)
        binding.seriesEpisodeStatus.text = if (playable.size == 1 && episodeCount > 1) {
            episodeStatus + " · " + getString(R.string.series_only_one_playable, playable.single().number)
        } else {
            episodeStatus
        }
        binding.seriesPlay.isVisible = primaryAction != null
        primaryAction?.let { action ->
            val label = when (action.kind) {
                SeriesStart.Kind.PLAY -> R.string.series_play_episode
                SeriesStart.Kind.RESUME -> R.string.series_resume_episode
                SeriesStart.Kind.NEXT -> R.string.series_next_episode
                SeriesStart.Kind.REPLAY -> R.string.series_replay_episode
            }
            binding.seriesPlay.text = getString(label, action.episode.number)
        }
        preparePrimaryEpisode()
    }

    private fun restoreFocus() {
        val number = restoredNumber.takeIf { it in 1..episodeCount }
            ?: episodes.firstOrNull { it.video.id == openedEpisode }?.number
        restoredNumber = 0
        if (number != null) {
            val position = number - 1
            displayGroup(position / EPISODES_PER_GROUP)
            focusEpisode(position)
        } else {
            displayGroup(0)
            if (binding.seriesPlay.isVisible) binding.seriesPlay.requestFocus()
            else binding.seriesFavorite.requestFocus()
        }
    }

    private fun focusEpisode(position: Int) {
        val group = position / EPISODES_PER_GROUP
        if (group != activeGroup || binding.seriesEpisodes.adapter == null) displayGroup(group)
        binding.seriesEpisodes.requestFocus()
        binding.seriesEpisodes.setSelectedPosition(position % EPISODES_PER_GROUP, ViewHolderTask { holder ->
            holder.itemView.requestFocus()
        })
    }

    private fun setupGroups() {
        binding.seriesGroups.isVisible = episodeCount > EPISODES_PER_GROUP
        binding.seriesGroupTabs.removeAllViews()
        if (!binding.seriesGroups.isVisible) return
        val focusUpId = if (episodes.any { it.playable }) R.id.series_play else R.id.series_favorite
        for (start in 0 until episodeCount step EPISODES_PER_GROUP) {
            val index = start / EPISODES_PER_GROUP
            val end = start + minOf(EPISODES_PER_GROUP, episodeCount - start)
            val tab = layoutInflater.inflate(R.layout.item_series_group, binding.seriesGroupTabs, false) as TextView
            tab.id = View.generateViewId()
            tab.text = getString(R.string.series_episode_span, start + 1, end)
            tab.contentDescription = getString(R.string.series_group_label, start + 1, end)
            tab.nextFocusUpId = focusUpId
            tab.setOnFocusChangeListener { _, focused ->
                if (focused && activeGroup != index) displayGroup(index)
            }
            tab.setOnClickListener { focusEpisode(index * EPISODES_PER_GROUP) }
            binding.seriesGroupTabs.addView(tab)
        }
    }

    private fun displayGroup(group: Int) {
        activeGroup = group
        for (index in 0 until binding.seriesGroupTabs.childCount) {
            binding.seriesGroupTabs.getChildAt(index).isSelected = index == group
        }
        val start = group * EPISODES_PER_GROUP
        val size = minOf(EPISODES_PER_GROUP, episodeCount - start)
        val focusUp = when {
            binding.seriesGroups.isVisible -> binding.seriesGroupTabs.getChildAt(group).id
            binding.seriesPlay.isVisible -> R.id.series_play
            else -> R.id.series_favorite
        }
        binding.seriesEpisodes.adapter = EpisodeAdapter(
            start, size, episodesByNumber, focusUp, currentEpisode, progress.keys, ::prepareStartupEpisode,
        ) { number, episode ->
            if (episode?.playable == true) {
                play(episode, fromEpisode = true)
            } else {
                Toast.makeText(this, getString(R.string.series_episode_unavailable, number), Toast.LENGTH_SHORT).show()
            }
        }
        val rows = (size + EPISODE_COLUMNS - 1) / EPISODE_COLUMNS
        val gridHeight = rows * resources.designPoints(EPISODE_ROW_HEIGHT) +
            (rows - 1).coerceAtLeast(0) * resources.designPoints(EPISODE_ROW_GAP)
        if (binding.seriesEpisodes.layoutParams.height != gridHeight) {
            binding.seriesEpisodes.layoutParams = binding.seriesEpisodes.layoutParams.apply { height = gridHeight }
        }
        if (size > 0) binding.seriesEpisodes.setSelectedPosition(0)
    }

    private fun play(episode: SeriesEpisode, fromEpisode: Boolean) {
        val seriesId = detail?.summary?.id ?: return
        if (!episode.playable) return
        openedEpisode = episode.video.id.takeIf { fromEpisode }
        startupWarmup?.takeIf { it.itemId == episode.video.id && !it.closed }?.let {
            startupWarmup = null
            EpisodeStartupWarmup.offer(it)
        }
        clearStartupWarmup()
        playerLauncher.launch(TvPlayerActivity.seriesIntent(this, seriesId, episode.video.id))
    }

    private fun preparePrimaryEpisode() {
        if (!::binding.isInitialized) return
        val grid = binding.seriesEpisodes
        val focused = if (grid.hasFocus() && grid.selectedPosition >= 0) {
            episodesByNumber[activeGroup * EPISODES_PER_GROUP + grid.selectedPosition + 1]
        } else null
        prepareStartupEpisode(focused ?: primaryAction?.episode)
    }

    private fun prepareStartupEpisode(episode: SeriesEpisode?) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val video = episode?.takeIf(SeriesEpisode::playable)?.video
        if (startupWarmup?.let { !it.closed && it.itemId == video?.id } == true) return
        clearStartupWarmup()
        if (video != null) startupWarmup = EpisodeStartupWarmup.Request(video, seriesPlayback, 220L)
    }

    private fun clearStartupWarmup() {
        startupWarmup?.close()
        startupWarmup = null
    }

    private class EpisodeAdapter(
        private val start: Int,
        private val size: Int,
        private val episodes: Map<Int, SeriesEpisode>,
        private val focusUpId: Int,
        private val currentEpisode: String?,
        private val watchedEpisodes: Set<String>,
        private val onFocus: (SeriesEpisode?) -> Unit,
        private val onClick: (Int, SeriesEpisode?) -> Unit,
    ) : RecyclerView.Adapter<EpisodeAdapter.Holder>() {
        class Holder(val binding: ItemSeriesEpisodeBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemSeriesEpisodeBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val number = start + position + 1
            val episode = episodes[number]
            val id = episode?.video?.id
            with(holder.binding.root) {
                val label = when {
                    episode?.playable != true -> R.string.series_episode_unavailable
                    id == currentEpisode -> R.string.series_episode_current
                    id in watchedEpisodes -> R.string.series_episode_watched
                    else -> R.string.series_episode_label
                }
                text = number.toString()
                contentDescription = context.getString(label, number)
                isSelected = id != null && id == currentEpisode
                isActivated = episode?.playable != true
                nextFocusUpId = if (position < EPISODE_COLUMNS) focusUpId else View.NO_ID
                setOnFocusChangeListener { _, focused -> if (focused) onFocus(episode) }
                setOnClickListener { onClick(number, episode) }
            }
        }
    }

    private class ShelfAdapter(
        private val series: List<SeriesSummary>,
        private val onClick: (SeriesSummary) -> Unit,
    ) : RecyclerView.Adapter<ShelfAdapter.Holder>() {
        class Holder(val card: HomeRowAdapter.Card) : RecyclerView.ViewHolder(card.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = HomeRowAdapter.createCard(parent)
            card.root.layoutParams = RecyclerView.LayoutParams(
                parent.resources.designPoints(VIDEO_CARD_WIDTH_PT),
                parent.resources.designPoints(VIDEO_CARD_HEIGHT_PT),
            )
            return Holder(card)
        }

        override fun getItemCount() = series.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = series[position]
            holder.card.bind(CardItem(item.id, item.title, "", item.coverUrl, series = item))
            holder.card.loadPendingContent()
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.card.recycle()
            super.onViewRecycled(holder)
        }
    }
}
