package com.earthpanda.hongguotv

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import com.earthpanda.hongguotv.gentv.GenTvDesk
import java.security.MessageDigest

/**
 * GHCP 1 provider for the GenTV desktop. Replies at once with the last built desk (or glyph cards on a cold
 * start) and lets [GenTvDesk] rebuild in the background, so the host's one-second deadline is never at risk.
 */
class HongGuoHomeContentService : Service() {
    private val launcher by lazy { ComponentName(this, LanternActivity::class.java) }
    private val desk by lazy { (application as HongGuoTvApplication).desk }
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::reply))

    override fun onBind(intent: Intent) = messenger.binder

    private fun reply(request: Message): Boolean {
        val caller = request.replyTo ?: return true
        if (request.what != REQUEST ||
            packageManager.getPackagesForUid(request.sendingUid)?.contains(GenTvDesk.HOST_PACKAGE) != true ||
            request.data.getInt("protocolMajor") != 1 ||
            request.data.getString("component")?.let(ComponentName::unflattenFromString) != launcher
        ) return true

        val grid = request.data.getBoolean("mediaGrid")
        val built = desk.stored(grid)
        val snapshot = built?.takeIf { !it.personal || hostSignerTrusted() } ?: desk.starter()
        try {
            GenTvDesk.grant(this, snapshot.uris)
            caller.send(Message.obtain(null, SNAPSHOT).apply {
                arg1 = request.arg1
                data = Bundle().apply { putString("snapshot", snapshot.json) }
            })
        } catch (_: RemoteException) {
            // GenTV may have already left the focused icon.
        } catch (problem: SecurityException) {
            Log.w("GenTvDesk", "could not grant desk art: ${problem.message}")
        }
        if (built == null) desk.refresh() else desk.refreshIfStale()
        return true
    }

    /**
     * Viewing history is personal. It is only shown to the GenTV build first seen on this TV (trust on first use,
     * pinned to its signing certificates), so a differently signed package using the same name gets public cards.
     */
    private fun hostSignerTrusted(): Boolean {
        val digest = signerDigest(GenTvDesk.HOST_PACKAGE) ?: return false
        val prefs = getSharedPreferences("gentv_desk", Context.MODE_PRIVATE)
        val pinned = prefs.getString(KEY_HOST_SIGNER, null)
        if (pinned == null) {
            prefs.edit().putString(KEY_HOST_SIGNER, digest).apply()
            return true
        }
        if (pinned != digest) Log.w("GenTvDesk", "GenTV signer changed; desk shows public content only")
        return pinned == digest
    }

    private fun signerDigest(packageName: String): String? = try {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?.takeUnless { it.hasMultipleSigners() }?.signingCertificateHistory?.lastOrNull()?.let(::listOf)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.toList()
                ?.takeIf { it.size == 1 }
        }
        signatures?.single()?.toByteArray()?.let { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private companion object {
        const val REQUEST = 1
        const val SNAPSHOT = 2
        const val KEY_HOST_SIGNER = "host_signer"
    }
}
