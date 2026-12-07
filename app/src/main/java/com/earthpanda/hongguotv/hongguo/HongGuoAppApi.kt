// Ported from N3urda__hongguoTV (GPL-3.0-only): device registration, directory and playback model.
package com.earthpanda.hongguotv.hongguo

import android.content.Context
import android.util.Log
import com.earthpanda.hongguotv.safeUpstream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONException

/**
 * 红果 App 接口客户端：匿名设备注册 -> 完整分集目录 -> 播放模型 -> 可播放地址。
 * 移植自参考项目 kotlin-tv/core 的 ContentRepository / MobilePlayback / DeviceRegister。
 */
internal class HongGuoAppApi(context: Context) {
    enum class PlaybackRoute(val id: String) {
        LVGUO("lvguo-dynamic"),
        PRELOAD("hongguo-preload"),
        VIDEO_TAB("hongguo-video-tab"),
        SINGLE("hongguo-single"),
    }

    class PlaybackHttpException(val status: Int) : IOException("HTTP $status")
    class EmptyPlaybackResponse : IOException("响应为空白")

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
    private val mobilePlaybackSigner = Signer(mobileV5 = true)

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

    /** Anonymous app catalogue, using the registered profile shared with playback. */
    suspend fun catalogPage(genre: String, offset: Int, sessionId: String, host: String): JSONObject {
        require(genre in setOf("short_play", "comic_series", "ai_series"))
        require(host in setOf(HOST_A, HOST_B))
        require(offset >= 0 && sessionId.length <= 512)
        val who = withContext(Dispatchers.IO) { identity() }
        val scene = if (genre == "short_play") "default" else genre
        val selections = JSONObject().put("genre", JSONArray().put(genre)).put("sort", JSONArray().put("online_time"))
        for (key in listOf("gender", "category_dim_theme", "category_dim_role", "category_dim_epoch", "online_time", "creation_status")) {
            selections.put(key, JSONArray())
        }
        val payload = JSONObject().put("req_scene", scene).put("offset", offset).put("limit", 18)
            .put("req_type", "only_content").put("need_selector_panel", false)
            .put("client_req_type", if (offset > 0) 2 else 3).put("session_id", sessionId)
            .put("filter_ids", "").put("select_items", selections).toString().toByteArray(Charsets.UTF_8)
        val signed = playbackSigner.signPlayback("https://$host/reading/distribution/category/landpage/v/", playbackProfile(who), payload)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/73932"))
            .header("Accept", "application/json")
            .apply { signed.headers.forEach { (key, value) -> header(key, value) } }
            .apply { if (who.cookie.isNotBlank()) header("Cookie", who.cookie) }
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        val result = try { JSONObject(executePlayback(request, timeoutMs = 6_000)) } catch (problem: JSONException) {
            throw IOException("分类响应格式无效", problem)
        }
        if (result.optInt("code", result.optInt("Code", 0)) != 0) throw IOException("分类请求被拒绝")
        return result.optJSONObject("data") ?: throw IOException("分类响应缺少数据")
    }

    suspend fun catalogRequest(path: String, parameters: Map<String, String>): JSONObject {
        require(path in setOf("/reading/bookapi/plan/v", "/reading/bookapi/bookmall/cell/change/v", "/reading/bookapi/search/tab/v"))
        val who = withContext(Dispatchers.IO) { identity() }
        var failure: IOException? = null
        for (host in listOf(PRIMARY_HOST, HOST_A, HOST_B)) {
            try {
                val signed = playbackSigner.signPlayback("https://$host$path", playbackProfile(who) + parameters)
                val request = Request.Builder().url(signed.url)
                    .apply { signed.headers.forEach { (key, value) -> header(key, value) } }
                    .header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/73932"))
                    .apply { if (who.cookie.isNotBlank()) header("Cookie", who.cookie) }
                    .get().build()
                val result = try { JSONObject(executePlayback(request, timeoutMs = 6_000)) } catch (error: JSONException) {
                    throw IOException("内容响应格式无效", error)
                }
                if (result.optInt("code", result.optInt("Code", 0)) != 0) throw IOException("内容请求被拒绝")
                return result
            } catch (error: PlaybackHttpException) {
                if (error.status in setOf(401, 403, 429)) throw error
                failure = error
            } catch (error: IOException) { failure = error }
        }
        throw IOException("App 内容暂不可用", failure)
    }

    suspend fun playbackUrls(episodeId: String, route: PlaybackRoute): List<PlaybackMedia> {
        if (!episodeId.matches(ID)) return emptyList()
        val who = identity()
        currentCoroutineContext().ensureActive()
        val renditions = when (route) {
            PlaybackRoute.LVGUO -> multiVideoModel(
                episodeId, who, "https://$HOST_A/novel/player/multi_video_model/default/v1/",
                scene = "default", deviceLevel = 1, lvguo = true,
            )
            PlaybackRoute.PRELOAD -> multiVideoModel(
                episodeId, who, "https://$PRIMARY_HOST/novel/player/multi_video_model/preload/v1",
                scene = "preload", deviceLevel = 4,
            )
            PlaybackRoute.VIDEO_TAB -> videoTabModel(episodeId, who)
            PlaybackRoute.SINGLE -> singleVideoModel(episodeId, who, PRIMARY_HOST)
        }
        return mediaUrls(renditions)
    }

