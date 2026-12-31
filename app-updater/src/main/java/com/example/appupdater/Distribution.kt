package com.example.appupdater

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class Distribution(origin: String, trusted: Set<String>) {
    private val base = origin.trimEnd('/').toHttpUrl()
    private val certificates = trusted.map { it.lowercase() }.toSet()
    private val iconSlots = kotlinx.coroutines.sync.Semaphore(3)
    private val icons by lazy {
        object : android.util.LruCache<String, android.graphics.Bitmap>(2 * 1024 * 1024) {
            override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
        }
    }
    private val client = OkHttpClient.Builder().followRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()

    init {
        val debugLoopback = BuildConfig.DEBUG && base.host == "127.0.0.1"
        require((base.isHttps || debugLoopback) && base.encodedPath == "/" && base.query == null && base.fragment == null &&
            base.username.isEmpty() && base.password.isEmpty())
    }

    private fun get(path: String, limit: Int, optional: Boolean = false): ByteArray? {
        val request = Request.Builder().url(base.toString() + path).build()
        return client.newCall(request).execute().use { response ->
            if (BuildConfig.DEBUG && path.endsWith("/update.json")) {
                android.util.Log.i("AppUpdate", "更新检查 GET ${request.url.encodedPath} HTTP ${response.code}")
            }
            val source = checkNotNull(response.body).source()
            require(!source.request(limit.toLong()+1))
            val bytes = source.readByteArray()
            if (optional && response.code == 404 &&
                JSONObject(bytes.decodeToString()).optString("code") == "NO_RELEASE") return null
            check(response.code == 200)
            bytes
        }
    }

    internal fun parse(m: JSONObject, expected: String): Candidate {
        require(m.getInt("schemaVersion") == 1 && m.getInt("distributionVersion") == 1)
        require(m.getString("packageName") == expected && expected.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")))
        val hash = m.getString("sha256").lowercase()
        require(hash.matches(Regex("[a-f0-9]{64}")))
        val url = m.getString("apkUrl")
        require(url == base.toString() + "v1/files/" + hash + ".apk")
        val release = AvailableRelease(m.getLong("versionCode"), m.getString("versionName"), url, hash, m.getLong("size"))
        require(release.versionCode > 0 && release.size in 1..MAX_APK_BYTES &&
            release.versionName.isNotBlank() && release.versionName.length <= 64)
        fun strings(key: String) = m.getJSONArray(key).let { a ->
            (0 until a.length()).map { a.getString(it) }.toSet().also { require(it.size == a.length()) }
        }
        val signers = strings("signerSha256").map { it.lowercase() }.toSet()
        require(signers.isNotEmpty() && signers.all { it.matches(Regex("[a-f0-9]{64}")) })
        val sdk = m.getInt("minSdk")
        require(sdk > 0)
        val abis = strings("supportedAbis")
        require(abis.all { it.matches(Regex("[a-zA-Z0-9_-]+")) })
        return Candidate(expected, release, signers, sdk, abis)
    }

    suspend fun checkUpdate(context: Context): AvailableRelease? = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val json = get("v1/apps/$pkg/update.json", 32768, true) ?: return@withContext null
        val candidate = parse(JSONObject(json.decodeToString()), pkg)
        require(candidate.compatible() && candidate.signers == candidate.installed(context)?.second)
        candidate.release.takeIf { it.versionCode > UpdatePackage.currentCode(context) }
    }

    internal suspend fun list(context: Context) = withContext(Dispatchers.IO) {
        val path = "v1/recommendations?client=" + context.packageName
        val items = JSONObject(get(path, 1024*1024)!!.decodeToString()).getJSONArray("items")
        (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val icon = item.getString("iconUrl")
            val prefix = base.toString() + "v1/icons/"
            require(icon.startsWith(prefix) && icon.removePrefix(prefix).matches(Regex("[a-f0-9]{64}\\.png")))
            parse(item.getJSONObject("release"), item.getString("id")).copy(
                name = item.getString("name"), iconPath = icon.removePrefix(base.toString()))
        }.filter { it.pkg != context.packageName && certificates.containsAll(it.signers) }
    }

    internal suspend fun icon(item: Candidate) = withContext(Dispatchers.IO) {
        iconSlots.withPermit {
            icons.get(item.iconPath) ?: run {
                val bytes = get(item.iconPath, 2 * 1024 * 1024)!!
                val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                require(options.outWidth in 1..512 && options.outHeight in 1..512)
                options.inJustDecodeBounds = false
                while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 192) {
                    options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?.also { icons.put(item.iconPath, it) }
            }
        }
    }
}

internal data class Candidate(
    val pkg: String, val release: AvailableRelease, val signers: Set<String>,
    val minSdk: Int, val abis: Set<String>, val name: String = "", val iconPath: String = ""
) {
    fun compatible() = minSdk <= Build.VERSION.SDK_INT && (abis.isEmpty() || Build.SUPPORTED_ABIS.any { it in abis })

    @Suppress("DEPRECATION")
    fun installed(context: Context): Pair<Long,Set<String>>? = try {
        val info = context.packageManager.getPackageInfo(pkg, UpdatePackage.signingFlags())
        info.versionCodeLong() to UpdatePackage.signerHashes(info)
    } catch (_: PackageManager.NameNotFoundException) { null }

    @Suppress("DEPRECATION")
    fun verify(context: Context, file: File) {
        require(file.length() == release.size && compatible())
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use {
            val buffer = ByteArray(65536)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                digest.update(buffer,0,n)
            }
        }
        require(digest.digest().hex() == release.sha256)
        val info = requireNotNull(context.packageManager.getPackageArchiveInfo(file.path, UpdatePackage.signingFlags()))
        require(info.packageName == pkg && info.versionCodeLong() == release.versionCode &&
            info.versionName == release.versionName && UpdatePackage.signerHashes(info) == signers &&
            info.applicationInfo?.minSdkVersion == minSdk)
        installed(context)?.let { require(it.first < release.versionCode && it.second == signers) }
    }

    @Suppress("DEPRECATION")
    private fun android.content.pm.PackageInfo.versionCodeLong() =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
