package com.earthpanda.hongguotv

import android.app.Application
import com.earthpanda.hongguotv.contract.ContentGateway
import com.earthpanda.hongguotv.data.DemoAccount
import com.earthpanda.hongguotv.data.DemoContentGateway
import com.earthpanda.hongguotv.data.PlaybackProgressStore

class HongGuoTvApplication : Application() {
    internal val container by lazy { AppContainer(this) }
}

internal class AppContainer(application: Application) {
    val account = DemoAccount(application)
    val content: ContentGateway = DemoContentGateway(account, PlaybackProgressStore(application))
}
