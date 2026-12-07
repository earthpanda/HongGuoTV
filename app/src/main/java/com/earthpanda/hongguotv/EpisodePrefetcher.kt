package com.earthpanda.hongguotv

import android.os.SystemClock
import android.util.LruCache
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.coroutineScope
import com.earthpanda.hongguotv.data.DEMO_COLOR_BARS_URI
import com.earthpanda.hongguotv.data.DEMO_MEDIA_URI
import com.earthpanda.hongguotv.data.ResolvedEpisodeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class ResolvedSources(
    val urls: List<String>,
    val resolvedAtMs: Long = SystemClock.elapsedRealtime(),
    val source: ResolvedEpisodeSource? = null,
) {
    val sourceId get() = source?.sourceId
    val qualities get() = urls.mapNotNull(::qualityOf).distinct().sortedDescending()

    fun qualityOf(url: String): Int? = source?.qualityByUrl?.get(url)

    fun preferQuality(maxHeight: Int?): ResolvedSources {
        if (maxHeight == null) return this
        val available = qualities
        val target = available.firstOrNull { it <= maxHeight } ?: available.lastOrNull() ?: return this
        return copy(urls = urls.sortedBy { if (qualityOf(it) == target) 0 else 1 })
    }

    fun isRecent() = SystemClock.elapsedRealtime() - resolvedAtMs < RECENT_PLAYBACK_SOURCE_MS

    fun matchesPreference(preferredSourceId: String?) =
        source == null || source.sourceId == preferredSourceId
}

/** Schedules and owns adjacent media until the player takes it. Main thread only. */
internal class EpisodePrefetcher(
    private val lifecycle: Lifecycle,
    private val isForeground: () -> Boolean,
    private val preferredSourceId: () -> String?,
    private val resolve: suspend (CardItem) -> ResolvedSources,
    private val prepareStandby: suspend (CardItem, PlaybackWarmup) -> Unit,
    private val discardStandby: () -> Unit,
) {
    private val warmups = mutableMapOf<String, PlaybackWarmup>()
    private val recentSources = LruCache<String, ResolvedSources>(5)
    private var job: Job? = null
    private var direction = 1

    fun preferDirection(delta: Int) {
        direction = if (delta < 0) -1 else 1
    }

    fun offer(candidate: PlaybackWarmup) {
        warmups.put(candidate.itemId, candidate)?.close()
    }

    fun peek(itemId: String): PlaybackWarmup? = warmups[itemId]
        ?.takeIf { it.isRecent() && it.matchesPreference(preferredSourceId()) }

    // The player takes over the bridge before cancelling the remaining prefetch work.
    fun take(itemId: String): PlaybackWarmup? {
        val candidate = warmups.remove(itemId) ?: return null
        if (candidate.isRecent() && candidate.matchesPreference(preferredSourceId())) return candidate
        candidate.close()
        return null
    }

    fun sourcesFor(itemId: String, candidate: PlaybackWarmup?): ResolvedSources? =
        candidate?.let { ResolvedSources(it.urls, it.resolvedAtMs, it.source) }
            ?: recentSources.get(itemId)?.takeIf { it.isRecent() && it.matchesPreference(preferredSourceId()) }

    fun rememberPlayedSource(itemId: String, sources: ResolvedSources, url: String) {
        recentSources.put(itemId, sources.copy(urls = listOf(url) + (sources.urls - url)))
    }

    fun forget(itemId: String) {
        recentSources.remove(itemId)
    }

    suspend fun prefetchSources(item: CardItem): Boolean {
        val sources = sourcesFor(item.id, null) ?: resolve(item)
        currentCoroutineContext().ensureActive()
        if (sources.urls.isEmpty()) return false
        recentSources.put(item.id, sources)
        return true
    }

    fun schedule(items: List<CardItem>, index: Int, restart: Boolean = false) {
        if (job != null && !restart) return
        cancel()
        val neighbors = listOfNotNull(
            items.getOrNull(index + direction),
            items.getOrNull(index - direction),
        ).distinctBy { it.id }
        job = lifecycle.coroutineScope.launch {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
            if (!isForeground()) return@launch
            for (item in neighbors) {
                val candidate = createWarmup(item) ?: continue
                offer(candidate)
                candidate.warm(item.video?.durationMs ?: 0L)
                if (item.id == items.getOrNull(index + 1)?.id && candidate.warmed) {
                    launch { prepareStandby(item, candidate) }
                }
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        discardStandby()
        warmups.values.forEach(PlaybackWarmup::close)
        warmups.clear()
    }

    fun stop() {
        cancel()
        recentSources.evictAll()
    }

    private suspend fun createWarmup(item: CardItem): PlaybackWarmup? {
        if (item.live) return null
        return try {
            val sources = sourcesFor(item.id, null) ?: resolve(item)
            currentCoroutineContext().ensureActive()
            val url = sources.urls.firstOrNull() ?: return null
            if (url == DEMO_MEDIA_URI || url == DEMO_COLOR_BARS_URI) return null
            recentSources.put(item.id, sources)
            PlaybackWarmup(item.id, sources.urls, sources.resolvedAtMs, MediaProxy(url, contentKey = sources.source?.contentKeys?.get(url)), sources.source)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }
}