    private fun mediaUrls(renditions: List<Rendition>): List<PlaybackMedia> =
        renditions.sortedByDescending { it.quality }.flatMap { rendition ->
            val urls = (listOf(rendition.url) + rendition.backupUrls)
                .filter { it.toHttpUrlOrNull()?.let(::safeUpstream) == true }
            urls.map { PlaybackMedia(it, rendition.key, rendition.quality) }
        }.distinctBy(PlaybackMedia::url)

    suspend fun resolveMultiVideo(
        vid: String,
        endpoint: String,
        scene: String,
        userAgent: String,
        deviceLevel: Int,
        parameters: Map<String, String> = emptyMap(),
    ): List<PlaybackMedia> {
        if (!vid.matches(ID)) return emptyList()
        val who = identity()
        currentCoroutineContext().ensureActive()
        return mediaUrls(multiVideoModel(
            vid, who, endpoint, scene, deviceLevel, userAgent = userAgent, parameters = parameters,
        ))
    }

    suspend fun resolveSingleVideo(vid: String, host: String): List<PlaybackMedia> {
        if (!vid.matches(ID)) return emptyList()
        val who = identity()
        currentCoroutineContext().ensureActive()
        return mediaUrls(singleVideoModel(vid, who, host))
    }

    suspend fun resolveVideoTab(
        vid: String,
        host: String,
        userAgent: String,
        parameters: Map<String, String> = emptyMap(),
    ): List<PlaybackMedia> {
        if (!vid.matches(ID)) return emptyList()
        val who = identity()
        currentCoroutineContext().ensureActive()
        return mediaUrls(videoTabModel(vid, who, host, userAgent, parameters, mobile = true))
    }

    private suspend fun multiVideoModel(
        id: String,
        who: Identity,
        endpoint: String,
        scene: String,
        deviceLevel: Int,
        lvguo: Boolean = false,
        userAgent: String = System.getProperty("http.agent") ?: "okhttp/4.12.0",
        parameters: Map<String, String> = emptyMap(),
    ): List<Rendition> {
        val now = System.currentTimeMillis()
        val values = if (lvguo) lvguoQuery(who)
            else mobileQuery(who.values) + mapOf("_rticket" to now.toString()) + parameters
        val root = JSONObject(
            """{"biz_param":{"detail_page_version":0,"device_level":$deviceLevel,"disable_digg_stat":false,""" +
                """"disable_video_relate_book":false,"need_all_video_definition":true,""" +
                """"need_mp4_align":false,"use_os_player":false,"use_server_dns":false,""" +
                """"video_platform":1024},"mixed_video_id_map":{"1004":["$id"]},"dr_scene":"$scene"}"""
        )
        if (lvguo) root.put("video_id", id).put("content_type", 1)
        val bytes = root.toString().toByteArray(Charsets.UTF_8).gzip()
        val signed = mobilePlaybackSigner.signPlayback(endpoint, values, bytes, now)
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", if (lvguo) LVGUO_UA else userAgent)
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header("x-ss-stub", md5Hex(bytes))
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return resolveModel(request, id)
    }

