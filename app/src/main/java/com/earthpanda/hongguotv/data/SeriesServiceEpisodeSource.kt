package com.earthpanda.hongguotv.data

internal class SeriesServiceEpisodeSource(
    override val id: String,
    private val service: SeriesEpisodeService,
    private val mapEpisodeId: (EpisodeRef) -> String? = { it.episodeId },
) : EpisodeSource {
    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
        val sourceEpisodeId = mapEpisodeId(episode) ?: return EpisodeSourceResult.Unavailable
        return service.resolvePlayback(sourceEpisodeId)
    }
}
