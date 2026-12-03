package com.earthpanda.hongguotv

import android.app.Application
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.DemoContentGateway
import com.earthpanda.hongguotv.data.LocalLibrary
import com.earthpanda.hongguotv.data.PlaybackProgressStore

class HongGuoTvApplication : Application() {
    internal val container by lazy { AppContainer(this) }
}

internal class AppContainer(application: Application) {
    private val progress = PlaybackProgressStore(application)
    private val demo = DemoContentGateway(progress)
    val content: ContentGateway = demo
    val library = LocalLibrary(application, progress, demo::historySeries)
}
