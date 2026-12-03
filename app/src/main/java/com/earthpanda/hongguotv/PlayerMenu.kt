package com.earthpanda.hongguotv

import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.leanback.widget.ViewHolderTask
import androidx.recyclerview.widget.RecyclerView
import com.earthpanda.hongguotv.data.PictureMode
import com.earthpanda.hongguotv.data.PlaybackPreferences
import com.earthpanda.hongguotv.databinding.ViewPlayerMenuBinding
import com.earthpanda.hongguotv.model.SeriesDetail
import com.earthpanda.hongguotv.model.SeriesEpisode

internal class PlayerMenu(
    private val binding: ViewPlayerMenuBinding,
    private val preferences: PlaybackPreferences,
    private val selectEpisode: (SeriesEpisode) -> Unit,
    private val setSpeed: (Float, () -> Unit) -> Unit,
    private val setPicture: () -> Unit,
    private val setDanmaku: (Boolean) -> Unit,
    private val updateDanmaku: () -> Unit,
    private val setTimer: (Int) -> Unit,
    private val restart: () -> Unit,
) {
    private companion object {
        const val EPISODE_COLUMNS = 5
        const val EPISODES_PER_GROUP = 50
    }

    private val context = binding.root.context
    private val inflater = LayoutInflater.from(context)
    private val episodes = EpisodeAdapter()
    private val groups = EpisodeGroupAdapter()
    private var episodesByGroup = emptyMap<Int, List<SeriesEpisode>>()
    private var episodeCount = 0
    private var activeGroup = 0
    private var currentEpisodeId: String? = null
    private var posterUrl: String? = null
    private var height = 0
    private var timerMinutes = 0
    private lateinit var resolution: TextView
    private var firstSetting: TextView? = null
    private var timerButtons = emptyList<TextView>()

    init {
        binding.menuEpisodeGroups.setNumRows(1)
        binding.menuEpisodeGroups.setHorizontalSpacing(points(10f))
        binding.menuEpisodeGroups.adapter = groups
        binding.menuEpisodeGrid.setNumColumns(EPISODE_COLUMNS)
        binding.menuEpisodeGrid.setHorizontalSpacing(points(10f))
        binding.menuEpisodeGrid.setVerticalSpacing(points(10f))
        binding.menuEpisodeGrid.adapter = episodes
        binding.menuEpisodesTab.setOnFocusChangeListener { _, focused ->
            if (focused) showTab(settings = false)
        }
        binding.menuSettingsTab.setOnFocusChangeListener { _, focused ->
            if (focused) showTab(settings = true)
        }
        binding.menuEpisodesTab.setOnClickListener {
            showTab(settings = false)
            focusEpisode()
        }
        binding.menuSettingsTab.setOnClickListener {
            showTab(settings = true)
            firstSetting?.requestFocus()
        }
    }

    fun show(detail: SeriesDetail?, item: CardItem?, settings: Boolean, videoHeight: Int, timer: Int, danmakuAvailable: Boolean) {
        val title = detail?.summary?.title ?: item?.title.orEmpty()
        val synopsis = detail?.synopsis.orEmpty()
        val cover = detail?.summary?.coverUrl ?: item?.cover
        if (cover != posterUrl) {
            posterUrl = cover
            CardImageLoader.loadCover(binding.menuPoster, cover)
        }
        binding.menuTitle.text = title
        binding.menuSynopsis.text = synopsis
        binding.menuSynopsis.isVisible = synopsis.isNotBlank()
        binding.menuEpisodesTab.isVisible = detail != null
        val allEpisodes = detail?.episodes.orEmpty().sortedBy { it.number }
        episodeCount = maxOf(detail?.summary?.episodeCount ?: 0, allEpisodes.lastOrNull()?.number ?: 0)
        episodesByGroup = allEpisodes.groupBy { (it.number - 1) / EPISODES_PER_GROUP }
        val initialEpisode = allEpisodes.firstOrNull { it.video.id == item?.id }
            ?: allEpisodes.firstOrNull { it.playable }
        activeGroup = initialEpisode?.let { (it.number - 1) / EPISODES_PER_GROUP } ?: 0
        binding.menuSeries.text = context.getString(R.string.player_menu_series, episodeCount)
        binding.menuEpisodeGroups.isVisible = episodeCount > EPISODES_PER_GROUP
        groups.notifyDataSetChanged()
        if (binding.menuEpisodeGroups.isVisible) binding.menuEpisodeGroups.setSelectedPosition(activeGroup)
        episodes.replace(episodesByGroup[activeGroup].orEmpty())
        updateCurrentEpisode(item?.id)
        height = videoHeight
        timerMinutes = timer
        buildSettings(danmakuAvailable)
        binding.root.isVisible = true
        val settingsOnly = settings || detail == null
        showTab(settingsOnly)
        if (settingsOnly) binding.menuSettingsTab.requestFocus()
        else focusEpisode()
    }

    fun hide() {
        binding.root.isVisible = false
    }

    fun updateCurrentEpisode(id: String?) {
        val previousId = currentEpisodeId
        currentEpisodeId = id
        episodes.updateSelection(previousId)
        val episode = episodesByGroup.values.firstNotNullOfOrNull { group ->
            group.firstOrNull { it.video.id == id }
        }
        binding.menuCurrentEpisode.isVisible = episode != null
        if (episode != null) {
            binding.menuCurrentEpisode.text = context.getString(R.string.player_menu_current_episode, episode.number)
        }
    }

    fun updateResolution(videoHeight: Int) {
        if (height == videoHeight) return
        height = videoHeight
        if (::resolution.isInitialized) resolution.text = resolutionLabel()
    }

    fun clearTimer() {
        timerMinutes = 0
        timerButtons.forEachIndexed { index, button -> button.isSelected = index == 0 }
    }

    private fun showTab(settings: Boolean) {
        binding.menuEpisodesTab.isSelected = !settings
        binding.menuSettingsTab.isSelected = settings
        binding.menuEpisodes.isVisible = !settings
        binding.menuSettings.isVisible = settings
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> when {
                binding.menuEpisodeGroups.hasFocus() -> binding.menuEpisodesTab.requestFocus()
                binding.menuEpisodeGrid.hasFocus() &&
                    episodes.isFirstFocusableRow(binding.menuEpisodeGrid.selectedPosition) -> focusEpisodeGroup()
                else -> false
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> when {
                binding.menuEpisodesTab.hasFocus() -> focusEpisodeGroup()
                binding.menuEpisodeGroups.hasFocus() -> {
                    focusEpisode()
                    true
                }
                binding.menuSettingsTab.hasFocus() -> firstSetting?.requestFocus() == true
                else -> false
            }
            else -> false
        }
    }

    private fun focusEpisodeGroup(): Boolean {
        if (!binding.menuEpisodeGroups.isShown) {
            if (binding.menuEpisodeGrid.hasFocus()) return binding.menuEpisodesTab.requestFocus()
            focusEpisode()
            return true
        }
        binding.menuEpisodeGroups.setSelectedPosition(activeGroup)
        return binding.menuEpisodeGroups.requestFocus()
    }

    private fun selectGroup(group: Int) {
        if (group == activeGroup) return
        val previousGroup = activeGroup
        activeGroup = group
        groups.notifyItemChanged(previousGroup, Unit)
        groups.notifyItemChanged(group, Unit)
        episodes.replace(episodesByGroup[group].orEmpty())
        binding.menuEpisodeGrid.setSelectedPosition(episodes.focusPosition().coerceAtLeast(0))
    }

    private fun focusEpisode() {
        val position = episodes.focusPosition()
        if (position < 0) {
            if (!binding.menuEpisodeGroups.hasFocus()) binding.menuEpisodesTab.requestFocus()
            return
        }
        binding.menuEpisodeGrid.setSelectedPosition(position, ViewHolderTask { holder ->
            if (binding.root.isVisible && binding.menuEpisodes.isVisible) holder.itemView.requestFocus()
        })
        binding.menuEpisodeGrid.requestFocus()
    }

    private fun buildSettings(danmakuAvailable: Boolean) {
        binding.menuSettingsRows.removeAllViews()
        section(R.string.player_menu_video)
        resolution = cell(resolutionLabel(), enabled = false)
        addRow(R.string.player_menu_resolution, listOf(resolution))
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        choices(R.string.player_menu_speed, speeds.map { if (it == 1f) "1×" else "${it}×" },
            speeds.indexOf(preferences.speed), first = true) { index, confirm ->
            setSpeed(speeds[index], confirm)
        }
        options(R.string.player_menu_picture_mode, listOf("完整画面", "等比铺满", "拉伸铺满"), preferences.pictureMode.ordinal) {
            preferences.pictureMode = PictureMode.entries[it]
            setPicture()
        }
        if (danmakuAvailable) addDanmakuSettings()
        section(R.string.player_menu_watching)
        val timers = listOf(0, 15, 30, 60)
        timerButtons = choices(R.string.player_menu_timer, timers.map { if (it == 0) "关闭" else "$it 分钟" }, timers.indexOf(timerMinutes)) { index, confirm ->
            timerMinutes = timers[index]
            setTimer(timerMinutes)
            confirm()
        }
        options(R.string.player_menu_autoplay, listOf("关闭", "开启"), if (preferences.autoNext) 1 else 0) {
            preferences.autoNext = it == 1
        }
        addRow(null, listOf(
            cell(context.getString(R.string.player_menu_restart)).apply { setOnClickListener { restart() } },
        ))
    }

    private fun addDanmakuSettings() {
        section(R.string.player_menu_danmaku)
        options(R.string.player_menu_danmaku_display, listOf("关闭", "开启"), if (preferences.danmakuEnabled) 1 else 0) {
            setDanmaku(it == 1)
        }
        options(R.string.player_menu_danmaku_size, listOf("小 16sp", "标准 18sp", "大 20sp"), preferences.danmakuSize) {
            preferences.danmakuSize = it
            updateDanmaku()
        }
        options(R.string.player_menu_danmaku_speed, listOf("快 8s", "标准 11s", "慢 14s"), 2 - preferences.danmakuSpeed) {
            preferences.danmakuSpeed = 2 - it
        }
        val lanes = listOf(1, 2, 4)
        options(R.string.player_menu_danmaku_rows, lanes.map { "$it 行" }, lanes.indexOf(preferences.danmakuRows)) {
            preferences.danmakuRows = lanes[it]
            updateDanmaku()
        }
        options(R.string.player_menu_danmaku_opacity, listOf("淡", "适中", "不透明"), preferences.danmakuOpacity) {
            preferences.danmakuOpacity = it
            updateDanmaku()
        }
    }

    private fun resolutionLabel() = if (height > 0) context.getString(R.string.player_menu_resolution_value, height)
        else context.getString(R.string.player_menu_resolution_unknown)

    private fun section(@StringRes label: Int) {
        binding.menuSettingsRows.addView(TextView(context).apply {
            setText(label)
            setTextColor(context.getColor(R.color.lantern_home_foreground))
            setTextSize(TypedValue.COMPLEX_UNIT_PT, 18f)
            setPadding(0, points(10f), 0, points(6f))
        })
    }

    private fun options(@StringRes label: Int, labels: List<String>, selected: Int, apply: (Int) -> Unit) {
        choices(label, labels, selected) { index, confirm ->
            apply(index)
            confirm()
        }
    }

    private fun choices(
        @StringRes label: Int,
        labels: List<String>,
        selected: Int,
        first: Boolean = false,
        apply: (Int, () -> Unit) -> Unit,
    ): List<TextView> {
        val buttons = labels.mapIndexed { index, text -> cell(text).apply { isSelected = index == selected } }
        if (first) firstSetting = buttons.first()
        buttons.forEachIndexed { index, button ->
            if (first) button.nextFocusUpId = binding.menuSettingsTab.id
            button.setOnClickListener {
                apply(index) { buttons.forEachIndexed { i, cell -> cell.isSelected = i == index } }
            }
        }
        addRow(label, buttons)
        return buttons
    }

    private fun addRow(@StringRes label: Int?, buttons: List<TextView>) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (label != null) {
            row.addView(TextView(context).apply {
                setText(label)
                setTextColor(context.getColor(R.color.lantern_home_foreground_muted))
                setTextSize(TypedValue.COMPLEX_UNIT_PT, 17f)
            }, LinearLayout.LayoutParams(points(108f), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        buttons.forEachIndexed { index, button ->
            row.addView(button, LinearLayout.LayoutParams(0, points(40f), 1f).apply {
                if (index > 0) marginStart = points(7f)
            })
        }
        binding.menuSettingsRows.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = points(8f) })
    }

    private fun cell(label: String, enabled: Boolean = true) =
        (inflater.inflate(R.layout.item_player_menu_cell, binding.menuSettingsRows, false) as TextView).apply {
            id = View.generateViewId()
            text = label
            isEnabled = enabled
            isFocusable = enabled
            isClickable = enabled
        }

    private fun points(value: Float) = context.resources.designPoints(value)

    private inner class EpisodeGroupAdapter : RecyclerView.Adapter<EpisodeGroupAdapter.Holder>() {
        inner class Holder(val tab: TextView) : RecyclerView.ViewHolder(tab)

        override fun getItemCount(): Int = if (episodeCount == 0) 0 else (episodeCount - 1) / EPISODES_PER_GROUP + 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(inflater.inflate(R.layout.item_player_menu_group, parent, false) as TextView)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val start = position * EPISODES_PER_GROUP + 1
            val end = start + minOf(EPISODES_PER_GROUP - 1, episodeCount - start)
            with(holder.tab) {
                text = context.getString(R.string.series_episode_span, start, end)
                contentDescription = context.getString(R.string.series_group_label, start, end)
                isSelected = position == activeGroup
                setOnFocusChangeListener { _, focused -> if (focused) selectGroup(position) }
                setOnClickListener {
                    selectGroup(position)
                    focusEpisode()
                }
            }
        }
    }

    private inner class EpisodeAdapter : RecyclerView.Adapter<EpisodeAdapter.Holder>() {
        private var items = emptyList<SeriesEpisode>()

        inner class Holder(val cell: TextView) : RecyclerView.ViewHolder(cell)

        fun replace(values: List<SeriesEpisode>) {
            if (values == items) return
            items = values
            notifyDataSetChanged()
        }

        fun updateSelection(previousId: String?) {
            val before = items.indexOfFirst { it.video.id == previousId }
            val index = items.indexOfFirst { it.video.id == currentEpisodeId }
            if (before != index) {
                if (before >= 0) notifyItemChanged(before, Unit)
                if (index >= 0) notifyItemChanged(index, Unit)
            }
        }

        fun focusPosition(): Int = items.indexOfFirst { it.playable && it.video.id == currentEpisodeId }
            .takeIf { it >= 0 } ?: items.indexOfFirst { it.playable }

        fun isFirstFocusableRow(position: Int): Boolean {
            val first = items.indexOfFirst { it.playable }
            return position >= 0 && first >= 0 && position / EPISODE_COLUMNS == first / EPISODE_COLUMNS
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(inflater.inflate(R.layout.item_player_menu_cell, parent, false) as TextView)

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val episode = items[position]
            with(holder.cell) {
                text = episode.number.toString()
                isSelected = episode.video.id == currentEpisodeId
                isEnabled = episode.playable
                isFocusable = episode.playable
                isClickable = episode.playable
                contentDescription = context.getString(
                    when {
                        !episode.playable -> R.string.series_episode_unavailable
                        isSelected -> R.string.player_menu_current_episode
                        else -> R.string.series_episode_label
                    },
                    episode.number,
                )
                setOnClickListener { if (episode.playable) selectEpisode(episode) }
            }
        }
    }
}