    private suspend fun resolveModel(request: Request, id: String, single: Boolean = false): List<Rendition> {
        val json = JSONObject(executePlayback(request))
        PlaybackModelParser.checkStatus(json)
        val data = json.optJSONObject("data") ?: throw IOException("播放模型为空")
        val entries = data.optJSONObject("1004") ?: data.optJSONObject("video_model_data") ?: data
        val model = entries.optJSONObject(id)?.let(PlaybackModelParser::model)
            ?: (entries.opt(id) as? String)?.let(PlaybackModelParser::objectValue)
            ?: data.takeIf { single }?.let(PlaybackModelParser::model)
            ?: throw IOException("播放模型缺少当前分集")
        val rows = PlaybackModelParser.renditions(model)
        if (rows.isNotEmpty()) return rows
        val fallback = PlaybackModelParser.fallback(model)?.toHttpUrlOrNull()
            ?.takeIf(::safeUpstream) ?: return emptyList()
        for (codec in listOf(null, "1", "3")) {
            val url = if (codec == null) fallback
                else fallback.newBuilder().setQueryParameter("codec_type", codec).build()
            try {
                val root = JSONObject(executePlayback(Request.Builder().url(url)
                    .header("Accept", "application/json").get().build()))
                val data = root.optJSONObject("video_info")?.optJSONObject("data") ?: continue
                val candidates = PlaybackModelParser.renditions(data)
                if (candidates.isNotEmpty()) return candidates
            } catch (problem: IOException) {
                if (problem is PlaybackHttpException && problem.status in setOf(401, 403, 429)) throw problem
                Log.w(TAG, "fallback host=${fallback.host} codec=$codec reason=${problem.javaClass.simpleName}")
            } catch (_: JSONException) {
                Log.w(TAG, "fallback host=${fallback.host} codec=$codec reason=invalid_json")
            }
        }
        return emptyList()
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

    private fun lvguoQuery(who: Identity): Map<String, String> = who.values + mapOf(
        "_rticket" to "0", "channel" to "vivo_8662_64",
        "version_code" to "74332", "version_name" to "7.4.3.32",
        "manifest_version_code" to "74332", "update_version_code" to "74332", "pv_player" to "74332",
        "resolution" to "1920*1080", "dpi" to "280", "host_abi" to "arm64-v8a",
        "device_type" to "PGT-AN10", "device_brand" to "HONOR", "os_api" to "31", "os_version" to "12",
        "rom_version" to "V417IR+release-keys",
    )

    // --- 旧播放模型回退 ---

    private suspend fun videoTabModel(
        id: String,
        who: Identity,
        host: String = PRIMARY_HOST,
        userAgent: String = VendorConstants.PLAYER_UA,
        parameters: Map<String, String> = emptyMap(),
        mobile: Boolean = false,
    ): List<Rendition> {
        val now = System.currentTimeMillis()
        val profile = (if (mobile) mobileQuery(who.values) else playbackProfile(who)) +
            mapOf("_rticket" to now.toString())
        val extra = mapOf(
            "video_id" to id, "video_id_type" to "0", "device_level" to "1",
            "need_all_video_definition" to "1", "need_mp4_align" to "0",
            "use_os_player" to "0", "video_platform" to "1024", "source" to "0",
            "from_video_id" to "",
        )
        val signer = if (mobile) mobilePlaybackSigner else playbackSigner
        val signed = signer.signPlayback(
            "https://$host/reading/bookapi/video_tab/multi_video_model/v1/",
            profile + extra + parameters, null, now,
        )
        val request = Request.Builder().url(signed.url).get()
            .header("User-Agent", userAgent)
            .header("Accept", "application/json; charset=utf-8")
            .apply {
                signed.headers.forEach { (k, v) -> header(k, v) }
                if (who.cookie.isNotBlank()) header("Cookie", who.cookie)
            }
            .build()
        return resolveModel(request, id)
    }

    private suspend fun singleVideoModel(id: String, who: Identity, host: String): List<Rendition> {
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
            "https://$host/novel/player/video_model/v1/", profile, payload, now,
        )
        val request = Request.Builder().url(signed.url)
            .header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/73532"))
            .header("Accept", "application/json")
            .header("Sdk-Version", "2")
            .header("X-XS-From-Web", "0")
            .apply { signed.headers.forEach { (k, v) -> header(k, v) } }
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return resolveModel(request, id, single = true)
    }

    private fun playbackProfile(who: Identity): Map<String, String> =
        who.values + mapOf(
            "version_code" to "73932", "manifest_version_code" to "73932",
            "update_version_code" to "73932", "pv_player" to "73932",
            "version_name" to "7.3.9.32",
        )

    private fun execute(request: Request): String =
        http.newCall(request).execute().use { readResponse(request, it) }

    private suspend fun executePlayback(request: Request, timeoutMs: Long? = null): String = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        if (timeoutMs != null) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { readResponse(request, it) } })
            }
        })
    }

    private fun readResponse(request: Request, response: Response): String {
        if (!response.isSuccessful) throw PlaybackHttpException(response.code)
        val text = response.body?.string().orEmpty()
        if (text.isBlank()) {
            val networkResponse = response.networkResponse ?: response
            Log.w(
                TAG,
                "空白响应 host=${request.url.host} path=${request.url.encodedPath} " +
                    "code=${response.code} protocol=${response.protocol} " +
                    "contentLength=${networkResponse.header("Content-Length") ?: "unknown"} " +
                    "contentEncoding=${networkResponse.header("Content-Encoding") ?: "identity"} " +
                    "textLength=${text.length} elapsedMs=${response.receivedResponseAtMillis - response.sentRequestAtMillis}",
            )
            throw EmptyPlaybackResponse()
        }
        Log.i(TAG, "HTTP ${response.code} ${request.url.encodedPath} ${text.length}B")
        return text
    }

    private fun ByteArray.gzip(): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(this) } }.toByteArray()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02X".format(it) }

    private companion object {
        const val TAG = "HongGuoApi"
        val ID = Regex("[0-9]{1,30}")
        const val PRIMARY_HOST = "reading.snssdk.com"
        const val HOST_A = "api5-normal-sinfonlinea.fqnovel.com"
        const val HOST_B = "api5-normal-sinfonlineb.fqnovel.com"
        const val LVGUO_UA =
            "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"
        val DIRECTORY_HOSTS = listOf(HOST_A, HOST_B)
    }
}
