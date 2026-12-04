package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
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

internal suspend fun resolveAppEpisodeUrls(load: suspend () -> List<String>): EpisodeSourceResult {
    val urls = try {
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
    return if (urls.isEmpty()) EpisodeSourceResult.Failed("no_urls")
    else EpisodeSourceResult.Available(urls)
}

internal class AppModelEpisodeSource(
    override val id: String,
    private val load: suspend (String) -> List<String>,
) : EpisodeSource {
    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult =
        resolveAppEpisodeUrls { load(episode.episodeId) }
}
