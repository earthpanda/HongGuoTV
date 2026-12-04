package com.earthpanda.hongguotv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import android.os.SystemClock
import com.earthpanda.hongguotv.data.ResolvedEpisodeSource

internal const val SHORT_VIDEO_BUFFER_TARGET_MS = 1_500
internal const val RECENT_PLAYBACK_SOURCE_MS = 120_000L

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
        source == null || source.firstSourceId == preferredSourceId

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
