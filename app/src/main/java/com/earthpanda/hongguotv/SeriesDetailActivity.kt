package com.earthpanda.hongguotv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.earthpanda.hongguotv.databinding.ActivitySeriesDetailBinding
import com.earthpanda.hongguotv.databinding.ItemSeriesHeaderBinding
import com.earthpanda.hongguotv.databinding.ItemSeriesPickerBinding
import com.earthpanda.hongguotv.databinding.ItemSeriesStatusBinding
import com.earthpanda.hongguotv.databinding.ViewSeriesShelfBinding
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesStart
import com.earthpanda.hongguotv.model.SeriesSummary
import com.earthpanda.hongguotv.model.ShortVideo
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SeriesDetailActivity : DesignPointsActivity() {
    internal companion object {
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_EPISODE_ID = "episode_id"
        private const val FOCUSED_EPISODE = "focused_episode"
        private const val FOCUSED_NUMBER = "focused_episode_number"
        private const val RELATED_SEEN = "related_seen"
        private const val EXTRA_FROM_HISTORY = "from_history"
        private const val EPISODE_COLUMNS = 10
        private const val EPISODES_PER_GROUP = 40
        private const val EPISODE_GAP = 24f
        private const val WARMUP_DELAY_MS = 220L

        fun intent(context: Context, seriesId: String, episodeId: String? = null, fromHistory: Boolean = false) =
            Intent(context, SeriesDetailActivity::class.java)
                .putExtra(EXTRA_SERIES_ID, seriesId)
                .putExtra(EXTRA_EPISODE_ID, episodeId)
                .putExtra(EXTRA_FROM_HISTORY, fromHistory)
    }

    private lateinit var binding: ActivitySeriesDetailBinding
    private val sections = SectionAdapter()
    private var statusMessage: Int? = null
    private var canRetry = false
    private var related = emptyList<SeriesSummary>()
    private var authorWorks = emptyList<SeriesSummary>()
    private var episodeStatus = ""
    private lateinit var loadingIndicator: PageLoadingIndicator
    private val content get() = (application as HongGuoTvApplication).container.content
    private val seriesPlayback get() = (application as HongGuoTvApplication).container.seriesPlayback
    private val library get() = (application as HongGuoTvApplication).container.library
    private val favoriteMenu by lazy { SeriesFavoriteMenu(this) }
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
    private var relatedSeen = false
    private var startupWarmup: EpisodeStartupWarmup.Request? = null
    private var warmupTarget: ShortVideo? = null
    private val startWarmup = Runnable {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val video = warmupTarget
            if (startupWarmup?.takeUnless { it.closed }?.itemId != video?.id) {
                clearStartupWarmup()
                if (video != null) startupWarmup = EpisodeStartupWarmup.Request(video, seriesPlayback, 0L)
            }
        }
    }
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
        loadingIndicator = PageLoadingIndicator(this)
        openedEpisode = savedInstanceState?.getString(FOCUSED_EPISODE)
            ?: intent.getStringExtra(EXTRA_EPISODE_ID)
        restoredNumber = savedInstanceState?.getInt(FOCUSED_NUMBER) ?: 0
        relatedSeen = savedInstanceState?.getBoolean(RELATED_SEEN) ?: false
        binding.seriesSections.apply {
            setNumColumns(1)
            setFocusScrollStrategy(VerticalGridView.FOCUS_SCROLL_ITEM)
            setItemViewCacheSize(EPISODES_PER_GROUP / EPISODE_COLUMNS + 2)
            itemAnimator = null
            adapter = sections
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    scheduleStartupWarmup()
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (!relatedSeen) updateRelatedHint()
                }
            })
        }
        loadSeries(seriesId)
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) sections.header()?.favorite?.refresh()
        preparePrimaryEpisode()
    }

    override fun onStop() {
        if (::binding.isInitialized) binding.seriesSections.removeCallbacks(startWarmup)
        warmupTarget = null
        clearStartupWarmup()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::binding.isInitialized) {
            focusedEpisodeNumber()?.let { outState.putInt(FOCUSED_NUMBER, it) }
            outState.putString(FOCUSED_EPISODE, openedEpisode)
            outState.putBoolean(RELATED_SEEN, relatedSeen)
        }
        super.onSaveInstanceState(outState)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized && event.keyCode == KeyEvent.KEYCODE_MENU &&
            favoriteMenu.handleKey(event, target = ::focusedShelfSeries)
        ) return true
        if (::binding.isInitialized && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 && moveBetweenSections(event.keyCode)
        ) return true
        return super.dispatchKeyEvent(event)
    }

    private fun moveBetweenSections(key: Int): Boolean {
        if (key != KeyEvent.KEYCODE_DPAD_UP && key != KeyEvent.KEYCODE_DPAD_DOWN) return false
        val grid = binding.seriesSections
        val view = grid.findFocus() ?: return false
        val holder = grid.findContainingViewHolder(view) ?: return false
        when (holder) {
            is HeaderHolder -> {
                if (key != KeyEvent.KEYCODE_DPAD_DOWN || episodeCount == 0 || canRetry) return false
                if (holder.binding.seriesSecondaryActions.isVisible && holder.binding.seriesActions.hasFocus()) return false
                if (groupCount > 1) focusGroup()
                else focusEpisode((primaryAction?.episode?.number ?: 1) - 1, smooth = true)
            }
            is PickerHolder -> {
                if (key == KeyEvent.KEYCODE_DPAD_UP && canRetry) return false
                if (key == KeyEvent.KEYCODE_DPAD_UP) focusHeader(smooth = true)
                else focusEpisode(activeGroup * EPISODES_PER_GROUP, smooth = true)
            }
            is EpisodeRowHolder -> {
                if (key != KeyEvent.KEYCODE_DPAD_UP || holder.rowIndex != 0) return false
                if (groupCount > 1) focusGroup()
                else if (!canRetry) focusHeader(smooth = true)
                else return false
            }
            else -> return false
        }
        return true
    }

    private val groupCount get() = if (episodeCount == 0) 0 else (episodeCount - 1) / EPISODES_PER_GROUP + 1

    private fun loadSeries(seriesId: String) {
        statusMessage = null
        canRetry = false
        sections.update()
        loadingIndicator.setLoading(true)
        lifecycleScope.launch {
            val loaded = try {
                seriesPlayback.loadDetail(seriesId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                statusMessage = R.string.series_load_error
                canRetry = true
                sections.update()
                sections.focus(Section.STATUS) { (it as StatusHolder).binding.seriesRetry.requestFocus() }
                return@launch
            } finally {
                loadingIndicator.setLoading(false)
            }
            detail = loaded
            episodes = loaded.episodes
            episodesByNumber = episodes.associateBy(SeriesEpisode::number)
            episodeCount = maxOf(loaded.summary.episodeCount, episodes.lastOrNull()?.number ?: 0)
            activeGroup = activeGroup.coerceAtMost((groupCount - 1).coerceAtLeast(0))
            if (episodes.none { it.playable } || loaded.episodeDirectoryUnavailable) {
                statusMessage = if (loaded.episodeDirectoryUnavailable) R.string.series_directory_unavailable
                    else R.string.series_no_episodes
            }
            canRetry = loaded.episodeDirectoryUnavailable
            updatePrimaryAction()
            sections.update()
            sections.refresh(Section.HEADER)
            sections.refresh(Section.PICKER)
            restoreFocus()
            launch { loadShelf(loaded, Section.RELATED) { content.relatedSeries(loaded) } }
            launch { loadShelf(loaded, Section.AUTHOR) { content.seriesAuthorWorks(loaded) } }
        }
    }

    private suspend fun loadShelf(loaded: SeriesDetail, section: Section, fetch: suspend () -> List<SeriesSummary>) {
        val series = try {
            fetch()
        } catch (_: IOException) {
            return
        }.filter { it.id != loaded.summary.id }.distinctBy(SeriesSummary::id)
        if (detail !== loaded) return
        if (section == Section.RELATED) related = series else authorWorks = series
        sections.update()
        sections.refresh(section)
        if (section == Section.AUTHOR) sections.header()?.updateAuthor()
        binding.root.doOnPreDraw { updateRelatedHint() }
    }

    private fun updateRelatedHint() {
        val cards = sections.shelf(Section.RELATED)?.binding?.shelfCards
        val visible = Rect()
        if (!relatedSeen && cards != null && cards.getGlobalVisibleRect(visible) &&
            visible.height() >= resources.designPoints(64f)
        ) relatedSeen = true
        binding.seriesRelatedHint.isVisible = related.isNotEmpty() && !relatedSeen
    }

    private fun focusShelf(section: Section) {
        sections.focus(section) { holder ->
            val grid = (holder as ShelfHolder).binding.shelfCards
            grid.setSelectedPosition(grid.selectedPosition.coerceAtLeast(0), ViewHolderTask {
                it.itemView.requestFocus()
            })
        }
    }

    private fun focusedShelfSeries(): Pair<View, SeriesSummary>? {
        val grid = binding.seriesSections
        val focused = grid.findFocus() ?: return null
        val shelf = grid.findContainingViewHolder(focused) as? ShelfHolder ?: return null
        val cards = shelf.binding.shelfCards
        val item = cards.findContainingViewHolder(focused) ?: return null
        val series = (cards.adapter as? ShelfAdapter)?.seriesAt(item.bindingAdapterPosition) ?: return null
        return focused to series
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
        this.episodeStatus = if (playable.size == 1 && episodeCount > 1) {
            episodeStatus + " · " + getString(R.string.series_only_one_playable, playable.single().number)
        } else {
            episodeStatus
        }
        sections.header()?.updatePlayback()
        sections.picker()?.binding?.seriesEpisodeStatus?.text = this.episodeStatus
        sections.refresh(Section.EPISODES)
        preparePrimaryEpisode()
    }

    private fun restoreFocus() {
        val number = restoredNumber.takeIf { it in 1..episodeCount }
            ?: episodes.firstOrNull { it.video.id == openedEpisode }?.number
        restoredNumber = 0
        if (number != null) {
            focusEpisode(number - 1)
        } else {
            displayGroup(((primaryAction?.episode?.number ?: 1) - 1) / EPISODES_PER_GROUP)
            focusHeader()
        }
    }

    private fun focusHeader(smooth: Boolean = false) {
        sections.focus(Section.HEADER, smooth = smooth) {
            val header = (it as HeaderHolder).binding
            (if (header.seriesPlay.isVisible) header.seriesPlay else header.seriesFavorite).requestFocus()
        }
    }

    private fun focusEpisode(position: Int, smooth: Boolean = false) {
        if (position !in 0 until episodeCount) return
        displayGroup(position / EPISODES_PER_GROUP)
        val inGroup = position % EPISODES_PER_GROUP
        sections.focus(Section.EPISODES, inGroup / EPISODE_COLUMNS, smooth) {
            (it as EpisodeRowHolder).buttons[inGroup % EPISODE_COLUMNS].requestFocus()
        }
    }

    private fun focusGroup() {
        sections.focus(Section.PICKER, smooth = true) { holder ->
            val grid = (holder as PickerHolder).binding.seriesGroups
            grid.setSelectedPosition(activeGroup, ViewHolderTask { it.itemView.requestFocus() })
        }
    }

    private fun displayGroup(group: Int) {
        if (group == activeGroup) return
        val previous = activeGroup
        activeGroup = group
        sections.picker()?.select(previous, group)
        sections.update()
        sections.refresh(Section.EPISODES)
    }

    private fun focusedEpisodeNumber(): Int? {
        val grid = binding.seriesSections
        val focused = grid.findFocus() ?: return null
        val row = grid.findContainingViewHolder(focused) as? EpisodeRowHolder ?: return null
        return row.numberFor(focused)
    }

    private fun play(episode: SeriesEpisode, fromEpisode: Boolean) {
        val seriesId = detail?.summary?.id ?: return
        if (!episode.playable) return
        openedEpisode = episode.video.id.takeIf { fromEpisode }
        binding.seriesSections.removeCallbacks(startWarmup)
        val pending = warmupTarget
        warmupTarget = null
        val warmed = startupWarmup?.takeIf { it.itemId == episode.video.id && !it.closed }
        if (warmed != null) {
            startupWarmup = null
        }
        clearStartupWarmup()
        val request = warmed ?: pending?.takeIf { it.id == episode.video.id }?.let {
            EpisodeStartupWarmup.Request(it, seriesPlayback, WARMUP_DELAY_MS)
        }
        request?.let(EpisodeStartupWarmup::offer)
        playerLauncher.launch(TvPlayerActivity.seriesIntent(this, seriesId, episode.video.id))
    }

    private fun preparePrimaryEpisode() {
        if (!::binding.isInitialized) return
        val focused = focusedEpisodeNumber()?.let(episodesByNumber::get)
        prepareStartupEpisode(focused ?: primaryAction?.episode)
    }

    private fun prepareStartupEpisode(episode: SeriesEpisode?) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        warmupTarget = episode?.takeIf(SeriesEpisode::playable)?.video
        scheduleStartupWarmup()
    }

    private fun scheduleStartupWarmup() {
        val grid = binding.seriesSections
        grid.removeCallbacks(startWarmup)
        val current = startupWarmup?.takeUnless { it.closed }?.itemId
        if (grid.scrollState == RecyclerView.SCROLL_STATE_IDLE && current != warmupTarget?.id) {
            grid.postDelayed(startWarmup, WARMUP_DELAY_MS)
        }
    }

    private fun clearStartupWarmup() {
        startupWarmup?.close()
        startupWarmup = null
    }

    private enum class Section { HEADER, STATUS, PICKER, EPISODES, RELATED, AUTHOR }

    private data class Row(val section: Section, val index: Int = 0)

    private inner class SectionAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows = emptyList<Row>()

        init {
            setHasStableIds(true)
        }

        fun update() {
            val next = buildList {
                if (detail != null) add(Row(Section.HEADER))
                if (statusMessage != null) add(Row(Section.STATUS))
                if (episodeCount > 0) {
                    add(Row(Section.PICKER))
                    val groupSize = minOf(EPISODES_PER_GROUP, episodeCount - activeGroup * EPISODES_PER_GROUP)
                    repeat((groupSize + EPISODE_COLUMNS - 1) / EPISODE_COLUMNS) { add(Row(Section.EPISODES, it)) }
                }
                if (related.isNotEmpty()) add(Row(Section.RELATED))
                if (authorWorks.isNotEmpty()) add(Row(Section.AUTHOR))
            }
            if (rows == next) return
            val previous = rows
            rows = next
            DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(old: Int, new: Int) = previous[old] == next[new]
                override fun areContentsTheSame(old: Int, new: Int) = true
            }, false).dispatchUpdatesTo(this)
        }

        fun refresh(section: Section) {
            rows.forEachIndexed { position, row -> if (row.section == section) notifyItemChanged(position) }
        }

        fun focus(
            section: Section,
            index: Int = 0,
            smooth: Boolean = false,
            action: (RecyclerView.ViewHolder) -> Unit,
        ) {
            val position = rows.indexOf(Row(section, index))
            if (position == -1) return
            val grid = binding.seriesSections
            val task = ViewHolderTask { action(it) }
            if (smooth) {
                val attached = grid.findViewHolderForAdapterPosition(position)
                if (attached != null) action(attached)
                else grid.setSelectedPositionSmooth(position, task)
            } else {
                grid.setSelectedPosition(position, task)
            }
        }

        private fun holder(section: Section) = binding.seriesSections.findViewHolderForItemId(rowId(Row(section)))
        fun header() = holder(Section.HEADER) as? HeaderHolder
        fun picker() = holder(Section.PICKER) as? PickerHolder
        fun shelf(section: Section) = holder(section) as? ShelfHolder

        private fun rowId(row: Row) = (row.section.ordinal.toLong() shl 32) + row.index
        override fun getItemId(position: Int) = rowId(rows[position])
        override fun getItemViewType(position: Int) = rows[position].section.ordinal
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (Section.entries[viewType]) {
                Section.HEADER -> HeaderHolder(ItemSeriesHeaderBinding.inflate(layoutInflater, parent, false))
                Section.STATUS -> StatusHolder(ItemSeriesStatusBinding.inflate(layoutInflater, parent, false))
                Section.PICKER -> PickerHolder(ItemSeriesPickerBinding.inflate(layoutInflater, parent, false))
                Section.EPISODES -> EpisodeRowHolder(LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    setPadding(0, resources.designPoints(EPISODE_GAP), 0, 0)
                })
                Section.RELATED, Section.AUTHOR -> ShelfHolder(ViewSeriesShelfBinding.inflate(layoutInflater, parent, false))
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            val top = when (row.section) {
                Section.HEADER, Section.EPISODES -> 0f
                Section.STATUS -> EPISODE_GAP
                else -> 56f
            }
            (holder.itemView.layoutParams as ViewGroup.MarginLayoutParams).topMargin = resources.designPoints(top)
            when (holder) {
                is HeaderHolder -> holder.bind(requireNotNull(detail))
                is PickerHolder -> holder.bind()
                is EpisodeRowHolder -> holder.bind(row.index)
                is StatusHolder -> holder.bind()
                is ShelfHolder -> holder.bind(row.section)
            }
        }
    }

    private inner class HeaderHolder(val binding: ItemSeriesHeaderBinding) : RecyclerView.ViewHolder(binding.root) {
        val favorite = SeriesFavoriteButton(this@SeriesDetailActivity, binding.seriesFavorite)

        init {
            binding.seriesPlay.setOnClickListener { primaryAction?.episode?.let { play(it, fromEpisode = false) } }
            binding.seriesPlay.setOnFocusChangeListener { _, focused -> if (focused) preparePrimaryEpisode() }
            binding.seriesRemoveHistory.setOnClickListener { detail?.summary?.id?.let(::confirmHistoryRemoval) }
            binding.seriesAuthorAction.setOnClickListener { focusShelf(Section.AUTHOR) }
        }

        fun bind(detail: SeriesDetail) {
            val summary = detail.summary
            binding.seriesTitle.text = summary.title
            binding.seriesSynopsis.text = detail.synopsis
            binding.seriesSynopsis.isVisible = detail.synopsis.isNotBlank()
            binding.seriesCount.text = (listOf(getString(R.string.series_episode_count, summary.episodeCount)) +
                detail.tags).joinToString(" · ")
            binding.seriesRecord.text = detail.recordNumber
            binding.seriesRecord.isVisible = detail.recordNumber.isNotBlank()
            CardImageLoader.loadCover(binding.seriesCover, summary.coverUrl)
            favorite.bind(summary)
            binding.seriesRemoveHistory.isVisible = intent.getBooleanExtra(EXTRA_FROM_HISTORY, false)
            updateAuthor()
            updatePlayback()
        }

        fun updateAuthor() {
            val hasAuthor = authorWorks.isNotEmpty()
            binding.seriesAuthorAction.isVisible = hasAuthor
            binding.seriesSecondaryActions.isVisible = hasAuthor || binding.seriesRemoveHistory.isVisible
            val margins = binding.seriesRemoveHistory.layoutParams as ViewGroup.MarginLayoutParams
            val start = if (hasAuthor) resources.designPoints(24f) else 0
            if (margins.marginStart != start) {
                margins.marginStart = start
                binding.seriesRemoveHistory.layoutParams = margins
            }
        }

        fun updatePlayback() {
            val action = primaryAction
            binding.seriesPlay.isVisible = action != null
            if (action == null) return
            val label = when (action.kind) {
                SeriesStart.Kind.PLAY -> R.string.series_play_episode
                SeriesStart.Kind.RESUME -> R.string.series_resume_episode
                SeriesStart.Kind.NEXT -> R.string.series_next_episode
                SeriesStart.Kind.REPLAY -> R.string.series_replay_episode
            }
            binding.seriesPlay.text = getString(label, action.episode.number)
        }
    }

    private inner class StatusHolder(val binding: ItemSeriesStatusBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.seriesRetry.setOnClickListener {
                intent.getStringExtra(EXTRA_SERIES_ID)?.let(::loadSeries)
            }
        }

        fun bind() {
            val message = statusMessage
            binding.seriesStatus.isVisible = message != null
            if (message != null) binding.seriesStatus.setText(message)
            binding.seriesRetry.isVisible = canRetry
        }
    }

    private inner class PickerHolder(val binding: ItemSeriesPickerBinding) : RecyclerView.ViewHolder(binding.root) {
        private val groups = GroupAdapter()

        init {
            binding.seriesGroups.apply {
                setNumRows(1)
                setRowHeight(resources.designPoints(54f))
                setHorizontalSpacing(resources.designPoints(EPISODE_GAP))
                setWindowAlignment(HorizontalGridView.WINDOW_ALIGN_LOW_EDGE)
                itemAnimator = null
                adapter = groups
            }
        }

        fun bind() {
            binding.seriesEpisodeStatus.text = episodeStatus
            val grid = binding.seriesGroups
            grid.isVisible = groupCount > 1
            groups.update(episodeCount)
            if (grid.isVisible && !grid.hasFocus()) grid.setSelectedPosition(activeGroup)
        }

        fun select(previous: Int, current: Int) {
            val grid = binding.seriesGroups
            grid.findViewHolderForAdapterPosition(previous)?.itemView?.isSelected = false
            grid.findViewHolderForAdapterPosition(current)?.itemView?.isSelected = true
            if (grid.isVisible && !grid.hasFocus()) grid.setSelectedPosition(current)
        }
    }

    private class GroupHolder(val tab: TextView) : RecyclerView.ViewHolder(tab)

    private inner class GroupAdapter : RecyclerView.Adapter<GroupHolder>() {
        private var totalEpisodes = 0

        fun update(total: Int) {
            if (total == totalEpisodes) return
            totalEpisodes = total
            notifyDataSetChanged()
        }

        override fun getItemCount() = if (totalEpisodes > 0) (totalEpisodes - 1) / EPISODES_PER_GROUP + 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
            val tab = layoutInflater.inflate(R.layout.item_series_group, parent, false) as TextView
            val holder = GroupHolder(tab)
            tab.setOnFocusChangeListener { _, focused ->
                if (focused) tab.post {
                    val position = holder.bindingAdapterPosition
                    if (tab.hasFocus() && position != RecyclerView.NO_POSITION) displayGroup(position)
                }
            }
            tab.setOnClickListener {
                val position = holder.bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) focusEpisode(position * EPISODES_PER_GROUP, smooth = true)
            }
            return holder
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            val start = position * EPISODES_PER_GROUP + 1
            val end = minOf(start + EPISODES_PER_GROUP - 1, totalEpisodes)
            holder.tab.text = getString(R.string.series_episode_span, start, end)
            holder.tab.contentDescription = getString(R.string.series_group_label, start, end)
            holder.tab.isSelected = position == activeGroup
        }
    }

    private inner class EpisodeRowHolder(row: LinearLayout) : RecyclerView.ViewHolder(row) {
        var rowIndex = 0
            private set
        private var firstNumber = 0
        val buttons = List(EPISODE_COLUMNS) { column ->
            (layoutInflater.inflate(R.layout.item_series_episode, row, false) as TextView).apply {
                val height = layoutParams.height
                row.addView(this, LinearLayout.LayoutParams(0, height, 1f).apply {
                    if (column > 0) marginStart = resources.designPoints(EPISODE_GAP)
                })
                setOnFocusChangeListener { _, focused ->
                    if (focused) prepareStartupEpisode(episodesByNumber[firstNumber + column])
                }
                setOnClickListener {
                    val number = firstNumber + column
                    val episode = episodesByNumber[number]
                    if (episode?.playable == true) play(episode, fromEpisode = true)
                    else Toast.makeText(
                        this@SeriesDetailActivity,
                        getString(R.string.series_episode_unavailable, number),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        fun numberFor(view: View): Int? = buttons.indexOf(view).takeIf { it >= 0 }?.let { firstNumber + it }

        fun bind(index: Int) {
            rowIndex = index
            firstNumber = activeGroup * EPISODES_PER_GROUP + index * EPISODE_COLUMNS + 1
            buttons.forEachIndexed { column, button ->
                val number = firstNumber + column
                button.visibility = if (number <= episodeCount) View.VISIBLE else View.INVISIBLE
                val episode = episodesByNumber[number]
                val id = episode?.video?.id
                val label = when {
                    episode?.playable != true -> R.string.series_episode_unavailable
                    id == currentEpisode -> R.string.series_episode_current
                    progress.containsKey(id) -> R.string.series_episode_watched
                    else -> R.string.series_episode_label
                }
                button.text = number.toString()
                button.contentDescription = getString(label, number)
                button.isSelected = id != null && id == currentEpisode
                button.isActivated = episode?.playable != true
            }
        }
    }

    private inner class ShelfHolder(val binding: ViewSeriesShelfBinding) : RecyclerView.ViewHolder(binding.root) {
        private var shown = emptyList<SeriesSummary>()

        init {
            binding.shelfCards.apply {
                setNumRows(1)
                setRowHeight(resources.designPoints(VIDEO_CARD_HEIGHT_PT))
                setHorizontalSpacing(resources.designPoints(VIDEO_CARD_GAP_PT))
                setHasFixedSize(true)
                itemAnimator = null
            }
        }

        fun bind(section: Section) {
            val series = if (section == Section.RELATED) related else authorWorks
            binding.shelfTitle.text = if (section == Section.RELATED) {
                getString(R.string.series_related) + " · " + getString(R.string.series_seasons_count, series.size)
            } else getString(R.string.series_author_works)
            if (shown != series) {
                shown = series
                binding.shelfCards.adapter = ShelfAdapter(series) {
                    startActivity(intent(this@SeriesDetailActivity, it.id))
                }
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

        fun seriesAt(position: Int): SeriesSummary? = series.getOrNull(position)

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
