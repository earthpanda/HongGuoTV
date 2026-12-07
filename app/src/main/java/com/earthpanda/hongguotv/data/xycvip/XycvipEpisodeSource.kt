package com.earthpanda.hongguotv.data.xycvip

import android.os.SystemClock
import android.content.Context
import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import com.earthpanda.hongguotv.data.EpisodeRef
import com.earthpanda.hongguotv.data.EpisodeSource
import com.earthpanda.hongguotv.data.EpisodeSourceResult
import com.earthpanda.hongguotv.safeUpstream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalUnsignedTypes::class)
internal class XycvipEpisodeSource(context: Context) : EpisodeSource {
    override val id = "xycvip"
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()
    private val script = XycvipScript(http, context.applicationContext)
    private val lock = Mutex()
    private val cache = LinkedHashMap<String, CachedValue>(16, 0.75f, true)
    private val random = SecureRandom()

    suspend fun preload() = withContext(Dispatchers.IO) { script.load(); Unit }

    override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult = withContext(Dispatchers.IO) {
        if (!VIDEO_ID.matches(episode.seriesId) || !VIDEO_ID.matches(episode.episodeId)) {
            return@withContext EpisodeSourceResult.Unavailable
        }
        try {
            val args = JSONObject().put("dramaId", episode.seriesId)
                .put("chapter", JSONObject().put("id", "hongguo:${episode.seriesId}:${episode.episodeId}"))
                .put("maxQuality", 1080)
            val result = call("resolveMedia", JSONArray().put(args))
            val media = result.optJSONObject("value")
            if (media == null) {
                val failure = result.optString("failure")
                val reason = failure.takeIf { ERROR_CODE.matches(it) } ?: "no_urls"
                return@withContext EpisodeSourceResult.Failed(reason)
            }
            val url = media.optString("url").toHttpUrlOrNull()?.takeIf(::safeUpstream)?.toString()
                ?: return@withContext EpisodeSourceResult.Failed("no_urls")
            val key = media.optString("key").takeIf(String::isNotBlank)
            val contentKeys = if (key != null) {
                val decoded = decodeKey(key) ?: return@withContext EpisodeSourceResult.Failed("invalid_media_key")
                mapOf(url to decoded)
            } else emptyMap()
            EpisodeSourceResult.Available(listOf(url), contentKeys)
        } catch (problem: IOException) {
            Log.w(TAG, "request failed type=${problem.javaClass.simpleName} cause=${problem.cause?.javaClass?.simpleName}")
            EpisodeSourceResult.Failed("script_io")
        } catch (_: GeneralSecurityException) {
            EpisodeSourceResult.Failed("script_archive")
        } catch (_: QuickJsException) {
            EpisodeSourceResult.Failed("script_runtime")
        } catch (_: JSONException) {
            EpisodeSourceResult.Failed("invalid_json")
        } catch (_: UnsatisfiedLinkError) {
            EpisodeSourceResult.Failed("unsupported_runtime")
        } catch (_: IllegalArgumentException) {
            EpisodeSourceResult.Failed("invalid_script_request")
        }
    }

