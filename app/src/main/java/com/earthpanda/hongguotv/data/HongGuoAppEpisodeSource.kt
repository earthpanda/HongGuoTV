package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException

internal class HongGuoAppEpisodeSource(
    private val appApi: HongGuoAppApi,
    private val route: HongGuoAppApi.PlaybackRoute,
) : EpisodeSource {
    override val id: String = route.id

    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
        val urls = try {
            withContext(Dispatchers.IO) { appApi.playbackUrls(episode.episodeId, route) }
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
}
