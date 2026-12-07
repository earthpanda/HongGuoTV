package com.earthpanda.hongguotv

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GenTvProtocolTest {
    @Test fun launcherDeclaresExportedGhcpService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val launcher = ComponentName(context, LanternActivity::class.java)
        @Suppress("DEPRECATION")
        val activity = pm.getActivityInfo(launcher, PackageManager.GET_META_DATA)
        assertTrue(activity.enabled && activity.exported)
        assertEquals(1, activity.metaData.getInt("com.gentv.tv.home.PROTOCOL_MAJOR"))
        val serviceName = activity.metaData.getString("com.gentv.tv.home.CONTENT_SERVICE")
        assertEquals(HongGuoHomeContentService::class.java.name, serviceName)
        @Suppress("DEPRECATION")
        val service = pm.getServiceInfo(ComponentName(context.packageName, serviceName!!), 0)
        assertTrue(service.enabled && service.exported)
        @Suppress("DEPRECATION")
        val matches = pm.queryIntentServices(
            Intent("com.gentv.tv.home.BIND_CONTENT").setPackage(context.packageName), 0,
        )
        assertTrue(matches.any { it.serviceInfo.name == serviceName })
    }
}