    internal suspend fun call(method: String, args: JSONArray): JSONObject = withContext(Dispatchers.IO) {
        require(method in setOf("resolveMedia", "catalogPage", "search", "rankingBoards", "rankingPage"))
        val source = script.load()
        lock.withLock {
            val deadline = SystemClock.elapsedRealtime() + SCRIPT_TIMEOUT_MS
            val jobScope = this
            QuickJs.create(Dispatchers.IO).use { runtime ->
                runtime.memoryLimit = 32L * 1024 * 1024
                runtime.define("host") {
                    function("fetch") { args ->
                        jobScope.ensureActive()
                        try {
                            fetch(args.firstOrNull(), deadline)
                        } catch (problem: IOException) {
                            Log.w(TAG, "fetch failed type=${problem.javaClass.simpleName} detail=${problem.message?.takeIf { it.startsWith("xycvip ") }}")
                            throw problem
                        }
                    }
                    function("utf8Encode") { args ->
                        args.firstOrNull().toString().toByteArray(Charsets.UTF_8).toUByteArray()
                    }
                    function("utf8Decode") { args ->
                        bytes(args.firstOrNull()).toString(Charsets.UTF_8)
                    }
                    function("base64Encode") { args -> Base64.getEncoder().encodeToString(bytes(args.firstOrNull())) }
                    function("base64Decode") { args -> Base64.getDecoder().decode(args.firstOrNull().toString()).toUByteArray() }
                    function("randomBytes") { args ->
                        val size = (args.firstOrNull() as? Number)?.toInt() ?: 0
                        require(size in 0..65536)
                        ByteArray(size).also(random::nextBytes).toUByteArray()
                    }
                    function("cacheGet") { args ->
                        val key = args.firstOrNull().toString()
                        cache[key]?.takeIf { it.expiresAt > SystemClock.elapsedRealtime() }?.value
                    }
                    function("cacheSet") { args ->
                        val key = args.firstOrNull().toString()
                        val ttl = (args.getOrNull(2) as? Number)?.toLong()?.coerceIn(0, MAX_CACHE_TTL_MS)
                        cache[key] = CachedValue(args.getOrNull(1)?.toString(), SystemClock.elapsedRealtime() + (ttl ?: MAX_CACHE_TTL_MS))
                        if (cache.size > 128) cache.remove(cache.keys.first())
                        null
                    }
                    function("sleep") { args ->
                        val duration = (args.firstOrNull() as? Number)?.toLong() ?: 0
                        Thread.sleep(duration.coerceIn(0, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)))
                        null
                    }
                }
                runtime.evaluate<Any?>(DEVICE_CACHE_BRIDGE)
                runtime.evaluate<Any?>(source, filename = "xycvip-main.js")
                runtime.evaluate<Any?>(
                    """
                    globalThis.__episodeResult = null;
                    Promise.resolve(globalThis.HongguoAPI["$method"].apply(null, $args)).then(function (v) {
                        globalThis.__episodeResult = JSON.stringify({ value: v });
                    }, function (error) {
                        globalThis.__episodeResult = JSON.stringify({ failure: String(error && error.code || "script_error") });
                    });
                    """.trimIndent(),
                )
                JSONObject(runtime.evaluate<String>("globalThis.__episodeResult || '{}'"))
            }
        }
    }

    private fun fetch(raw: Any?, deadline: Long): Any {
        val input = raw as? Map<*, *> ?: throw IOException("xycvip invalid request")
        val url = input["url"]?.toString()?.toHttpUrlOrNull()?.takeIf(::safeUpstream)
            ?: throw IOException("xycvip invalid host")
        if (HOSTS.none { url.host == it || url.host.endsWith(".$it") }) {
            Log.w(TAG, "host=${url.host} result=unsupported_host")
            throw IOException("xycvip unsupported host")
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw IOException("xycvip request budget exhausted")
        val method = input["method"]?.toString()?.uppercase() ?: "GET"
        if (method !in setOf("GET", "POST", "HEAD")) throw IOException("xycvip unsupported request method")
        val request = Request.Builder().url(url)
        val headers = input["headers"] as? Map<*, *>
        headers?.forEach { (name, value) ->
            if (name is String && value != null) request.header(name, value.toString())
        }
        val body = if (method == "POST") {
            val contentType = headers?.entries?.firstOrNull { it.key.toString().equals("Content-Type", true) }
                ?.value?.toString()?.toMediaTypeOrNull()
            input["body"]?.toString().orEmpty().toRequestBody(contentType)
        } else null
        val call = http.newCall(request.method(method, body).build())
        call.timeout().timeout(minOf(remaining, 4_000), TimeUnit.MILLISECONDS)
        val limit = (input["limit"] as? Number)?.toInt()?.coerceIn(1, MAX_RESPONSE) ?: MAX_RESPONSE
        return call.execute().use { response ->
            val responseText = response.body?.byteStream()?.readLimited(limit)?.toString(Charsets.UTF_8).orEmpty()
            val result = "host=${url.host} http=${response.code} chars=${responseText.length}"
            if (!response.isSuccessful || method != "HEAD" && responseText.isEmpty()) Log.w(TAG, result)
            else Log.i(TAG, result)
            mapOf(
                "status" to response.code,
                "headers" to response.headers.toMultimap().mapKeys { it.key.lowercase() }
                    .mapValues { it.value.joinToString(", ") }.toJsObject(),
                "body" to responseText,
                "url" to response.request.url.toString(),
            ).toJsObject()
        }
    }

    private fun bytes(value: Any?): ByteArray = when (value) {
        is UByteArray -> value.toByteArray()
        is ByteArray -> value
        is List<*> -> ByteArray(value.size) { (value[it] as? Number)?.toByte() ?: 0 }
        else -> ByteArray(0)
    }

    private fun decodeKey(value: String): ByteArray? = runCatching {
        val raw = if (value.matches(HEX_KEY)) value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            else Base64.getDecoder().decode(value)
        raw.takeIf { it.size in setOf(16, 24, 32) }
    }.getOrNull()

    private data class CachedValue(val value: String?, val expiresAt: Long)

    private companion object {
        const val TAG = "XycvipSource"
        const val SCRIPT_TIMEOUT_MS = 10_000L
        const val MAX_CACHE_TTL_MS = 3_600_000L
        const val MAX_RESPONSE = 4 * 1024 * 1024
        val HOSTS = setOf("fqnovel.com", "snssdk.com", "hongguoduanju.com", "novelquickapp.com", "qznovelvod.com")
        val VIDEO_ID = Regex("[0-9]{1,30}")
        val ERROR_CODE = Regex("[A-Z_a-z0-9]{1,48}")
        val HEX_KEY = Regex("(?:[0-9a-fA-F]{2}){16,32}")
        const val DEVICE_CACHE_BRIDGE = """
            var cachedDevice = host.cacheGet("__device_identity");
            if (cachedDevice) globalThis.__hongguoCachedDevice = JSON.parse(cachedDevice);
            globalThis.__native_save_device = function (value) {
                host.cacheSet("__device_identity", value);
            };
        """
    }
}
