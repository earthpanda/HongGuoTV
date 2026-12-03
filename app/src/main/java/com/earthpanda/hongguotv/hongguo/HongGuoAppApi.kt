// Ported from N3urda__hongguoTV (GPL-3.0-only): device registration, directory and playback model.
package com.earthpanda.hongguotv.hongguo

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 红果 App 接口客户端：匿名设备注册 -> 完整分集目录 -> 播放模型 -> 可播放地址。
 * 移植自参考项目 kotlin-tv/core 的 ContentRepository / MobilePlayback / DeviceRegister。
 */
internal class HongGuoAppApi(context: Context) {
    private val prefs = context.getSharedPreferences("hongguo-app-identity", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val cdid = prefs.getString("cdid", null) ?: UUID.randomUUID().toString()
        .also { prefs.edit().putString("cdid", it).apply() }

    data class Identity(val values: Map<String, String>, val cookie: String)

    @Volatile
    private var identity: Identity? = null

    private val directorySigner = Signer()
    private val playbackSigner = Signer(mobileV5 = false)

    fun identity(): Identity {
        identity?.let { return it }
        synchronized(this) {
            identity?.let { return it }
            val savedId = prefs.getString("device_id", null)
            val savedInstall = prefs.getString("install_id", null)
            val savedCookie = prefs.getString("cookie", "").orEmpty()
            val ready = if (!savedId.isNullOrBlank() && !savedInstall.isNullOrBlank()) {
                Identity(valuesOf(savedId, savedInstall), savedCookie)
            } else {
                register()
            }
            identity = ready
            return ready
        }
    }

    private fun valuesOf(deviceId: String, installId: String): Map<String, String> =
        VendorConstants.device + mapOf(
            "device_id" to deviceId,
            "iid" to installId,
            "cdid" to cdid,
        )

    private fun register(): Identity {
        val request = DeviceRegister.request(emptyMap())
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("设备注册失败 HTTP ${response.code}")
            val text = response.body?.string().orEmpty()
            val registered = DeviceRegister.parse(text, response.headers("Set-Cookie"))
                ?: throw IOException("设备注册被拒绝")
            val cookie = registered.cookies
                .filterKeys { it in setOf("install_id", "ttreq", "store-region", "store-region-src") }
                .entries.joinToString("; ") { "${it.key}=${it.value}" }
            prefs.edit()
                .putString("device_id", registered.deviceId)
                .putString("install_id", registered.installId)
                .putString("cookie", cookie)
                .apply()
            Log.i(TAG, "设备注册成功 device_id=${registered.deviceId} new=${registered.newUser}")
            return Identity(valuesOf(registered.deviceId, registered.installId), cookie)
        }
    }

    /** 完整分集目录：使用浏览侧签名，不依赖播放设备会话。 */
    fun directory(seriesId: String, expectedCount: Int): List<String> {
        require(seriesId.matches(ID))
        var failure: IOException? = null
        for (host in DIRECTORY_HOSTS) {
            try {
                val signed = directorySigner.sign(
                    "https://$host/reading/bookapi/directory/all_items/v/",
                    VendorConstants.device + mapOf("book_id" to seriesId, "need_version" to "true"),
                )
                val request = Request.Builder().url(signed.url)
                    .header("User-Agent", VendorConstants.VIDEO_UA)
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
                    .get()
                    .build()
                val body = execute(request)
                return EpisodeDirectory.parse(body, expectedCount).also {
                    Log.i(TAG, "分集目录成功 host=$host count=${it.size}")
                }
            } catch (problem: IOException) {
                failure = problem
                Log.w(TAG, "分集目录失败 host=$host ${problem.message}")
            }
        }
        throw IOException("完整分集暂不可用", failure)
    }

