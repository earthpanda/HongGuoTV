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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.earthpanda.hongguotv.databinding.ActivitySeriesDetailBinding
import com.earthpanda.hongguotv.databinding.ItemSeriesEpisodeBinding
import com.earthpanda.hongguotv.model.PlaybackProgress
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesStart
import com.earthpanda.hongguotv.model.chooseSeriesStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SeriesDetailActivity : DesignPointsActivity() {
    internal companion object {
        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_EPISODE_ID = "episode_id"
        private const val FOCUSED_EPISODE = "focused_episode"
        private const val EXTRA_FROM_HISTORY = "from_history"
        private const val EPISODE_COLUMNS = 8
        private const val EPISODES_PER_GROUP = 20

        fun intent(context: Context, seriesId: String, episodeId: String? = null, fromHistory: Boolean = false) =
            Intent(context, SeriesDetailActivity::class.java)
                .putExtra(EXTRA_SERIES_ID, seriesId)
                .putExtra(EXTRA_EPISODE_ID, episodeId)
                .putExtra(EXTRA_FROM_HISTORY, fromHistory)
    }

    private lateinit var binding: ActivitySeriesDetailBinding
    private val content get() = (application as HongGuoTvApplication).container.content
    private val library get() = (application as HongGuoTvApplication).container.library
    private var detail: SeriesDetail? = null
    private var episodes = emptyList<SeriesEpisode>()
    private var primaryAction: SeriesStart? = null
    private var openedEpisode: String? = null
    private var activeGroup = 0
    private var currentEpisode: String? = null
    private var progress = emptyMap<String, PlaybackProgress>()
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
        openedEpisode = savedInstanceState?.getString(FOCUSED_EPISODE)
            ?: intent.getStringExtra(EXTRA_EPISODE_ID)
        binding.seriesEpisodes.apply {
            setNumColumns(EPISODE_COLUMNS)
            setColumnWidth(resources.designPoints(196f))
            setHorizontalSpacing(resources.designPoints(18f))
            setVerticalSpacing(resources.designPoints(18f))
            setHasFixedSize(true)
            itemAnimator = null
        }
        binding.seriesPlay.setOnClickListener { primaryAction?.episode?.let { play(it, fromEpisode = false) } }
        binding.seriesFavorite.setOnClickListener {
            val series = detail?.summary ?: return@setOnClickListener
            library.setFavorite(series, !library.isFavorite(series.id))
            renderFavorite()
        }
        binding.seriesRemoveHistory.setOnClickListener { confirmHistoryRemoval(seriesId) }
        binding.seriesRetry.setOnClickListener { loadSeries(seriesId) }
        loadSeries(seriesId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::binding.isInitialized) {
            val focused = binding.seriesEpisodes.takeIf(View::hasFocus)?.selectedPosition
                ?.takeIf { it >= 0 }?.let { episodes.getOrNull(activeGroup * EPISODES_PER_GROUP + it)?.video?.id }
            outState.putString(FOCUSED_EPISODE, focused ?: openedEpisode)
        }
        super.onSaveInstanceState(outState)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::binding.isInitialized && binding.seriesActions.hasFocus() && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0
        ) {
            if (binding.seriesGroups.isVisible && binding.seriesGroups.getChildAt(activeGroup).requestFocus()) {
                return true
            }
            if (episodes.isNotEmpty()) {
                val position = episodes.indexOfFirst { it.video.id == primaryAction?.episode?.video?.id }
                focusEpisode(position.coerceAtLeast(0))
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun loadSeries(seriesId: String) {
        binding.seriesRetry.isVisible = false
        binding.seriesStatus.isVisible = true
        binding.seriesStatus.setText(R.string.series_loading)
        lifecycleScope.launch {
            val loaded = try {
                content.seriesDetail(seriesId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                binding.seriesStatus.setText(R.string.series_load_error)
                binding.seriesRetry.isVisible = true
                binding.seriesRetry.requestFocus()
                return@launch
            }
            detail = loaded
            episodes = loaded.episodes.sortedBy(SeriesEpisode::number)
            binding.seriesTitle.text = loaded.summary.title
            binding.seriesSynopsis.text = loaded.synopsis
            binding.seriesSynopsis.isVisible = loaded.synopsis.isNotBlank()
            binding.seriesCount.text = getString(R.string.series_episode_count, loaded.summary.episodeCount)
            CardImageLoader.loadCover(binding.seriesCover, loaded.summary.coverUrl)
            binding.seriesHeader.isVisible = true
            binding.seriesRemoveHistory.isVisible = intent.getBooleanExtra(EXTRA_FROM_HISTORY, false)
            renderFavorite()
            binding.seriesEpisodes.isVisible = episodes.isNotEmpty()
            setupGroups()
            binding.seriesStatus.isVisible = episodes.none { it.playable }
            binding.seriesStatus.setText(R.string.series_no_episodes)
            updatePrimaryAction()
            restoreFocus()
        }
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
        progress = content.localProgress(episodes.map { it.video.id })
        if (currentEpisode == null) currentEpisode = progress.maxByOrNull { it.value.updatedAtMs }?.key
        primaryAction = chooseSeriesStart(episodes, progress)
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
    }

    private fun restoreFocus() {
        val position = episodes.indexOfFirst { it.video.id == openedEpisode }
        if (position >= 0) {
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
        val groups = episodes.chunked(EPISODES_PER_GROUP)
        binding.seriesGroups.isVisible = groups.size > 1
        groups.forEachIndexed { index, group ->
            val tab = layoutInflater.inflate(R.layout.item_series_group, binding.seriesGroups, false) as TextView
            tab.id = View.generateViewId()
            tab.text = getString(R.string.series_group_label, group.first().number, group.last().number)
            tab.nextFocusUpId = if (episodes.any { it.playable }) R.id.series_play else R.id.series_favorite
            tab.setOnFocusChangeListener { _, focused ->
                if (focused && activeGroup != index) displayGroup(index)
            }
            tab.setOnClickListener { focusEpisode(index * EPISODES_PER_GROUP) }
            binding.seriesGroups.addView(tab)
        }
    }

    private fun displayGroup(group: Int) {
        activeGroup = group
        for (index in 0 until binding.seriesGroups.childCount) {
            binding.seriesGroups.getChildAt(index).isSelected = index == group
        }
        val start = group * EPISODES_PER_GROUP
        val displayed = episodes.drop(start).take(EPISODES_PER_GROUP)
        val focusUp = when {
            binding.seriesGroups.isVisible -> binding.seriesGroups.getChildAt(group).id
            binding.seriesPlay.isVisible -> R.id.series_play
            else -> R.id.series_favorite
        }
        binding.seriesEpisodes.adapter = EpisodeAdapter(displayed, focusUp, currentEpisode, progress.keys) {
            play(it, fromEpisode = true)
        }
        if (displayed.isNotEmpty()) binding.seriesEpisodes.setSelectedPosition(0)
    }

    private fun play(episode: SeriesEpisode, fromEpisode: Boolean) {
        val seriesId = detail?.summary?.id ?: return
        if (!episode.playable) return
        openedEpisode = episode.video.id.takeIf { fromEpisode }
        playerLauncher.launch(TvPlayerActivity.seriesIntent(this, seriesId, episode.video.id))
    }

    private class EpisodeAdapter(
        private val episodes: List<SeriesEpisode>,
        private val focusUpId: Int,
        private val currentEpisode: String?,
        private val watchedEpisodes: Set<String>,
        private val onClick: (SeriesEpisode) -> Unit,
    ) : RecyclerView.Adapter<EpisodeAdapter.Holder>() {
        class Holder(val binding: ItemSeriesEpisodeBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemSeriesEpisodeBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = episodes.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val episode = episodes[position]
            with(holder.binding.root) {
                val label = when {
                    !episode.playable -> R.string.series_episode_unavailable
                    episode.video.id == currentEpisode -> R.string.series_episode_current
                    episode.video.id in watchedEpisodes -> R.string.series_episode_watched
                    else -> R.string.series_episode_label
                }
                text = context.getString(label, episode.number)
                isSelected = episode.video.id == currentEpisode
                nextFocusUpId = if (position < EPISODE_COLUMNS) focusUpId else View.NO_ID
                setOnClickListener { onClick(episode) }
            }
        }
    }
}
