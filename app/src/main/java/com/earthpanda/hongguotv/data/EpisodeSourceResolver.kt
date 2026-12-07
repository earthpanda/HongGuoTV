package com.earthpanda.hongguotv.data

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MAX_EPISODE_SOURCE_FAILURES = 3

internal data class EpisodeRef(val seriesId: String, val episodeId: String, val number: Int? = null)

internal sealed interface EpisodeSourceResult {
    data class Available(
        val urls: List<String>,
        val contentKeys: Map<String, ByteArray> = emptyMap(),
        val qualityByUrl: Map<String, Int> = emptyMap(),
    ) : EpisodeSourceResult
    data object Unavailable : EpisodeSourceResult
    data class Failed(val reason: String) : EpisodeSourceResult
    data class Denied(val status: Int) : EpisodeSourceResult
}

internal interface EpisodeSource {
    val id: String
    suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult
}

data class ResolvedEpisodeSource(
    val sourceId: String,
    val urls: List<String>,
    val firstSourceId: String = sourceId,
    val remainingSourceIds: List<String> = emptyList(),
    internal val contentKeys: Map<String, ByteArray> = emptyMap(),
    internal val qualityByUrl: Map<String, Int> = emptyMap(),
    internal val failedAttempts: Int = 0,
)

internal class EpisodeAccessDenied(val sourceId: String, val status: Int) :
    IOException("分集播放授权失败，HTTP $status")

internal class EpisodeSourceResolver(
    private val sources: List<EpisodeSource>,
    private val log: (Boolean, String) -> Unit = { warning, message ->
        if (warning) Log.w("EpisodeSource", message) else Log.i("EpisodeSource", message)
    },
) {
    private val byId = sources.associateBy(EpisodeSource::id)
    private val orderedIds = sources.map(EpisodeSource::id)
    val preferredSourceId: String = orderedIds.first()

    init {
        require(sources.map { it.id }.distinct().size == sources.size) {
            "播放源 ID 必须唯一"
        }
    }

    suspend fun resolve(
        episode: EpisodeRef,
        previousSource: ResolvedEpisodeSource? = null,
        prefetch: Boolean = false,
    ): ResolvedEpisodeSource? {
        val firstSourceId = previousSource?.firstSourceId ?: preferredSourceId
        val sourceIds = when {
            previousSource == null -> orderedIds
            previousSource.failedAttempts < MAX_EPISODE_SOURCE_FAILURES ->
                listOf(previousSource.sourceId) + previousSource.remainingSourceIds
            else -> previousSource.remainingSourceIds
        }
        val attemptLimit = if (prefetch) 1 else MAX_EPISODE_SOURCE_FAILURES

        for ((index, sourceId) in sourceIds.withIndex()) {
            val source = byId.getValue(sourceId)
            val priorFailures = previousSource?.takeIf { it.sourceId == sourceId }?.failedAttempts ?: 0
            for (failedAttempts in priorFailures until attemptLimit) {
                currentCoroutineContext().ensureActive()
                val started = System.nanoTime()
                val result = try {
                    source.resolve(episode)
                } catch (denied: EpisodeAccessDenied) {
                    throw denied
                } catch (error: IOException) {
                    EpisodeSourceResult.Failed(error.javaClass.simpleName)
                }
                currentCoroutineContext().ensureActive()
                val attempt = "series=${episode.seriesId} vid=${episode.episodeId} source=$sourceId " +
                    "attempt=${failedAttempts + 1}/$attemptLimit elapsedMs=${(System.nanoTime() - started) / 1_000_000}"
                val reason = when (result) {
                    is EpisodeSourceResult.Available -> {
                        val urls = result.urls.filter(String::isNotBlank).distinct()
                        if (urls.isNotEmpty()) {
                            log(false, "$attempt result=success urls=${urls.size}")
                            return ResolvedEpisodeSource(
                                sourceId, urls, firstSourceId, sourceIds.drop(index + 1),
                                result.contentKeys, result.qualityByUrl, failedAttempts,
                            )
                        }
                        "no_urls"
                    }
                    EpisodeSourceResult.Unavailable -> "unavailable"
                    is EpisodeSourceResult.Failed -> result.reason
                    is EpisodeSourceResult.Denied -> {
                        log(true, "$attempt result=denied http=${result.status}")
                        throw EpisodeAccessDenied(sourceId, result.status)
                    }
                }
                log(true, "$attempt result=failed reason=$reason")
            }
            if (prefetch) return null
        }
        log(true, "series=${episode.seriesId} vid=${episode.episodeId} result=exhausted")
        return null
    }
}