    /** 单集可播放地址：先走 App 现行 v5 预加载模型，再回退旧播放模型接口。 */
    fun playbackUrls(episodeId: String): List<String> {
        require(episodeId.matches(ID))
        val who = identity()
        val attempts = listOf<() -> List<Rendition>>(
            { mobileLadder(episodeId, who) },
            { videoTabModel(episodeId, who) },
            { singleVideoModel(episodeId, who) },
        )
        var failure: Exception? = null
        for (attempt in attempts) {
            try {
                val renditions = attempt()
                val playable = renditions
                    .filter { it.url.startsWith("https://") }
                    .sortedByDescending { it.quality }
                val urls = playable
                    .flatMap { listOfNotNull(it.url, it.backupUrl) }
                    .distinct()
                if (urls.isNotEmpty()) {
                    // 加密片源的内容密钥与 URL 一起登记，供本地播放代理解密。
                    for (rendition in playable) {
                        val key = rendition.key ?: continue
                        MediaContentKeys.put(rendition.url, key)
                        rendition.backupUrl?.let { MediaContentKeys.put(it, key) }
                    }
                    Log.i(TAG, "取流成功 episode=$episodeId renditions=${renditions.size} urls=${urls.size} encrypted=${playable.count { it.key != null }}")
                    return urls
                }
            } catch (problem: Exception) {
                failure = problem
                Log.w(TAG, "取流失败 episode=$episodeId ${problem.javaClass.simpleName}: ${problem.message}")
            }
        }
        throw IOException("该分集暂无可用播放地址", failure)
    }

    // --- v5 预加载播放模型 ---

    private fun mobileLadder(id: String, who: Identity): List<Rendition> {
        val now = System.currentTimeMillis()
        val values = mobileQuery(who.values) + mapOf("_rticket" to now.toString())
        val endpoint = "https://$PRIMARY_HOST/novel/player/multi_video_model/preload/v1"
        val root = JSONObject(
            """{"biz_param":{"detail_page_version":0,"device_level":4,"disable_digg_stat":false,""" +
                """"disable_video_relate_book":false,"need_all_video_definition":true,""" +
                """"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,""" +
                """"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"preload"}"""
        )
        val bytes = root.toString().toByteArray(Charsets.UTF_8).gzip()
        val signed = Signer(mobileV5 = true).signPlayback(endpoint, values, bytes, now)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", System.getProperty("http.agent", "okhttp/4.12.0"))
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header("x-ss-stub", md5Hex(bytes))
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = execute(request)
        val json = JSONObject(response)
        PlaybackModelParser.checkStatus(json)
        val data = json.optJSONObject("data") ?: throw IOException("播放模型为空")
        val entries = data.optJSONObject("1004") ?: data
        val raw = entries.optJSONObject(id)?.opt("video_model") ?: entries.opt(id)
            ?: throw IOException("播放模型缺少 video_model")
        val model = PlaybackModelParser.objectValue(raw) ?: throw IOException("播放模型格式异常")
        return compatible(model, acceptable = true)
    }

    /** v5 模型只给一种编码时，按参考项目做法再请求 fallback_api 的 codec_type 1/3 档。 */
    private fun compatible(model: JSONObject, acceptable: Boolean): List<Rendition> {
        val rows = PlaybackModelParser.renditions(model)
        if (rows.isNotEmpty() || !acceptable) return rows
        val endpoint = PlaybackModelParser.fallback(model) ?: return rows
        val collected = rows.toMutableList()
        for (codec in listOf("1", "3")) {
            try {
                val url = endpoint.toHttpUrl().newBuilder()
                    .setQueryParameter("codec_type", codec).build().toString()
                val root = JSONObject(execute(Request.Builder().url(url)
                    .header("Accept", "application/json").get().build()))
                val data = root.optJSONObject("video_info")?.optJSONObject("data") ?: continue
                PlaybackModelParser.renditions(data)
                    .filter { row -> collected.none { it.url == row.url } }
                    .forEach(collected::add)
                if (collected.isNotEmpty()) break
            } catch (problem: Exception) {
                Log.w(TAG, "备用编码档 $codec 失败: ${problem.message}")
            }
        }
        return collected
    }

    private fun mobileQuery(device: Map<String, String>) = linkedMapOf(
        "aid" to "8662", "app_name" to "novelread",
        "version_code" to "74532", "version_name" to "7.4.5.32",
        "update_version_code" to "74532", "manifest_version_code" to "74532",
        "os" to "android", "ssmix" to "a", "channel" to "update_64",
        "device_platform" to "android", "device_type" to "25053RT47C",
        "device_brand" to "Redmi", "os_version" to "16", "os_api" to "36",
        "ac" to "wifi", "language" to "zh", "host_abi" to "arm64-v8a",
        "iid" to device.getValue("iid"), "cdid" to device.getValue("cdid"),
        "device_id" to device.getValue("device_id"),
    )

