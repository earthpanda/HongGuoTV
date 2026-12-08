package com.example.appupdater

import android.content.Context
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
        repository: String,
        proxies: List<String> = ReleaseSource.defaultProxies,
        interactive: Boolean = true,
    ) {
        if (dialogs[activity]?.isShowing == true) return
        checks[activity]?.let { ongoing ->
            if (interactive) {
                ongoing.interactive = true
                Toast.makeText(activity, "正在检查更新", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val state = CheckState(interactive)
        checks[activity] = state
        if (interactive) Toast.makeText(activity, "正在检查更新", Toast.LENGTH_SHORT).show()
        state.job = scope.launch(Dispatchers.Main.immediate) {
            try {
                val release = check(activity, repository, proxies)
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (release == null) {
                    Log.i("AppUpdate", "没有新版本")
                    if (state.interactive) Toast.makeText(activity, "暂时没有更新", Toast.LENGTH_SHORT).show()
                } else {
                    Log.i("AppUpdate", "发现新版本 ${release.versionName}")
                    val dialog = UpdateDialog(activity, scope, release, proxies) { dialogs.remove(activity) }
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
            } finally { checks.remove(activity) }
        }
    }

    suspend fun check(context: Context, repository: String, proxies: List<String> = ReleaseSource.defaultProxies): AvailableRelease? =
        ReleaseSource.check(repository, UpdatePackage.currentCode(context), proxies)

    fun cleanupInstalled(context: Context) = UpdatePackage.cleanupInstalled(context)
}
