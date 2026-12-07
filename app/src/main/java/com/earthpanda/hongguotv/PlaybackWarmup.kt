package com.earthpanda.hongguotv

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.earthpanda.hongguotv.data.ResolvedEpisodeSource
import com.earthpanda.hongguotv.data.SeriesPlaybackRepository
import com.earthpanda.hongguotv.model.ShortVideo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable

internal const val SHORT_VIDEO_BUFFER_TARGET_MS = BuildConfig.SHORT_VIDEO_BUFFER_MS
internal const val RECENT_PLAYBACK_SOURCE_MS = 120_000L

/** Owns a single detail-page prefetch during the transition to the player. Main thread only. */
internal object EpisodeStartupWarmup {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pending: Request? = null
    private val expire = Runnable {
        pending?.close()
        pending = null
    }

    fun offer(request: Request) {
        pending?.close()
        pending = request
        request.promote()
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, 6_000L)
    }

    suspend fun take(itemId: String?): PlaybackWarmup? {
        val request = pending?.takeIf { it.itemId == itemId } ?: return null
        handler.removeCallbacks(expire)
        pending = null
        return request.take()
    }

    class Request(video: ShortVideo, repository: SeriesPlaybackRepository, debounceMs: Long) : Closeable {
        val itemId = video.id
        var closed = false
            private set
        private var promoted = false
        private var candidate: PlaybackWarmup? = null
        private val startNow = CompletableDeferred<Unit>()
        private val prepared = CompletableDeferred<PlaybackWarmup?>()
        private val job = scope.launch {
            var opening: PlaybackWarmup? = null
            try {
                withTimeoutOrNull(debounceMs) { startNow.await() }
                val startedAt = SystemClock.elapsedRealtime()
                withContext(Dispatchers.IO) {
                    val (urls, source) = withTimeoutOrNull(4_000L) {
                        val directUrls = video.playUrls.filter(String::isNotBlank).distinct()
                        val source = if (directUrls.isEmpty()) repository.resolveEpisode(video, prefetch = true) else null
                        MediaRouteSelector().order(source?.urls ?: directUrls) to source
                    } ?: return@withContext
                    val url = urls.firstOrNull()?.takeIf { it.toHttpUrlOrNull() != null } ?: return@withContext
                    ensureActive()
                    // Keep ownership even if cancellation interrupts the return to Main.
                    opening = PlaybackWarmup(
                        itemId, urls, SystemClock.elapsedRealtime(),
                        MediaProxy(url, contentKey = source?.contentKeys?.get(url)), source,
                    )
                }
                val warmup = opening ?: return@launch
                candidate = warmup
                opening = null
                if (promoted) warmup.promoteRequest()
                warmup.warm(video.durationMs)
                Log.i("LanternPlayback", "detail prefetch warmed=${warmup.warmed} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
                prepared.complete(warmup)
                delay(30_000L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The player resolves the episode on demand after a prefetch failure.
            } finally {
                closed = true
                prepared.complete(null)
                releaseCandidate(opening)
            }
        }

        fun promote() {
            promoted = true
            candidate?.promoteRequest()
            startNow.complete(Unit)
        }

        suspend fun take(): PlaybackWarmup? {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val warmup = withTimeoutOrNull(4_000L) { prepared.await() }
                    ?.takeIf { !closed && it.isRecent() }
                if (warmup != null) candidate = null
                Log.i("LanternPlayback", "detail prefetch handoff reused=${warmup != null} waitedMs=${SystemClock.elapsedRealtime() - startedAt}")
                return warmup
            } finally {
                close()
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            prepared.complete(null)
            releaseCandidate()
            job.cancel()
        }

        private fun releaseCandidate(opening: PlaybackWarmup? = null) {
            val warmup = candidate ?: opening
            candidate = null
            if (warmup != null) scope.launch(Dispatchers.IO) { warmup.close() }
        }
    }
}

/** Owns the next item's media route and prefix. */
internal class PlaybackWarmup(
    val itemId: String,
    val urls: List<String>,
    val resolvedAtMs: Long,
    val bridge: MediaProxy,
    val source: ResolvedEpisodeSource?,
) : Closeable {
    fun isRecent() = SystemClock.elapsedRealtime() - resolvedAtMs < RECENT_PLAYBACK_SOURCE_MS
    fun matchesPreference(preferredSourceId: String?) =
        source == null || source.sourceId == preferredSourceId

    @Volatile var warmed: Boolean = false
        private set

    suspend fun warm(durationMs: Long = 0L) {
        bridge.beginPrefixPreparation()
        warmed = withContext(Dispatchers.IO) { bridge.preparePrefix(durationMs) }
    }

    fun cancelRequest() { bridge.cancelPrefixPreparation() }
    fun promoteRequest() { bridge.promotePrefixPreparation() }

    override fun close() { cancelRequest(); bridge.close() }
}
