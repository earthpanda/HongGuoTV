package com.earthpanda.hongguotv

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import com.earthpanda.hongguotv.homecontent.HomeDesk

class HongGuoHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, LanternActivity::class.java) }
    private val desk by lazy { (application as HongGuoTvApplication).desk }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::reply))

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences("home_content_desk", Context.MODE_PRIVATE).edit().remove("host_signer").apply()
        deleteSharedPreferences("home_content_callers")
    }

    override fun onBind(intent: Intent) = messenger.binder

    private fun reply(request: Message): Boolean {
        val caller = request.replyTo ?: return true
        if (request.what != REQUEST ||
            request.data.getInt("protocolMajor") != 1 ||
            request.data.getString("component")?.let(ComponentName::unflattenFromString) != launcher
        ) return true

        val grid = request.data.getBoolean("mediaGrid")
        val built = desk.stored(grid)
        val snapshot = built ?: desk.starter()
        try {
            caller.send(Message.obtain(null, SNAPSHOT).apply {
                arg1 = request.arg1
                data = Bundle().apply { putString("snapshot", snapshot.json) }
            })
        } catch (_: RemoteException) {
        } catch (problem: SecurityException) {
            Log.w("HomeDesk", "could not send content: ${problem.message}")
        }
        if (built == null) desk.refresh() else desk.refreshIfStale()
        return true
    }

    private companion object {
        const val REQUEST = 1
        const val SNAPSHOT = 2
    }
}
