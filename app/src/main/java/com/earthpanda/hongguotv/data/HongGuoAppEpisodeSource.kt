package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.hongguo.PlaybackMedia
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException

internal class HongGuoAppEpisodeSource(
    private val appApi: HongGuoAppApi,
    private val route: HongGuoAppApi.PlaybackRoute,
) : EpisodeSource {
    override val id: String = route.id

    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult =
        resolveAppEpisodeUrls { appApi.playbackUrls(episode.episodeId, route) }
}

internal suspend fun resolveAppEpisodeUrls(load: suspend () -> List<PlaybackMedia>): EpisodeSourceResult {
    val media = try {
        withTimeoutOrNull(8_000) { withContext(Dispatchers.IO) { load() } }
            ?: return EpisodeSourceResult.Failed("timeout")
    } catch (error: HongGuoAppApi.PlaybackHttpException) {
        return EpisodeSourceResult.Failed("http_${error.status}")
    } catch (_: HongGuoAppApi.EmptyPlaybackResponse) {
        return EpisodeSourceResult.Failed("empty_response")
    } catch (_: SocketTimeoutException) {
        return EpisodeSourceResult.Failed("timeout")
    } catch (_: JSONException) {
        return EpisodeSourceResult.Failed("invalid_json")
    } catch (error: IOException) {
        return EpisodeSourceResult.Failed(error.javaClass.simpleName)
    }
    if (media.isEmpty()) return EpisodeSourceResult.Failed("no_urls")
    return EpisodeSourceResult.Available(
        media.map(PlaybackMedia::url),
        media.mapNotNull { candidate -> candidate.key?.let { candidate.url to it } }.toMap(),
        media.filter { it.quality > 0 }.associate { it.url to it.quality },
    )
}

internal class AppModelEpisodeSource(
    override val id: String,
    private val load: suspend (String) -> List<PlaybackMedia>,
) : EpisodeSource {
    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult =
        resolveAppEpisodeUrls { load(episode.episodeId) }
}
