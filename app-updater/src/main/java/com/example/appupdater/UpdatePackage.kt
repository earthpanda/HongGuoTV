package com.example.appupdater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.liulishuo.okdownload.DownloadTask
import com.liulishuo.okdownload.core.cause.EndCause
import com.liulishuo.okdownload.core.listener.DownloadListener2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class InvalidUpdate(message: String) : IOException(message)

internal object UpdatePackage {
    private const val PREFS = "app_update_state"
    private const val TARGET = "target_version"
    private const val FILENAME = "filename"
    private val filePattern = Regex("update-[0-9a-f-]+\\.apk")

    fun currentCode(context: Context): Long = packageInfo(context, context.packageName).versionCodeLong()
    fun currentName(context: Context): String = packageInfo(context, context.packageName).versionName.orEmpty()
    private fun directory(context: Context) = File(context.cacheDir, "app-updates")

    fun cleanupInstalled(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getLong(TARGET, 0)
        if (version > 0 && currentCode(context) >= version) {
            clearFiles(context)
            prefs.edit().clear().apply()
        }
    }

    suspend fun download(
        context: Context,
        release: AvailableRelease,
        progress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        clearFiles(context)
        val dir = directory(context).apply { if (!mkdirs() && !isDirectory) throw IOException("无法创建下载目录") }
        coroutineContext.ensureActive()
        val file = File(dir, "update-${UUID.randomUUID()}.apk")
        try {
            progress(0, release.size)
            downloadOne(release.apkUrl, file, release.size, progress)
            verify(context, file, release)
            coroutineContext.ensureActive()
            if (!prefs.edit().putLong(TARGET, release.versionCode).putString(FILENAME, file.name).commit()) {
                throw IOException("无法保存更新状态")
            }
            file
        } catch (cancelled: CancellationException) {
            file.delete()
            throw cancelled
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private suspend fun downloadOne(url: String, file: File, size: Long, progress: (Long, Long) -> Unit) =
        suspendCancellableCoroutine<Unit> { continuation ->
            val written = AtomicLong()
            val task = DownloadTask.Builder(url, file)
                .setConnectionCount(1)
                .setPreAllocateLength(false)
                .setPassIfAlreadyCompleted(false)
                .setAutoCallbackToUIThread(false)
                .setMinIntervalMillisCallbackProcess(200)
                .build()
            continuation.invokeOnCancellation { task.cancel() }
            task.enqueue(object : DownloadListener2() {
                override fun taskStart(task: DownloadTask) = Unit
                override fun fetchProgress(task: DownloadTask, blockIndex: Int, increaseBytes: Long) {
                    val total = written.addAndGet(increaseBytes)
                    if (total > size || total > MAX_APK_BYTES) task.cancel() else progress(total, size)
                }
                override fun taskEnd(task: DownloadTask, cause: EndCause, realCause: Exception?) {
                    if (!continuation.isActive) return
                    if (cause == EndCause.COMPLETED) continuation.resume(Unit)
                    else continuation.resumeWithException(IOException("下载未完成", realCause))
                }
            })
        }

    fun verify(context: Context, file: File, release: AvailableRelease) {
        if (!file.isFile || file.length() != release.size || file.length() > MAX_APK_BYTES) throw InvalidUpdate("安装包大小不匹配")
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (!hash.equals(release.sha256, true)) throw InvalidUpdate("安装包校验失败")
        val manager = context.packageManager
        val flags = signingFlags()
        @Suppress("DEPRECATION")
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: throw InvalidUpdate("安装包无法识别")
        val installed = packageInfo(context, context.packageName, flags)
        if (archive.packageName != context.packageName) throw InvalidUpdate("包名不匹配")
        if (archive.versionCodeLong() != release.versionCode || archive.versionName != release.versionName)
            throw InvalidUpdate("清单版本与安装包不匹配")
        if (archive.versionCodeLong() <= installed.versionCodeLong()) throw InvalidUpdate("版本未提升")
        if (archive.applicationInfo?.minSdkVersion?.let { it > Build.VERSION.SDK_INT } == true)
            throw InvalidUpdate("系统版本不支持")
        val actual = signerHashes(archive)
        if (actual.isEmpty()) throw InvalidUpdate("无法读取安装包证书")
        if (actual != signerHashes(installed)) throw InvalidUpdate("安装包签名不匹配")
    }

    fun requestInstallPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:${context.packageName}")))
            return false
        }
        return true
    }

    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.appupdates", file)
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun clearFiles(context: Context) {
        directory(context).listFiles()?.filter { it.isFile && filePattern.matches(it.name) }?.forEach(File::delete)
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(context: Context, name: String, flags: Int = 0) = context.packageManager.getPackageInfo(name, flags)

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCodeLong() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    internal fun signingFlags() = when {
        Build.VERSION.SDK_INT == 28 -> PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        Build.VERSION.SDK_INT > 28 -> PackageManager.GET_SIGNING_CERTIFICATES
        else -> PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    internal fun signerHashes(info: PackageInfo): Set<String> {
        val signatures = when {
            Build.VERSION.SDK_INT == 28 -> info.signingInfo?.apkContentsSigners ?: info.signatures
            Build.VERSION.SDK_INT > 28 -> info.signingInfo?.apkContentsSigners
            else -> info.signatures
        }
        return signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
