package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import kotlinx.coroutines.CancellationException

/** 红果 App 播放模型取流，作为内容服务之后的兜底源。 */
internal class HongGuoAppEpisodeSource(
    private val appApi: HongGuoAppApi,
) : EpisodeSource {
    override val id: String = "hongguo-app"

    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
        // 兜底源：任何无法解析的情况（ID 不属于 App 命名空间、网络失败等）都视为不可用，
        // 但不吞掉协程取消。
        val urls = try {
            appApi.playbackUrls(episode.episodeId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return EpisodeSourceResult.Unavailable
        }
        return if (urls.isEmpty()) EpisodeSourceResult.Unavailable
        else EpisodeSourceResult.Available(urls)
    }
}
