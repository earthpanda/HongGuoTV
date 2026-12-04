package com.earthpanda.hongguotv

import android.app.Application
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.DemoContentGateway
import com.earthpanda.hongguotv.data.EpisodeSourceResolver
import com.earthpanda.hongguotv.data.HongGuoAppEpisodeSource
import com.earthpanda.hongguotv.data.HongGuoContentGateway
import com.earthpanda.hongguotv.data.HongGuoHomeCatalog
import com.earthpanda.hongguotv.data.LocalLibrary
import com.earthpanda.hongguotv.data.LibraryDatabase
import com.earthpanda.hongguotv.data.PlaybackProgressStore
import com.earthpanda.hongguotv.data.SeriesEpisodeService
import com.earthpanda.hongguotv.data.SeriesPlaybackRepository
import com.earthpanda.hongguotv.data.SeriesServiceEpisodeSource
import com.earthpanda.hongguotv.data.SkydeadpengWebEpisodeSource
import com.earthpanda.hongguotv.data.aston314EpisodeSources
import com.earthpanda.hongguotv.data.skydeadpengEpisodeSources
import com.earthpanda.hongguotv.data.xycvip.XycvipEpisodeSource
import com.earthpanda.hongguotv.hongguo.HongGuoAppApi
import com.earthpanda.hongguotv.hongguo.HongGuoAppApi.PlaybackRoute

class HongGuoTvApplication : Application() {
    internal val container by lazy { AppContainer(this) }
}

internal class AppContainer(application: Application) {
    private val database = LibraryDatabase(application)
    private val progress = PlaybackProgressStore(database)
    private val demo = DemoContentGateway(progress)
    private val appApi = HongGuoAppApi(application)
    private val catalog = HongGuoHomeCatalog()
    private val currentService = SeriesEpisodeService.configured()
    private val primaryService = SeriesEpisodeService.from(BuildConfig.PRIMARY_EPISODE_SERVICE_URL)
    private val aston314Sources = aston314EpisodeSources(appApi)
    private val resolver = EpisodeSourceResolver(listOfNotNull(
        aston314Sources.first(),
        HongGuoAppEpisodeSource(appApi, PlaybackRoute.LVGUO),
        SeriesEpisodeService.from(BuildConfig.XYCVIP_EPISODE_SERVICE_URL)
            ?.let { SeriesServiceEpisodeSource("xycvip", it) } ?: XycvipEpisodeSource(),
        SkydeadpengWebEpisodeSource(catalog),
        primaryService?.let { SeriesServiceEpisodeSource("primary", it) },
        currentService?.let { SeriesServiceEpisodeSource("current", it) },
        *aston314Sources.drop(1).toTypedArray(),
        *skydeadpengEpisodeSources(appApi).toTypedArray(),
        HongGuoAppEpisodeSource(appApi, PlaybackRoute.PRELOAD),
        HongGuoAppEpisodeSource(appApi, PlaybackRoute.VIDEO_TAB),
        HongGuoAppEpisodeSource(appApi, PlaybackRoute.SINGLE),
    ))
    val content: ContentGateway = HongGuoContentGateway(
        catalog, demo, progress, currentService, appApi, resolver,
    )
    val seriesPlayback = SeriesPlaybackRepository(content)
    val library = LocalLibrary(database, progress, demo::historySeries)
}
