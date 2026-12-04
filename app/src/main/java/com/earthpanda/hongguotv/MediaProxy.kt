package com.earthpanda.hongguotv

import com.earthpanda.hongguotv.data.SeriesEpisodeService
import com.earthpanda.hongguotv.hongguo.MediaContentKeys
import com.earthpanda.hongguotv.hongguo.MediaCryptoPort
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal val mediaHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
private val mediaResponseCleanup = Executors.newFixedThreadPool(2) { task ->
    Thread(task, "media-response-cleanup").apply { isDaemon = true }
}
private fun closeMediaResponse(response: okhttp3.Response) {
    mediaResponseCleanup.execute { runCatching { response.close() } }
}
private const val PREFETCH_PREFIX_BYTES = 2 * 1024 * 1024
private const val ENCRYPTED_PROBE_BYTES = 256 * 1024
private const val ENCRYPTED_PREFETCH_LIMIT_BYTES = 768 * 1024
private const val ENCRYPTED_CHUNK_BYTES = 1024 * 1024L
private const val ENCRYPTED_WRITE_BYTES = 64 * 1024

internal fun mediaRequest(url: HttpUrl, method: String = "GET",
    range: String? = null, ifRange: String? = null): Request {
    val builder = Request.Builder().url(url)
        .header("Accept-Encoding", "identity")
    if (method == "HEAD") builder.head()
    range?.let { builder.header("Range", it) }
    ifRange?.let { builder.header("If-Range", it) }
    return builder.build()
}

internal val MEDIA_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

