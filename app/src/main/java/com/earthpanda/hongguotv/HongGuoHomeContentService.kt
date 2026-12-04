package com.earthpanda.hongguotv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import org.json.JSONArray
import org.json.JSONObject

internal enum class HomeShortcut(val id: String, val title: Int) {
    RECOMMEND("recommend", R.string.home_shortcut_recommend),
    HISTORY("history", R.string.home_shortcut_history),
    SHORT_DRAMA("short-drama", R.string.home_shortcut_short_drama);

    companion object {
        const val ACTION_EXTRA = "com.gentv.tv.home.ACTION_ID"
    }
}

/** Publishes static GHCP shortcuts. Viewing history is read only inside the app. */
class HongGuoHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, LanternActivity::class.java) }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::reply))

    override fun onBind(intent: Intent) = messenger.binder

    private fun reply(request: Message): Boolean {
        val caller = request.replyTo ?: return true
        if (request.what != 1 ||
            packageManager.getPackagesForUid(request.sendingUid)?.contains("com.gentv.tv") != true ||
            request.data.getInt("protocolMajor") != 1 ||
            request.data.getString("component")?.let(ComponentName::unflattenFromString) != launcher
        ) return true

        val items = JSONArray()
        for (shortcut in HomeShortcut.entries) {
            items.put(
                JSONObject()
                    .put("id", shortcut.id)
                    .put("title", getString(shortcut.title))
                    .put("activity", launcher.flattenToShortString())
                    .put("actionId", shortcut.id),
            )
        }
        val snapshot = JSONObject()
            .put("protocolMajor", 1)
            .put("snapshotId", "hongguo-shortcuts-v1")
            .put("template", "media_row")
            .put("title", getString(R.string.app_name))
            .put("privacy", "public")
            .put("ttlSeconds", 300)
            .put("items", items)

        try {
            caller.send(Message.obtain(null, 2).apply {
                arg1 = request.arg1
                data = Bundle().apply { putString("snapshot", snapshot.toString()) }
            })
        } catch (_: RemoteException) {
            // GenTV may have already left the focused row.
        }
        return true
    }
}
