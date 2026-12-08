package com.example.appupdater

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val MAX_APK_BYTES = 300L * 1024 * 1024
private const val MAX_MANIFEST_BYTES = 32 * 1024

class AvailableRelease internal constructor(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
)

object ReleaseSource {
    private val repositoryPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}")
    private val proxyClient = OkHttpClient.Builder().callTimeout(4, TimeUnit.SECONDS).build()
    private val directClient = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()

    val defaultProxies = listOf("https://ghfast.top/", "https://ghproxy.com/", "https://ghproxy.net/")

    suspend fun check(repository: String, currentCode: Long, proxies: List<String> = defaultProxies): AvailableRelease? {
        require(repositoryPattern.matches(repository)) { "无效的仓库配置" }
        val manifestUrl = "https://github.com/$repository/releases/latest/download/update.json"
        return firstSuccessful(routes(manifestUrl, proxies).map { route ->
            suspend {
                try {
                    fetch(route, manifestUrl, repository, currentCode)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    android.util.Log.i("AppUpdate", "更新线路不可用: ${route.toHttpUrlOrNull()?.host} (${error.javaClass.simpleName})")
                    throw error
                }
            }
        })
    }

    private suspend fun fetch(route: String, manifestUrl: String, repository: String, currentCode: Long): AvailableRelease? =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(route).header("User-Agent", "Android-App-Updater").build()
            val client = if (route == manifestUrl) directClient else proxyClient
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: okhttp3.Response) {
                    try {
                        val value = response.use {
                            if (route == manifestUrl && it.code == 404) {
                                android.util.Log.i("AppUpdate", "当前发布未提供更新信息")
                                return@use null
                            }
                            if (!it.isSuccessful) throw IOException("更新信息请求失败（HTTP ${it.code}）")
                            val body = it.body ?: throw IOException("更新信息为空")
                            if (body.contentLength() > MAX_MANIFEST_BYTES) throw IOException("更新信息过大")
                            val bytes = ByteArrayOutputStream()
                            body.byteStream().use { input ->
                                val buffer = ByteArray(4096)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (bytes.size() + count > MAX_MANIFEST_BYTES) throw IOException("更新信息过大")
                                    bytes.write(buffer, 0, count)
                                }
                            }
                            parse(repository, currentCode, JSONObject(bytes.toString(Charsets.UTF_8.name())))
                        }
                        if (continuation.isActive) continuation.resume(value)
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }

    internal fun routes(url: String, proxies: List<String>): List<String> {
        val valid = proxies.distinct().mapNotNull { prefix ->
            val parsed = prefix.toHttpUrlOrNull() ?: return@mapNotNull null
            if (parsed.scheme != "https" || parsed.query != null || parsed.fragment != null ||
                parsed.username.isNotEmpty() || parsed.password.isNotEmpty()
            ) null else prefix.trimEnd('/') + "/" + url
        }
        return valid + url
    }

    internal fun parse(repository: String, currentCode: Long, manifest: JSONObject): AvailableRelease? {
        require(repositoryPattern.matches(repository)) { "无效的仓库配置" }
        if (manifest.optInt("schemaVersion", 0) != 1) throw IOException("更新信息版本不受支持")
        val versionCode = manifest.optLong("versionCode", 0)
        if (versionCode <= 0) throw IOException("更新版本号无效")
        if (versionCode <= currentCode) return null
        val versionName = manifest.optString("versionName", "").trim()
        if (versionName.isEmpty() || versionName.length > 64 || versionName.any(Char::isISOControl)) {
            throw IOException("更新版本名称无效")
        }
        val url = manifest.optString("apkUrl", "").toHttpUrlOrNull() ?: throw IOException("安装包地址无效")
        val pieces = url.pathSegments
        val repo = repository.split('/')
        if (url.scheme != "https" || url.host != "github.com" || pieces.size != 6 ||
            !pieces[0].equals(repo[0], true) || !pieces[1].equals(repo[1], true) ||
            pieces[2] != "releases" || pieces[3] != "download" ||
            !pieces[5].endsWith(".apk", ignoreCase = true) || url.query != null || url.fragment != null ||
            url.username.isNotEmpty() || url.password.isNotEmpty()
        ) throw IOException("安装包地址无效")
        val hash = manifest.optString("sha256", "")
        if (!hash.matches(Regex("[0-9a-fA-F]{64}"))) throw IOException("安装包校验值无效")
        val size = manifest.optLong("size", 0)
        if (size !in 1..MAX_APK_BYTES) throw IOException("安装包大小无效")
        return AvailableRelease(versionCode, versionName, url.toString(), hash.lowercase(), size)
    }
}
