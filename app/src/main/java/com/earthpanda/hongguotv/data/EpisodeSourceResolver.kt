package com.earthpanda.hongguotv.data

import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class EpisodeRef(val seriesId: String, val episodeId: String)

internal sealed interface EpisodeSourceResult {
    data class Available(val urls: List<String>) : EpisodeSourceResult
    data object Unavailable : EpisodeSourceResult
    data class Denied(val status: Int) : EpisodeSourceResult
}

internal interface EpisodeSource {
    val id: String
    suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult
}

internal data class ResolvedEpisodeSource(val sourceId: String, val urls: List<String>)

internal class EpisodeAccessDenied(val sourceId: String, val status: Int) :
    IOException("分集播放授权失败，HTTP $status")

internal class EpisodeSourceResolver(private val sources: List<EpisodeSource>) {
    init {
        require(sources.map { it.id }.distinct().size == sources.size) {
            "播放源 ID 必须唯一"
        }
    }

    suspend fun resolve(
        episode: EpisodeRef,
        afterSourceId: String? = null,
    ): ResolvedEpisodeSource? {
        val start = if (afterSourceId == null) {
            0
        } else {
            val index = sources.indexOfFirst { it.id == afterSourceId }
            require(index >= 0) { "未知的播放源 ID" }
            index + 1
        }

        for (source in sources.drop(start)) {
            currentCoroutineContext().ensureActive()
            val result = source.resolve(episode)
            currentCoroutineContext().ensureActive()
            when (result) {
                is EpisodeSourceResult.Available -> {
                    val urls = result.urls.filter(String::isNotBlank).distinct()
                    if (urls.isNotEmpty()) return ResolvedEpisodeSource(source.id, urls)
                }
                EpisodeSourceResult.Unavailable -> continue
                is EpisodeSourceResult.Denied -> throw EpisodeAccessDenied(source.id, result.status)
            }
        }
        return null
    }
}
