package com.example.appupdater

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal class UpdateDialog(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val release: AvailableRelease,
    private val proxies: List<String>,
    private val onDismiss: () -> Unit,
) {
    private val status = TextView(activity).apply {
        text = "发现新版本 ${release.versionName}"
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
    }
    private val detail = TextView(activity).apply {
        text = "安装包大小 ${formatSize(release.size)}"
        textSize = 16f
        setTextColor(0xCCFFFFFF.toInt())
    }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
    }
    private val dialog: AlertDialog
    private var job: Job? = null
    private var readyFile: File? = null
    val isShowing get() = dialog.isShowing

    init {
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(8))
            addView(status)
            addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            addView(progress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(18) })
        }
        dialog = AlertDialog.Builder(activity).setView(body)
            .setPositiveButton("立即更新", null)
            .setNegativeButton("取消") { _, _ -> }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { job?.cancel(); onDismiss() }
    }

    fun show() {
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
                setColor(0xFF1D2228.toInt()); cornerRadius = dp(18).toFloat()
            })
            val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.isFocusable = true
            button.isFocusableInTouchMode = true
            button.setOnClickListener { if (readyFile == null) download() else install() }
            button.requestFocus()
            button.post { if (dialog.isShowing) button.requestFocus() }
        }
        dialog.show()
    }

    private fun download() {
        val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button.isEnabled = false
        status.text = "正在下载 ${release.versionName}"
        detail.text = "0%"
        progress.progress = 0
        progress.visibility = View.VISIBLE
        job = scope.launch {
            try {
                val file = UpdatePackage.download(activity, release, proxies) { downloaded, total ->
                    activity.runOnUiThread {
                        if (dialog.isShowing) {
                            val percent = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                            progress.progress = percent
                            detail.text = "$percent% · ${formatSize(downloaded)} / ${formatSize(total)}"
                        }
                    }
                }
                readyFile = file
                status.text = "下载完成"
                detail.text = "请确认安装更新"
                progress.visibility = View.GONE
                button.text = "安装"
                button.isEnabled = true
                button.requestFocus()
                install()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("AppUpdate", "下载更新失败", error)
                if (dialog.isShowing) {
                    status.text = "下载失败"
                    detail.text = "请检查网络后重新下载"
                    progress.visibility = View.GONE
                    button.text = "重新下载"
                    button.isEnabled = true
                    button.requestFocus()
                }
            }
        }
    }

    private fun install() {
        val file = readyFile ?: return
        val button = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
        button.isEnabled = false
        status.text = "正在检查安装包"
        detail.text = "请稍候…"
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { UpdatePackage.verify(activity, file, release) }
                if (!dialog.isShowing) return@launch
                if (!UpdatePackage.requestInstallPermission(activity)) {
                    status.text = "允许安装应用"
                    detail.text = "请在系统设置中允许安装，返回后点击安装"
                } else {
                    UpdatePackage.install(activity, file)
                    status.text = "请确认安装"
                    detail.text = "请在系统安装界面完成更新"
                }
                button.text = "安装"
                button.isEnabled = true
                button.requestFocus()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("AppUpdate", "安装更新失败", error)
                if (dialog.isShowing) {
                    readyFile = null
                    status.text = "无法安装"
                    detail.text = "请重新下载后重试"
                    button.text = "重新下载"
                    button.isEnabled = true
                    button.requestFocus()
                }
            }
        }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
    private fun formatSize(bytes: Long) = String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
}
