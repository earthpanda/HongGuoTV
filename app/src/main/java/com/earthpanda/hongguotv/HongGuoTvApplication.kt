package com.earthpanda.hongguotv

import android.app.Application
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.DemoContentGateway
import com.earthpanda.hongguotv.data.HongGuoContentGateway
import com.earthpanda.hongguotv.data.HongGuoHomeCatalog
import com.earthpanda.hongguotv.data.LocalLibrary
import com.earthpanda.hongguotv.data.PlaybackProgressStore
import com.earthpanda.hongguotv.data.SeriesEpisodeService
import com.earthpanda.hongguotv.data.SeriesPlaybackRepository
import com.earthpanda.hongguotv.hongguo.HongGuoAppApi

class HongGuoTvApplication : Application() {
    internal val container by lazy { AppContainer(this) }
}

internal class AppContainer(application: Application) {
    private val progress = PlaybackProgressStore(application)
    private val demo = DemoContentGateway(progress)
    val content: ContentGateway = HongGuoContentGateway(
        HongGuoHomeCatalog(), demo, progress, SeriesEpisodeService.configured(),
        HongGuoAppApi(application),
    )
    val seriesPlayback = SeriesPlaybackRepository(content)
    val library = LocalLibrary(application, progress, demo::historySeries)
}
