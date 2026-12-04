package com.earthpanda.hongguotv.data

import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
)

internal class EpisodeAccessDenied(val sourceId: String, val status: Int) :
    IOException("分集播放授权失败，HTTP $status")

internal class EpisodeSourceResolver(private val sources: List<EpisodeSource>) {
    private val byId = sources.associateBy(EpisodeSource::id)

    @Volatile
    var preferredSourceId: String = sources.first().id
        private set

    init {
        require(sources.map { it.id }.distinct().size == sources.size) {
            "播放源 ID 必须唯一"
        }
    }

    fun confirmPlayback(sourceId: String) {
        if (sourceId !in byId || preferredSourceId == sourceId) return
        val previous = preferredSourceId
        preferredSourceId = sourceId
        Log.i(TAG, "preferred source=$sourceId previous=$previous")
    }

    suspend fun resolve(
        episode: EpisodeRef,
        previousSource: ResolvedEpisodeSource? = null,
    ): ResolvedEpisodeSource? {
        val firstSourceId = previousSource?.firstSourceId ?: preferredSourceId
        val sourceIds = previousSource?.remainingSourceIds
            ?: (listOf(firstSourceId) + sources.map(EpisodeSource::id).filterNot { it == firstSourceId })

        for ((index, sourceId) in sourceIds.withIndex()) {
            val source = byId.getValue(sourceId)
            currentCoroutineContext().ensureActive()
            val started = SystemClock.elapsedRealtime()
            val result = source.resolve(episode)
            currentCoroutineContext().ensureActive()
            val attempt = "series=${episode.seriesId} vid=${episode.episodeId} source=${source.id} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - started}"
            when (result) {
                is EpisodeSourceResult.Available -> {
                    val urls = result.urls.filter(String::isNotBlank).distinct()
                    if (urls.isNotEmpty()) {
                        Log.i(TAG, "$attempt result=success urls=${urls.size}")
                        return ResolvedEpisodeSource(
                            source.id, urls, firstSourceId, sourceIds.drop(index + 1),
                            result.contentKeys, result.qualityByUrl,
                        )
                    }
                    Log.w(TAG, "$attempt result=failed reason=no_urls")
                }
                EpisodeSourceResult.Unavailable -> Log.w(TAG, "$attempt result=failed reason=unavailable")
                is EpisodeSourceResult.Failed -> Log.w(TAG, "$attempt result=failed reason=${result.reason}")
                is EpisodeSourceResult.Denied -> {
                    Log.w(TAG, "$attempt result=denied http=${result.status}")
                    throw EpisodeAccessDenied(source.id, result.status)
                }
            }
        }
        Log.w(TAG, "series=${episode.seriesId} vid=${episode.episodeId} result=exhausted")
        return null
    }

    companion object {
        private const val TAG = "EpisodeSource"
    }
}