    // --- 旧播放模型回退 ---

    private fun videoTabModel(id: String, who: Identity): List<Rendition> {
        val now = System.currentTimeMillis()
        val profile = playbackProfile(who) + mapOf("_rticket" to now.toString())
        val extra = mapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024", "source" to "0",
            "from_video_id" to "",
        )
        val signed = playbackSigner.signPlayback(
            "https://$PRIMARY_HOST/reading/bookapi/video_tab/multi_video_model/v1/",
            profile + extra, null, now,
        )
        val request = Request.Builder().url(signed.url).get()
            .header("User-Agent", VendorConstants.PLAYER_UA)
            .header("Accept", "application/json; charset=utf-8")
            .apply {
                signed.headers.forEach { (k, v) -> header(k, v) }
                if (who.cookie.isNotBlank()) header("Cookie", who.cookie)
            }
            .build()
        val json = JSONObject(execute(request))
        PlaybackModelParser.checkStatus(json)
        val data = json.optJSONObject("data") ?: throw IOException("播放模型为空")
        val rows = data.optJSONObject("video_model_data") ?: data
        val entry = rows.optJSONObject(id) ?: throw IOException("播放模型缺少当前分集")
        val model = PlaybackModelParser.objectValue(entry.opt("video_model"))
            ?: throw IOException("播放模型格式异常")
        return PlaybackModelParser.renditions(model)
    }

    private fun singleVideoModel(id: String, who: Identity): List<Rendition> {
        val now = System.currentTimeMillis()
        val allowed = setOf(
            "ac", "channel", "aid", "app_name", "version_code", "version_name",
            "device_platform", "os", "ssmix", "device_type", "device_brand", "language",
            "os_api", "os_version", "manifest_version_code", "resolution", "dpi",
            "update_version_code", "device_id", "iid",
        )
        val profile = who.values.filterKeys { it in allowed } + mapOf(
            "version_code" to "73532", "version_name" to "7.3.5.32",
            "manifest_version_code" to "73532", "update_version_code" to "73532",
        )
        val payload = """{"biz_param":{"need_all_video_definition":true,"video_platform":3},"content_type":1,"video_id":"$id"}"""
            .toByteArray()
        val signed = playbackSigner.signPlayback(
            "https://$PRIMARY_HOST/novel/player/video_model/v1/", profile, payload, now,
        )
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/73532"))
            .header("Accept", "application/json")
            .header("Sdk-Version", "2")
            .header("X-XS-From-Web", "0")
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val json = JSONObject(execute(request))
        PlaybackModelParser.checkStatus(json)
        val data = json.optJSONObject("data") ?: throw IOException("播放模型为空")
        val model = PlaybackModelParser.objectValue(data.opt("video_model"))
            ?: data.takeIf { it.optJSONArray("video_list") != null }
            ?: throw IOException("播放模型格式异常")
        return PlaybackModelParser.renditions(model)
    }

    private fun playbackProfile(who: Identity): Map<String, String> =
        who.values + mapOf(
            "version_code" to "73932", "manifest_version_code" to "73932",
            "update_version_code" to "73932", "pv_player" to "73932",
            "version_name" to "7.3.9.32",
        )

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("响应为空")
            val text = body.string()
            if (text.isBlank()) {
                val networkResponse = response.networkResponse ?: response
                Log.w(
                    TAG,
                    "空白响应 code=${response.code} protocol=${response.protocol} " +
                        "contentLength=${networkResponse.header("Content-Length") ?: "unknown"} " +
                        "contentEncoding=${networkResponse.header("Content-Encoding") ?: "identity"} " +
                        "textLength=${text.length} elapsedMs=${response.receivedResponseAtMillis - response.sentRequestAtMillis}",
                )
                throw IOException("响应为空白")
            }
            Log.i(TAG, "HTTP ${response.code} ${request.url.encodedPath} ${text.length}B")
            return text
        }
    }

    private fun ByteArray.gzip(): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(this) } }.toByteArray()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) }

    private companion object {
        const val TAG = "HongGuoApi"
        val ID = Regex("[0-9]{1,30}")
        const val PRIMARY_HOST = "reading.snssdk.com"
        val DIRECTORY_HOSTS = listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
        )
    }
}