/** One playback's loopback-only bridge. Serves range requests and HLS media. */
internal class MediaProxy(private val upstream: String,
    private val validateUpstream: (HttpUrl) -> Boolean = { safeUpstream(it) || SeriesEpisodeService.acceptsDebugMedia(it) },
    private val contentKey: ByteArray? = MediaContentKeys.get(upstream),
) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4) }
    private val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
    private val workers = Executors.newFixedThreadPool(3)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private class Route(val upstream: String) { @Volatile var resolved: HttpUrl? = null }
    private val routes = ConcurrentHashMap<String, Route>()
    private val routeIds = ConcurrentHashMap<String, String>()
    private val rootRoute = Route(upstream)
    private val client = mediaHttpClient
    private data class Crypto(
        val total: Long,
        val prepared: MediaCryptoPort.Prepared,
        val contentType: String,
        val validator: Pair<String, String>?,
        val prefix: ByteArray,
    )
    private val cryptoLock = Any()
    @Volatile private var crypto: Crypto? = null
    @Volatile private var cryptoUnavailable = false
    private class Prefetched(val response: okhttp3.Response, val bytes: ByteArray)
    private val prefetchLock = Any()
    private var prefetchCall: Call? = null
    private var prefetchResponse: okhttp3.Response? = null
    private var prefetched: Prefetched? = null
    private var prefetchCancelled = false
    private var prefetchStarted = false
    private var prefetchPromoted = false
    private val prefetchDone = CountDownLatch(1)
    val url = "http://127.0.0.1:${server.localPort}/$token"
    @Volatile private var closed = false

    init {
        Thread({
            while (!closed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (closed) { socket.close(); break }
                sockets.add(socket)
                try { workers.execute { serve(socket) } } catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close() }
            }
        }, "media-proxy-accept").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            val route = if (parts.size == 3 && parts[1] == "/$token") rootRoute
                else if (parts.size == 3 && parts[1].startsWith("/$token/")) routes[parts[1].substringAfterLast('/')]
                else null
            if (parts.size != 3 || parts[0] !in setOf("GET", "HEAD") || route == null) {
                writeError(output, 404); return
            }
            var total = requestLine.length
            var range: String? = null
            var ifRange: String? = null
            while (true) {
                val line = readLine(input) ?: return
                total += line.length
                if (total > 16_384) { writeError(output, 431); return }
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index <= 0) { writeError(output, 400); return }
                val name = line.substring(0, index).trim().lowercase()
                val value = line.substring(index + 1).trim()
                if (name == "range") range = value
                if (name == "if-range") ifRange = value
            }
            if (range != null && !range.matches(Regex("bytes=\\d*-\\d*"))) { writeError(output, 416); return }
            // 加密片源：本地准备 moov 索引，按请求范围从上游取密文并解密输出。
            val key = contentKey
            if (key != null && route === rootRoute) {
                val state = encryptedState(key)
                if (state != null) {
                    serveEncrypted(output, state, key, range, ifRange, parts[0] == "HEAD", route)
                    return
                }
            }
            // A completed prefetch owns the original 200 response and its still-open
            // body. The player consumes that same response, so bytes cannot be spliced
            // across different representations or redirects.
            val eligible = route === rootRoute && parts[0] == "GET" && range == null && ifRange == null
            val waitForPrefetch = eligible && synchronized(prefetchLock) {
                prefetchStarted && prefetchPromoted && !prefetchCancelled && prefetched == null
            }
            if (waitForPrefetch) {
                val waitingSince = System.nanoTime()
                val finished = try { prefetchDone.await(1200, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); return
                }
                android.util.Log.i("LanternMediaProxy", "prefetch handoff waitedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitingSince)} finished=$finished")
                if (!finished) cancelPrefixPreparation()
            }
            val cached = if (eligible) {
                synchronized(prefetchLock) { prefetched.also { prefetched = null } }
            } else null
            if (cached != null) {
                cached.response.use { response ->
                    writeMediaHeaders(output, response, 200)
                    output.write(cached.bytes)
                    output.flush()
                    android.util.Log.i("LanternMediaProxy", "prefetch reused bytes=${cached.bytes.size}")
                    copyMedia(route, response, output, cached.bytes.size.toLong())
                    output.flush()
                }
                return
            }
            if (route === rootRoute && parts[0] == "GET" && (range != null || ifRange != null)) {
                // An arbitrary seek cannot consume a sequential prefetch stream.
                synchronized(prefetchLock) { prefetched.also { prefetched = null } }?.response?.close()
            }
            val response = fetch(route, parts[0], range, ifRange)
            response.use {
                val status = it.code
                if (status !in setOf(200, 206, 416)) {
                    android.util.Log.w("LanternMediaProxy", "upstream HTTP status=$status")
                    writeError(output, 502); return
                }
                android.util.Log.i("LanternMediaProxy", "upstream status=$status length=${it.body?.contentLength() ?: -1} ranged=${range != null} acceptsRanges=${it.header("Accept-Ranges").equals("bytes", ignoreCase = true)} validator=${it.header("ETag") != null || it.header("Last-Modified") != null}")
                val isManifest = it.request.url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                    it.header("Content-Type").orEmpty().let { type -> type.contains("mpegurl", ignoreCase = true) }
                if (isManifest && status == 200 && parts[0] == "GET") {
                    val body = it.body ?: throw IOException("empty playlist")
                    val text = body.byteStream().use { stream ->
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (bytes.size() + count > 2 * 1024 * 1024) throw IOException("playlist too large")
                            bytes.write(buffer, 0, count)
                        }
                        bytes.toString("UTF-8")
                    }
                    val rewritten = rewritePlaylist(text, it.request.url).toByteArray(Charsets.UTF_8)
                    output.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${rewritten.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.write(rewritten); output.flush(); return
                }
                writeMediaHeaders(output, it, status)
                if (parts[0] == "GET") copyMedia(route, it, output)
                output.flush()
            }
        } catch (e: IOException) {
            // The player can also close the socket during seek. Never log URLs or headers.
            if (!closed) android.util.Log.w("LanternMediaProxy", "stream interrupted: ${e.javaClass.simpleName}")
        } finally { sockets.remove(socket); try { socket.close() } catch (_: IOException) {} }
    }

    private fun writeMediaHeaders(output: java.io.OutputStream, response: okhttp3.Response, status: Int) {
        val reason = when (status) { 200 -> "OK"; 206 -> "Partial Content"; else -> "Range Not Satisfiable" }
        output.write("HTTP/1.1 $status $reason\r\nConnection: close\r\n".toByteArray(Charsets.US_ASCII))
        for (header in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified")) {
            response.header(header)?.takeIf { value -> value.none { ch -> ch == '\r' || ch == '\n' } }?.let { value ->
                output.write("$header: $value\r\n".toByteArray(Charsets.US_ASCII))
            }
        }
        output.write("\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun copyMedia(route: Route, initial: okhttp3.Response, output: java.io.OutputStream, alreadyReceived: Long = 0) {
        val body = initial.body ?: return
        val length = body.contentLength()
        val contentRange = initial.header("Content-Range")?.let {
            Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(it)
        }
        val start = when (initial.code) {
            200 -> 0L
            206 -> contentRange?.groupValues?.get(1)?.toLongOrNull()
            else -> null
        }
        val total = if (initial.code == 200) length else contentRange?.groupValues?.get(3)?.toLongOrNull()
        val strongEtag = initial.header("ETag")?.takeUnless { it.startsWith("W/", ignoreCase = true) }
        val validatorHeader = if (strongEtag != null) "ETag" else "Last-Modified"
        val validator = strongEtag ?: initial.header(validatorHeader)
        val canResume = start != null && length > 0 && total != null && total > 0 &&
            start <= total - length && validator != null &&
            (initial.code != 206 || contentRange?.groupValues?.get(2)?.toLongOrNull() == start + length - 1) &&
            (initial.code == 206 || initial.header("Accept-Ranges").equals("bytes", ignoreCase = true))
        val buffer = ByteArray(32 * 1024)
        val started = System.nanoTime()
        var received = alreadyReceived
        var retries = 0
        var retryCheckpoint = 0L
        var response = initial
        try {
            while (true) {
                val stream = response.body?.byteStream() ?: throw IOException("empty upstream body")
                var readFailure: IOException? = null
                while (true) {
                    val count = try { stream.read(buffer) } catch (e: IOException) {
                        readFailure = e
                        break
                    }
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    received += count
                    if (retries > 0 && received - retryCheckpoint >= 1024 * 1024) retries = 0
                }
                if (length < 0 || received == length) {
                    if (readFailure != null) throw readFailure
                    return
                }
                android.util.Log.w("LanternMediaProxy", "upstream interrupted type=${readFailure?.javaClass?.simpleName ?: "EOF"} bytes=$received expected=$length elapsedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)}")
                if (!canResume || retries >= 2 || closed || received > length) throw readFailure ?: IOException("incomplete upstream body")
                retries++
                retryCheckpoint = received
                response.close()
                val nextStart = start + received
                val end = start + length - 1
                val next = fetch(route, "GET", "bytes=$nextStart-$end", validator)
                val resumedRange = next.header("Content-Range")?.let {
                    Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(it)
                }
                if (next.code != 206 || resumedRange?.groupValues?.get(1)?.toLongOrNull() != nextStart ||
                    resumedRange.groupValues[2].toLongOrNull() != end || resumedRange.groupValues[3].toLongOrNull() != total ||
                    next.body?.contentLength() != length - received || next.header(validatorHeader) != validator) {
                    next.close()
                    throw IOException("upstream cannot safely resume")
                }
                android.util.Log.i("LanternMediaProxy", "upstream resumed bytes=$received attempt=$retries")
                response = next
            }
        } finally {
            if (response !== initial) response.close()
        }
    }

    private class Probe(val total: Long, val first: ByteArray, val contentType: String, val validator: Pair<String, String>?)

    /** 首次请求时准备 CENC 索引；失败后固定走原明文链路，避免每次请求都重试。 */
    private fun encryptedState(key: ByteArray): Crypto? {
        crypto?.let { return it }
        if (cryptoUnavailable) return null
        synchronized(cryptoLock) {
            crypto?.let { return it }
            if (cryptoUnavailable) return null
            return try {
                prepareCrypto(key).also { crypto = it }
            } catch (problem: Exception) {
                cryptoUnavailable = true
                android.util.Log.w("LanternMediaProxy", "encrypted prepare failed: ${problem.javaClass.simpleName}: ${problem.message}")
                null
            }
        }
    }

    /** 读取前 256 KiB，探测总长度与 Content-Type。 */
    private fun probeCrypto(registerCall: ((Call) -> Unit)?): Probe {
        val response = fetch(rootRoute, "GET", "bytes=0-${ENCRYPTED_PROBE_BYTES - 1}", null, registerCall)
        return response.use {
            if (it.code !in setOf(200, 206)) throw IOException("upstream HTTP ${it.code}")
            val contentType = it.header("Content-Type")?.substringBefore(';')?.trim()
                ?.takeIf(String::isNotEmpty) ?: "video/mp4"
            val total = if (it.code == 206) {
                Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                    .matchEntire(it.header("Content-Range").orEmpty())
                    ?.groupValues?.get(3)?.toLongOrNull()
                    ?: throw IOException("missing content range")
            } else {
                it.body?.contentLength()?.takeIf { size -> size > 0 }
                    ?: throw IOException("unknown media size")
            }
            val stream = it.body?.byteStream() ?: throw IOException("empty body")
            val validator = it.header("ETag")?.takeUnless { e -> e.startsWith("W/", ignoreCase = true) }?.let { e -> "ETag" to e }
                ?: it.header("Last-Modified")?.let { m -> "Last-Modified" to m }
            val first = readUpTo(stream, minOf(total, ENCRYPTED_PROBE_BYTES.toLong()).toInt())
            if (first.size < 16) throw IOException("upstream body truncated")
            Probe(total, first, contentType, validator)
        }
    }

    private fun prepareCrypto(key: ByteArray, registerCall: ((Call) -> Unit)? = null): Crypto {
        val probe = probeCrypto(registerCall)
        val end = MediaCryptoPort.headerEnd(probe.first, probe.total)
        val header = if (end > probe.first.size)
            probe.first + fetchRange(rootRoute, probe.first.size.toLong(), end - 1L, registerCall)
        else probe.first.copyOf(end)
        val prepared = MediaCryptoPort.prepare(header, key)
        if (prepared.samples.any { it.end > probe.total }) throw IOException("sample beyond media size")
        android.util.Log.i("LanternMediaProxy", "encrypted prepared samples=${prepared.samples.size} total=${probe.total}")
        val prefix = MediaCryptoPort.decrypt(probe.first, 0L, key, prepared)
        return Crypto(probe.total, prepared, probe.contentType, probe.validator, prefix)
    }

    /** 把一段明文范围映射回上游密文范围，逐块解密后写给播放器。 */
    private fun serveEncrypted(output: java.io.OutputStream, state: Crypto, key: ByteArray,
        range: String?, ifRange: String?, head: Boolean, route: Route) {
        val total = state.total
        fun unsatisfiable() {
            output.write("HTTP/1.1 416 Range Not Satisfiable\r\nConnection: close\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
        var start = 0L
        var end = total - 1
        // 带 If-Range 时，仅当媒体版本一致才按 Range 返回 206，否则回退完整 200。
        val versionMatches = ifRange == null || ifRange == state.validator?.second
        val partial = range != null && versionMatches
        if (partial) {
            val match = Regex("bytes=(\\d*)-(\\d*)").matchEntire(range!!)
            if (match == null) { unsatisfiable(); return }
            val first = match.groupValues[1]
            val last = match.groupValues[2]
            if (first.isEmpty()) {
                val suffix = last.toLongOrNull() ?: 0L
                if (suffix <= 0) { unsatisfiable(); return }
                start = maxOf(0L, total - suffix)
            } else {
                start = first.toLongOrNull() ?: 0L
                if (last.isNotEmpty()) end = minOf(last.toLongOrNull() ?: end, total - 1)
            }
            if (start >= total || start > end) { unsatisfiable(); return }
        }
        val status = if (partial) 206 else 200
        val length = end - start + 1
        val reason = if (status == 200) "OK" else "Partial Content"
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Connection: close\r\n")
            append("Content-Type: ${state.contentType}\r\n")
            append("Content-Length: $length\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (status == 206) append("Content-Range: bytes $start-$end/$total\r\n")
            state.validator?.let { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.flush()
        if (head) return
        var position = start
        val prefixEnd = minOf(end + 1, state.prefix.size.toLong())
        if (position < prefixEnd) {
            output.write(state.prefix, position.toInt(), (prefixEnd - position).toInt())
            output.flush()
            position = prefixEnd
        }
        while (position <= end && !closed) {
            val chunkEnd = minOf(end, position + ENCRYPTED_CHUNK_BYTES - 1)
            withMediaRange(route, position, chunkEnd) { input ->
                while (position <= chunkEnd && !closed) {
                    val size = minOf(chunkEnd - position + 1, ENCRYPTED_WRITE_BYTES.toLong()).toInt()
                    val plain = MediaCryptoPort.decrypt(readMediaBytes(input, size), position, key, state.prepared)
                    output.write(plain)
                    output.flush()
                    position += size
                }
            }
        }
        output.flush()
        android.util.Log.i("LanternMediaProxy", "encrypted range start=$start end=$end")
    }

    /** 取一个绝对区间，返回恰好 end-start+1 字节。 */
    private fun fetchRange(route: Route, start: Long, end: Long, registerCall: ((Call) -> Unit)?): ByteArray =
        withMediaRange(route, start, end, registerCall) { input ->
            readMediaBytes(input, (end - start + 1).toInt())
        }

    private fun <T> withMediaRange(
        route: Route,
        start: Long,
        end: Long,
        registerCall: ((Call) -> Unit)? = null,
        read: (InputStream) -> T,
    ): T {
        require(end >= start && end - start < 8L * 1024 * 1024)
        lateinit var activeCall: Call
        val upstream = fetch(route, "GET", "bytes=$start-$end", null) { call ->
            activeCall = call
            registerCall?.invoke(call)
        }
        return upstream.use { response ->
            calls.add(activeCall)
            try {
                if (closed) {
                    activeCall.cancel()
                    throw IOException("media proxy closed")
                }
                if (response.code !in setOf(200, 206)) throw IOException("upstream HTTP ${response.code}")
                val input = response.body?.byteStream() ?: throw IOException("empty body")
                if (response.code == 206) {
                    val begin = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                        .matchEntire(response.header("Content-Range").orEmpty())
                        ?.groupValues?.get(1)?.toLongOrNull()
                        ?: throw IOException("missing content range")
                    if (begin != start) throw IOException("range mismatch")
                } else {
                    // 上游忽略了 Range：跳过前面 start 字节。
                    skipFully(input, start)
                }
                read(input)
            } finally {
                calls.remove(activeCall)
            }
        }
    }

    private fun readMediaBytes(input: InputStream, count: Int): ByteArray {
        val bytes = readUpTo(input, count)
        if (bytes.size != count) throw IOException("short upstream body")
        return bytes
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(32 * 1024)
        while (remaining > 0) {
            val read = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
            if (read < 0) throw IOException("upstream body truncated")
            remaining -= read
        }
    }

    private fun readUpTo(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(bytes, read, count - read)
            if (n < 0) break
            read += n
        }
        return if (read == count) bytes else bytes.copyOf(read)
    }

    private fun fetch(route: Route, method: String, range: String?, ifRange: String?, registerCall: ((Call) -> Unit)? = null): okhttp3.Response {
        var current = route.resolved ?: route.upstream.toHttpUrlOrNull() ?: throw IOException("invalid URL")
        for (step in 0..5) {
            if (!validateUpstream(current)) throw IOException("invalid upstream")
            val call = client.newCall(mediaRequest(current, method, range, ifRange)); calls.add(call)
            registerCall?.invoke(call)
            val response = try { call.execute() } finally { calls.remove(call) }
            if (response.code !in MEDIA_REDIRECT_CODES) {
                if (response.isSuccessful) route.resolved = current
                return response
            }
            val next = response.header("Location")?.let(current::resolve)
            response.close()
            current = next ?: throw IOException("invalid redirect")
        }
        throw IOException("too many redirects")
    }

    fun beginPrefixPreparation() = synchronized(prefetchLock) { prefetchStarted = true }

    fun promotePrefixPreparation() = synchronized(prefetchLock) { prefetchPromoted = true }

    private fun registerPrefetchCall(call: Call) {
        synchronized(prefetchLock) {
            if (prefetchCancelled || closed) call.cancel() else prefetchCall = call
        }
    }

    private fun prepareEncryptedPrefix(key: ByteArray, durationMs: Long): Boolean {
        return try {
            // A foreground request can prepare its own index while prefetch is in flight.
            val prepared = prepareCrypto(key, ::registerPrefetchCall)
            synchronized(cryptoLock) {
                if (closed || cryptoUnavailable) return false
                if (crypto == null) crypto = prepared
            }
            val duration = prepared.prepared.durationMs.takeIf { it > 0 } ?: durationMs
            val target = if (duration > 0) {
                (prepared.total.toDouble() * SHORT_VIDEO_BUFFER_TARGET_MS / duration)
                    .coerceIn(ENCRYPTED_PROBE_BYTES.toDouble(), ENCRYPTED_PREFETCH_LIMIT_BYTES.toDouble())
                    .toLong().coerceAtMost(prepared.total)
            } else prepared.prefix.size.toLong()
            if (target > prepared.prefix.size && !synchronized(prefetchLock) { prefetchPromoted }) {
                val start = prepared.prefix.size.toLong()
                val extra = try {
                    fetchRange(rootRoute, start, target - 1, ::registerPrefetchCall)
                } catch (_: IOException) {
                    null
                }
                if (extra != null) {
                    val prefix = prepared.prefix + MediaCryptoPort.decrypt(extra, start, key, prepared.prepared)
                    synchronized(cryptoLock) {
                        if (!closed && crypto === prepared) crypto = prepared.copy(prefix = prefix)
                    }
                }
            }
            android.util.Log.i("LanternMediaProxy", "encrypted prefetch ready bytes=${crypto?.prefix?.size ?: 0}")
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Prepares the initial bytes for the next playback. */
    fun preparePrefix(durationMs: Long = 0L): Boolean {
        var response: okhttp3.Response? = null
        try {
            if (contentKey != null) return prepareEncryptedPrefix(contentKey, durationMs)
            val upstreamResponse = fetch(rootRoute, "GET", null, null, ::registerPrefetchCall)
            response = upstreamResponse
            val body = upstreamResponse.body ?: return false
            val length = body.contentLength()
            val isManifest = upstreamResponse.request.url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                upstreamResponse.header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true)
            if (upstreamResponse.code != 200 || length <= 0 || isManifest) return false
            synchronized(prefetchLock) {
                if (prefetchCancelled || closed) return false
                prefetchResponse = upstreamResponse
            }
            val target = minOf(length, PREFETCH_PREFIX_BYTES.toLong()).toInt()
            val bytes = ByteArray(target)
            val stream = body.byteStream()
            var count = 0
            while (count < target && !synchronized(prefetchLock) { prefetchPromoted }) {
                val read = stream.read(bytes, count, target - count)
                if (read <= 0) break
                count += read
            }
            synchronized(prefetchLock) {
                if (prefetchCancelled || closed) return false
                prefetched = Prefetched(upstreamResponse, if (count == target) bytes else bytes.copyOf(count))
                prefetchCall = null
                prefetchResponse = null
                response = null // Ownership passes to the foreground request.
            }
            android.util.Log.i("LanternMediaProxy", "prefetch ready bytes=$count")
            return count > 0
        } catch (_: IOException) {
            return false
        } finally {
            synchronized(prefetchLock) { prefetchCall = null; prefetchResponse = null }
            response?.close()
            prefetchDone.countDown()
        }
    }

    fun cancelPrefixPreparation() {
        val pending: Pair<Call?, okhttp3.Response?> = synchronized(prefetchLock) {
            if (prefetched != null) return
            prefetchCancelled = true
            prefetchCall to prefetchResponse
        }
        pending.first?.cancel()
        pending.second?.let(::closeMediaResponse)
        prefetchDone.countDown()
    }

    private fun rewritePlaylist(content: String, base: HttpUrl): String {
        if (!content.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")) throw IOException("invalid playlist")
        fun local(raw: String): String {
            val remote = base.resolve(raw) ?: throw IOException("invalid playlist URL")
            if (!validateUpstream(remote)) throw IOException("invalid playlist URL")
            val key = remote.toString()
            val routeId = routeIds[key] ?: synchronized(routeIds) {
                routeIds[key] ?: run {
                    if (routes.size >= 10_000) throw IOException("playlist too large")
                    val id = UUID.randomUUID().toString().replace("-", "")
                    routes[id] = Route(key); routeIds[key] = id; id
                }
            }
            return "$url/$routeId"
        }
        val uriAttribute = Regex("URI=\"([^\"]+)\"")
        return content.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> uriAttribute.replace(line) { match -> "URI=\"${local(match.groupValues[1])}\"" }
                else -> local(trimmed)
            }
        }
    }

    override fun close() {
        closed = true
        val pending = synchronized(prefetchLock) {
            prefetchCancelled = true
            val all = listOfNotNull(prefetchResponse, prefetched?.response)
            prefetchResponse = null; prefetched = null
            prefetchCall to all
        }
        pending.first?.cancel()
        pending.second.forEach(::closeMediaResponse)
        prefetchDone.countDown()
        try { server.close() } catch (_: IOException) {}
        calls.forEach { it.cancel() }
        sockets.forEach { try { it.close() } catch (_: IOException) {} }
        workers.shutdownNow()
    }

    private fun readLine(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= 8192) {
            val b = input.read()
            if (b < 0) return null
            if (b == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(b)
        }
        throw IOException("header too large")
    }
    private fun writeError(output: java.io.OutputStream, status: Int) {
        output.write("HTTP/1.1 $status Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
    }
}

internal fun safeUpstream(url: HttpUrl): Boolean = url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
    url.host != "localhost" && !url.host.endsWith(".localhost") && !url.host.contains(':') && !url.host.matches(Regex("[0-9.]+"))
