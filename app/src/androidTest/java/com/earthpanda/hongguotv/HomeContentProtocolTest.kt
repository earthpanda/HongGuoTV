package com.earthpanda.hongguotv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.earthpanda.hongguotv.homecontent.DeskArtProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class HomeContentProtocolTest {
    @Test fun launcherDeclaresExportedContentService() {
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

        @Suppress("DEPRECATION")
        val provider = pm.getProviderInfo(ComponentName(context, DeskArtProvider::class.java), 0)
        assertTrue(provider.enabled && provider.exported && provider.readPermission == null)
    }

    @Test fun callerReceivesSnapshotAndCanReadItsImages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connected = CountDownLatch(1)
        val replied = CountDownLatch(1)
        val service = AtomicReference<IBinder>()
        val response = AtomicReference<String>()
        val thread = HandlerThread("content-test").apply { start() }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.set(binder)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val bound = context.bindService(Intent(context, HongGuoHomeContentService::class.java), connection, Context.BIND_AUTO_CREATE)
        assertTrue(bound)
        try {
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            val reply = Messenger(Handler(thread.looper) { message ->
                if (message.what == 2) {
                    response.set(message.data.getString("snapshot"))
                    replied.countDown()
                }
                true
            })
            val request = Message.obtain(null, 1).apply {
                replyTo = reply
                data = Bundle().apply {
                    putInt("protocolMajor", 1)
                    putString("component", ComponentName(context, LanternActivity::class.java).flattenToShortString())
                }
            }
            Messenger(service.get()).send(request)
            assertTrue(replied.await(5, TimeUnit.SECONDS))
            val snapshot = JSONObject(response.get())
            assertTrue(snapshot.getString("privacy") in listOf("public", "personal"))
            val items = snapshot.getJSONArray("items")
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                for (field in listOf("image", "icon")) {
                    if (item.has(field)) context.contentResolver.openInputStream(Uri.parse(item.getString(field))).use {
                        assertTrue(it != null && it.read() >= 0)
                    }
                }
            }
        } finally {
            context.unbindService(connection)
            thread.quitSafely()
        }
    }
}
