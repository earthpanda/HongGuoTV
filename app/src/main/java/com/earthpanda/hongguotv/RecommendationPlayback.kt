package com.earthpanda.hongguotv

import android.os.SystemClock
import android.view.KeyEvent
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.earthpanda.hongguotv.databinding.ActivityTvPlayerBinding
import com.earthpanda.hongguotv.data.SeriesPlaybackUnavailable
import com.earthpanda.hongguotv.model.SeriesSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal class RecommendationPlayback(
    private val activity: DesignPointsActivity,
    private val binding: ActivityTvPlayerBinding,
    private val status: TextView,
    private val home: HomeViewModel,
    private val data: PlaybackDataViewModel,
    onControlsVisibility: (Boolean) -> Unit,
    onFocusTabs: () -> Boolean,
    tabsHaveFocus: () -> Boolean,
) {
    private data class PreparedRecommendation(
        val item: CardItem,
        val queue: SeriesPlaybackQueue?,
        val preparedAtMs: Long,
    ) {
        fun isRecent() = SystemClock.elapsedRealtime() - preparedAtMs < 30_000L
    }

    private val player = TvPlayer(
        activity, binding, data,
        onEpisodePlaying = { prepareAdjacentRecommendations() },
        onBrowse = ::browse,
        onWatchSeries = { watchSeries() },
        onSelectEpisode = { watchSeries(it.video.id) },
        onControlsVisibility = onControlsVisibility,
        onFocusAboveControls = onFocusTabs,
        keepControlsVisible = tabsHaveFocus,
    )
    private var page = HomePageState()
    private var index = 0
    private var playing = false
    private var active = false
    private var watchingSeries = false
    private var pendingPageSkip: Boolean? = null
    private var load: Job? = null
    private var seriesLoad: Job? = null
    private var fullQueue: SeriesPlaybackQueue? = null
    private var prefetchedCovers = emptySet<String>()
    private val adjacentRecommendations = mutableMapOf<String, Deferred<PreparedRecommendation?>>()

    val hasFocus get() = binding.root.hasFocus()

    fun focus() = binding.root.requestFocus()
    fun focusControls() = player.focusControls()

    fun show(page: HomePageState) {
        this.page = page
        if (!active) return
        preloadAdjacentCovers()
        val skipUnavailable = pendingPageSkip
        if (skipUnavailable != null && index + 1 < page.cards.size) {
            pendingPageSkip = null
            play(index + 1)
        } else if (skipUnavailable != null && !page.loading) {
            when {
                page.error != null || !page.hasMore -> {
                    pendingPageSkip = null
                    when {
                        skipUnavailable -> showUnavailable()
                        page.error != null -> toast(R.string.series_playback_error)
                        else -> toast(R.string.player_recommend_last)
                    }
                }
                else -> home.requestMore(index)
            }
        } else if (!playing && load?.isActive != true && !status.isVisible && page.cards.isNotEmpty()) {
            play(index)
        } else {
            prepareAdjacentRecommendations()
        }
    }

    fun setActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        if (active) {
            player.resumeEmbedded()
            prepareAdjacentRecommendations()
        } else {
            pendingPageSkip = null
            load?.cancel()
            seriesLoad?.cancel()
            cancelAdjacentRecommendations()
            player.suspendEmbedded()
            if (!playing) status.isVisible = false
        }
    }

    fun onKey(event: KeyEvent): Boolean {
        if (!hasFocus) return false
        if (!playing && status.isVisible && page.cards.isNotEmpty() &&
            event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && load?.isActive != true) play(index)
            return true
        }
        return player.handleKey(event)
    }

    fun onTouch() {
        if (active) player.handleTouch()
    }

    fun onBack(): Boolean {
        if (player.handleBack()) return true
        if (!watchingSeries) return false
        val queue = checkNotNull(fullQueue)
        val current = queue.items.firstOrNull { it.id == player.currentItemId } ?: queue.items[queue.index]
        watchingSeries = false
        player.playQueue(listOf(current), 0, browsing = true, detail = queue.detail)
        prepareAdjacentRecommendations()
        return true
    }

    fun release() {
        load?.cancel()
        seriesLoad?.cancel()
        cancelAdjacentRecommendations()
        player.release()
    }

    fun releasePlayback() {
        setActive(false)
        player.releaseEmbeddedSession()
    }

    private fun browse(delta: Int, skipUnavailable: Boolean) {
        if (page.cards.isEmpty()) return
        val target = index + delta
        pendingPageSkip = null
        when {
            target in page.cards.indices -> play(target)
            target < 0 -> toast(R.string.player_recommend_first)
            page.hasMore -> {
                pendingPageSkip = skipUnavailable
                home.requestMore(index)
            }
            skipUnavailable -> showUnavailable()
            else -> toast(R.string.player_recommend_last)
        }
    }

    private fun play(target: Int) {
        val series = page.cards.getOrNull(target)?.series ?: return
        val adjacent = adjacentRecommendations.remove(series.id)
        cancelAdjacentRecommendations()
        index = target
        load?.cancel()
        seriesLoad?.cancel()
        fullQueue = null
        playing = false
        player.prepareItem(series.coverUrl)
        status.isVisible = false
        preloadAdjacentCovers()
        load = activity.lifecycleScope.launch {
            val prepared = adjacent?.await()?.takeIf { it.isRecent() } ?: prepareRecommendation(series)
            ensureActive()
            if (prepared == null) {
                yield()
                browse(1, skipUnavailable = true)
                return@launch
            }
            val (item, queue) = prepared
            fullQueue = queue
            playing = true
            status.isVisible = false
            player.start()
            player.playQueue(listOf(item), 0, browsing = true, detail = queue?.detail)
        }.also { it.invokeOnCompletion { adjacent?.cancel() } }
        home.requestMore(index)
    }

    private suspend fun prepareRecommendation(series: SeriesSummary): PreparedRecommendation? {
        val queue = contentOrNull { data.readSeriesQueue(series.id) }
        val item = queue?.items?.get(queue.index)
            ?: contentOrNull { data.recommendationPreview(series) }
            ?: return null
        return PreparedRecommendation(item, queue, SystemClock.elapsedRealtime())
    }

    private fun prepareAdjacentRecommendations() {
        if (!active || !playing || watchingSeries) return
        val neighbors = listOfNotNull(page.cards.getOrNull(index + 1), page.cards.getOrNull(index - 1))
            .mapNotNull { it.series }
        val ids = neighbors.map { it.id }.toSet()
        adjacentRecommendations.keys.filterNot { it in ids }.forEach { id ->
            adjacentRecommendations.remove(id)?.cancel()
        }
        for (series in neighbors) {
            adjacentRecommendations.getOrPut(series.id) {
                activity.lifecycleScope.async { prepareRecommendation(series) }
            }
        }
    }

    private fun cancelAdjacentRecommendations() {
        adjacentRecommendations.values.forEach { it.cancel() }
        adjacentRecommendations.clear()
    }

    private fun showUnavailable() {
        playing = false
        player.dismissControls()
        status.setText(R.string.player_recommend_unavailable)
        status.isVisible = true
    }

    private fun preloadAdjacentCovers() {
        val covers = listOf(index - 1, index + 1, index + 2)
            .mapNotNull { page.cards.getOrNull(it)?.series?.coverUrl }
            .toSet()
        (covers - prefetchedCovers).forEach { CardImageLoader.preloadPlayerCover(binding.videoCoverImage, it) }
        prefetchedCovers = covers
    }

    private fun watchSeries(episodeId: String? = player.currentItemId) {
        if (!playing || watchingSeries || seriesLoad?.isActive == true) return
        val series = page.cards.getOrNull(index)?.series ?: return
        pendingPageSkip = null
        seriesLoad = activity.lifecycleScope.launch {
            val queue = try {
                fullQueue ?: data.readSeriesQueue(series.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SeriesPlaybackUnavailable) {
                toast(R.string.series_no_episodes)
                return@launch
            } catch (_: Exception) {
                toast(R.string.series_playback_error)
                return@launch
            }
            ensureActive()
            val target = queue.items.indexOfFirst { it.id == episodeId }.takeIf { it >= 0 }
                ?: queue.index
            fullQueue = queue
            watchingSeries = true
            cancelAdjacentRecommendations()
            player.playQueue(queue.items, target, detail = queue.detail)
        }
    }

    private suspend fun <T> contentOrNull(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun toast(message: Int) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
