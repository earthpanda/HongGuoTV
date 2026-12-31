package com.example.appupdater

import android.app.Activity
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.WeakHashMap

object AppUpdater {
    private class CheckState(var interactive: Boolean, var job: Job? = null)
    private val checks = WeakHashMap<Activity, CheckState>()
    private val dialogs = WeakHashMap<Activity, UpdateDialog>()

    fun checkAndPrompt(
        activity: Activity,
        scope: CoroutineScope,
        interactive: Boolean = true,
        distribution: Distribution? = null,
    ) {
        if (dialogs[activity]?.isShowing == true) return
        if (distribution == null) {
            if (interactive) Toast.makeText(activity, "更新服务尚未配置", Toast.LENGTH_SHORT).show()
            return
        }
        checks[activity]?.let { ongoing ->
            if (!interactive || ongoing.interactive) return
            ongoing.job?.cancel()
        }
        val state = CheckState(interactive)
        checks[activity] = state
        if (interactive) Toast.makeText(activity, "正在检查更新", Toast.LENGTH_SHORT).show()
        state.job = scope.launch(Dispatchers.Main.immediate) {
            try {
                val release = distribution.checkUpdate(activity)
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (release == null) {
                    Log.i("AppUpdate", "没有新版本")
                    if (state.interactive) Toast.makeText(activity, "暂时没有更新", Toast.LENGTH_SHORT).show()
                } else {
                    Log.i("AppUpdate", "发现新版本 ${release.versionName}")
                    val dialog = UpdateDialog(activity, scope, release) { dialogs.remove(activity) }
                    dialogs[activity] = dialog
                    dialog.show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AppUpdate", "检查更新失败", error)
                if (state.interactive && !activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(activity, "检查更新失败，请稍后重试", Toast.LENGTH_SHORT).show()
                }
            } finally { if (checks[activity] === state) checks.remove(activity) }
        }
    }

    fun cleanupInstalled(context: android.content.Context) = UpdatePackage.cleanupInstalled(context)
}
