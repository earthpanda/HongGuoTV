package com.example.appupdater

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.liulishuo.okdownload.DownloadTask
import com.liulishuo.okdownload.OkDownload
import com.liulishuo.okdownload.core.cause.EndCause
import com.liulishuo.okdownload.core.listener.DownloadListener2
import kotlinx.coroutines.*
import java.io.File
import kotlin.math.roundToInt

/** Supply a scope bound to the host activity. */
object AppRecommendations {
    fun show(activity: Activity, scope: CoroutineScope, distribution: Distribution) {
        val screen = activity.resources.displayMetrics
        val scale = minOf(screen.widthPixels/1920f, screen.heightPixels/1080f)
        fun pt(n: Int) = (n*scale).roundToInt()
        val local = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val previous = activity.currentFocus
        val panel = FrameLayout(activity)
        val dialog = AlertDialog.Builder(activity).setTitle("应用推荐").setView(panel)
            .setNegativeButton("返回", null).create()
        dialog.setOnDismissListener { local.cancel(); previous?.requestFocus() }
        dialog.show()
        dialog.window?.setLayout(pt(960), pt(760))
        fun load() {
            panel.removeAllViews()
            panel.addView(ProgressBar(activity), FrameLayout.LayoutParams(pt(64), pt(64), Gravity.CENTER))
            local.launch {
                val entries = try {
                    distribution.list(activity)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    panel.removeAllViews()
                    val retry = Button(activity).apply {
                        text = "加载失败，重试"
                        setOnClickListener { load() }
                    }
                    panel.addView(retry)
                    retry.requestFocus()
                    return@launch
                }
                panel.removeAllViews()
                if (entries.isEmpty()) {
                    panel.addView(TextView(activity).apply { text = "暂无推荐应用"; gravity = Gravity.CENTER })
                    return@launch
                }
                val list = ListView(activity)
                list.adapter = object : BaseAdapter() {
                    override fun getCount() = entries.size
                    override fun getItem(position: Int) = entries[position]
                    override fun getItemId(position: Int) = position.toLong()
                    override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                        val row = recycled as? LinearLayout ?: LinearLayout(activity).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(pt(24),pt(16),pt(24),pt(16))
                            addView(ImageView(activity),pt(76),pt(76))
                            addView(TextView(activity).apply {
                                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,pt(30).toFloat())
                                setPadding(pt(24),0,0,0)
                                isSingleLine = true
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            },LinearLayout.LayoutParams(0,-2,1f))
                        }
                        val item = entries[position]
                        val image = row.getChildAt(0) as ImageView
                        (image.tag as? Job)?.cancel()
                        image.setImageDrawable(null)
                        image.tag = local.launch {
                            try { image.setImageBitmap(distribution.icon(item)) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { /* Keep the name visible. */ }
                        }
                        (row.getChildAt(1) as TextView).text = item.name + "   " + item.release.versionName
                        return row
                    }
                }
                list.setRecyclerListener { row ->
                    val image = (row as LinearLayout).getChildAt(0) as ImageView
                    (image.tag as? Job)?.cancel()
                    image.setImageDrawable(null)
                }
                list.setOnItemClickListener { _, _, index, _ -> actions(activity, local, entries[index]) }
                panel.addView(list)
                list.requestFocus()
            }
        }
        load()
    }

    private fun actions(activity: Activity, scope: CoroutineScope, item: Candidate) {
        val release = item.release
        val file = File(activity.filesDir, "recommended/" + release.sha256 + ".apk")
        val bar = ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal).apply { max=100 }
        val dialog = AlertDialog.Builder(activity).setTitle(item.name).setMessage("正在检查")
            .setView(bar).setPositiveButton("下载", null).setNegativeButton("返回",null)
            .setNeutralButton("取消下载",null).create()
        dialog.show()
        val primary = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        val cancel = dialog.getButton(DialogInterface.BUTTON_NEUTRAL)
        var active: DownloadTask? = null
        var generation = 0
        fun stop() {
            generation++
            active?.cancel()
            active = null
        }
        val completion = scope.coroutineContext[Job]?.invokeOnCompletion {
            activity.runOnUiThread { if (dialog.isShowing) dialog.dismiss() }
        }
        dialog.setOnDismissListener { completion?.dispose(); stop() }
        primary.isEnabled = false
        cancel.visibility = View.GONE
        file.parentFile?.mkdirs()
        fun task() = DownloadTask.Builder(release.apkUrl,file)
            .setConnectionCount(1).setPreAllocateLength(false)
            .setPassIfAlreadyCompleted(false).setAutoCallbackToUIThread(true)
            .setMinIntervalMillisCallbackProcess(200).build()
        fun clear() {
            stop()
            OkDownload.with().breakpointStore().remove(task().id)
            file.delete()
            bar.progress = 0
        }
        fun ready() {
            primary.text = "安装"
            primary.isEnabled = true
            bar.progress = 100
            dialog.setMessage("下载完成，请确认安装")
            primary.requestFocus()
            primary.setOnClickListener {
                val current = generation
                primary.isEnabled = false
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { item.verify(activity,file) }
                        if (current == generation && dialog.isShowing) {
                            if (UpdatePackage.requestInstallPermission(activity)) {
                                UpdatePackage.install(activity,file)
                                dialog.dismiss()
                            } else dialog.setMessage("允许安装后请返回重试")
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { dialog.setMessage("无法安装，请取消并重新检查") }
                    finally { primary.isEnabled = true }
                }
            }
        }

        fun verifyReady() {
            val current = generation
            primary.isEnabled = false
            dialog.setMessage("正在校验")
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { item.verify(activity,file) }
                    if (current == generation) ready()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (current == generation) {
                        clear()
                        dialog.setMessage("校验失败，请重新下载")
                        primary.text = "重试"
                        primary.isEnabled = true
                    }
                }
            }
        }
        fun startDownload() {
            if (active != null) {
                stop()
                dialog.setMessage("已暂停")
                primary.text = "继续"
                return
            }
            val remaining = (release.size - file.length()).coerceAtLeast(0)
            if (file.parentFile?.usableSpace?.let { it < remaining + 8L * 1024 * 1024 } == true) {
                dialog.setMessage("存储空间不足，清理后重试")
                primary.text = "重试"
                return
            }
            val current = ++generation
            val download = task()
            active = download
            cancel.visibility = View.VISIBLE
            primary.text = "暂停"
            dialog.setMessage(if (bar.progress > 0) "正在续传 ${bar.progress}%" else "正在下载")
            download.enqueue(object : DownloadListener2() {
                override fun taskStart(task: DownloadTask) = Unit
                override fun fetchProgress(task: DownloadTask, blockIndex: Int, increaseBytes: Long) {
                    if (current != generation) return
                    val done = task.info?.totalOffset ?: return
                    if (done <= 0L) return
                    if (done > release.size) {
                        clear()
                        dialog.setMessage("下载大小异常")
                        primary.text = "重试"
                        return
                    }
                    bar.progress = (done * 100 / release.size).toInt()
                    dialog.setMessage("下载中 " + bar.progress + "%")
                }
                override fun taskEnd(task: DownloadTask, cause: EndCause, realCause: Exception?) {
                    if (current != generation) return
                    active = null
                    if (cause == EndCause.COMPLETED) verifyReady()
                    else {
                        dialog.setMessage("下载中断")
                        primary.text = "重试"
                    }
                }
            })
        }
        cancel.setOnClickListener { clear(); dialog.dismiss() }
        scope.launch {
            val installed = withContext(Dispatchers.IO) { item.installed(activity) }
            if (!dialog.isShowing) return@launch
            when {
                installed != null && installed.second != item.signers -> dialog.setMessage("应用签名不匹配")
                installed != null && (installed.first >= release.versionCode || !item.compatible()) -> {
                    clear()
                    dialog.setMessage("已安装")
                    primary.text = "打开"
                    primary.isEnabled = true
                    primary.setOnClickListener {
                        val pm = activity.packageManager
                        val intent = pm.getLeanbackLaunchIntentForPackage(item.pkg) ?: pm.getLaunchIntentForPackage(item.pkg)
                        if (intent == null) dialog.setMessage("没有可用的启动入口")
                        else try { activity.startActivity(intent); dialog.dismiss() }
                        catch (_: Exception) { dialog.setMessage("无法打开应用") }
                    }
                }
                !item.compatible() -> dialog.setMessage("当前设备不支持此版本")
                else -> {
                    primary.setOnClickListener { startDownload() }
                    primary.text = if (installed == null) "下载" else "升级"
                    dialog.setMessage(release.versionName)
                    if (file.exists()) {
                        cancel.visibility = View.VISIBLE
                        if (file.length() == release.size) {
                            verifyReady()
                            return@launch
                        }
                        else {
                            val offset = withContext(Dispatchers.IO) {
                                OkDownload.with().breakpointStore().get(task().id)?.totalOffset ?: 0L
                            }
                            if (offset !in 1..file.length() || file.length() > release.size) clear()
                            else {
                                primary.text = "继续"
                                bar.progress = (offset*100/release.size).toInt()
                                dialog.setMessage("可继续下载 ${bar.progress}%")
                            }
                        }
                    }
                    primary.isEnabled = true
                }
            }
            if (primary.isEnabled) primary.requestFocus()
        }
    }
}
