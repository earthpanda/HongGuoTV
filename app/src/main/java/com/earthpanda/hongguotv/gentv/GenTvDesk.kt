package com.earthpanda.hongguotv.gentv

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import com.earthpanda.hongguotv.HongGuoTvApplication
import com.earthpanda.hongguotv.LanternActivity
import com.earthpanda.hongguotv.model.RankingBoard
import com.earthpanda.hongguotv.model.SeriesSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * Keeps a ready-made GHCP snapshot so the content service can answer GenTV inside its one-second deadline.
 * Building (network, posters, painting) happens in the background and never on the request path.
 */
internal class GenTvDesk(private val app: HongGuoTvApplication) {
    internal data class Stored(val json: String, val uris: List<String>, val builtAtMs: Long, val personal: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val building = Mutex()
    private val stateDir = File(app.filesDir, "gentv")
    private val artDir = DeskArtProvider.artDir(app.cacheDir)
    private val posterDir = File(app.cacheDir, "gentv/posters")
    private val prefs = app.getSharedPreferences("gentv_desk", Context.MODE_PRIVATE)
    private val launcher = ComponentName(app, LanternActivity::class.java).flattenToShortString()
    private val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()

    @Volatile private var memory: Map<Boolean, Stored> = emptyMap()
    @Volatile private var lastAttemptMs = 0L
    private val posterLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** Called on the main thread by the service; reads a few kilobytes at most. */
    fun stored(grid: Boolean): Stored? = memory[grid] ?: readStored(grid)?.also { memory = memory + (grid to it) }

    /** Glyph cards shown on a cold start; short TTL so GenTV asks again once the real desk is built. */
    fun starter(): Stored {
        val layout = DeskPlanner.starter(prefs.getBoolean(KEY_HAS_HISTORY, false))
        val names = layout.tiles.mapNotNull(DeskTile::art).associateWith(::paintIfMissing)
        val json = snapshotJson(layout, ttlSeconds = 6) { art -> names[art] }
        return Stored(json, names.values.filterNotNull().map(::uriString), 0L, personal = false)
    }

    /** The viewer opened the app, so what is stored may miss their latest episode. */
    fun markUsed() {
        prefs.edit().putLong(KEY_USED_AT, System.currentTimeMillis()).apply()
    }

    /**
     * Rebuilds when the desk is old or predates the last visit. Some boxes (Dangbei) force-stop an app the moment
     * Home is pressed, which kills the rebuild started on leaving; GenTV's next request makes up for it.
     */
    fun refreshIfStale() {
        val builtAt = memory.values.minOfOrNull(Stored::builtAtMs) ?: 0L
        if (System.currentTimeMillis() - builtAt > STALE_MS || builtAt < prefs.getLong(KEY_USED_AT, 0L)) refresh()
    }

    /** Rebuilds in the background. Repeated calls while a build runs, or within a few seconds of one, are ignored. */
    fun refresh() {
        val now = SystemClock.elapsedRealtime()
        if (building.isLocked || now - lastAttemptMs < MIN_INTERVAL_MS) return
        lastAttemptMs = now
        scope.launch {
            if (!building.tryLock()) return@launch
            try {
                build()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                Log.w(TAG, "desk build failed: ${problem.javaClass.simpleName}: ${problem.message}")
            } finally {
                building.unlock()
            }
        }
    }

    fun uriString(name: String): String = DeskArtProvider.uri(app.packageName, name).toString()

    private suspend fun build() {
        val started = SystemClock.elapsedRealtime()
        val container = app.container
        val history = try { container.library.continueWatching().take(4) } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        val boards = coroutineScope {
            listOf(RankingBoard.HOT, RankingBoard.REAL, RankingBoard.COMIC, RankingBoard.AI).map { board ->
                async { board(board) }
            }.awaitAll()
        }
        val inputs = DeskInputs(history, boards[0], boards[1], boards[2], boards[3])
        val hour = LocalTime.now().hour
        prefs.edit().putBoolean(KEY_HAS_HISTORY, history.isNotEmpty()).apply()

        val stored = listOf(true to DeskPlanner.grid(inputs, hour), false to DeskPlanner.row(inputs, hour))
            .mapNotNull { (grid, layout) -> layout?.let { grid to render(it) } }
            .toMap()
        if (stored.isEmpty()) {
            Log.w(TAG, "desk build produced nothing (history=${history.size}, hot=${boards[0].size})")
            return
        }
        stored.forEach { (grid, value) -> writeStored(grid, value) }
        memory = stored
        cleanUp(stored.values.flatMap(Stored::uris).map { it.substringAfterLast('/') }.toSet())
        Log.i(TAG, "desk built in ${SystemClock.elapsedRealtime() - started} ms: history=${history.size} hot=${boards[0].size}")
    }

    private suspend fun board(board: RankingBoard): List<SeriesSummary> = try {
        withTimeoutOrNull(15_000) { app.container.content.ranking(0, board).series }.orEmpty()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(TAG, "board ${board.name} unavailable: ${e.javaClass.simpleName}")
        emptyList()
    }

    private suspend fun render(layout: DeskLayout): Stored {
        val arts = (layout.tiles.mapNotNull(DeskTile::art) + listOfNotNull(layout.backdrop)).distinct()
        val names = coroutineScope {
            arts.map { art -> async { art to paintIfMissing(art) } }.awaitAll()
        }.toMap()
        val json = snapshotJson(layout, ttlSeconds = 300) { art -> names[art] }
        return Stored(json, names.values.filterNotNull().map(::uriString), System.currentTimeMillis(), layout.personal)
    }

    private fun snapshotJson(layout: DeskLayout, ttlSeconds: Int, nameOf: (DeskArt) -> String?): String {
        val items = JSONArray()
        layout.tiles.forEach { tile ->
            val item = JSONObject()
                .put("id", tile.id)
                .put("title", tile.title)
                .put("activity", launcher)
                .put("actionId", tile.actionId)
            tile.subtitle?.let { item.put("subtitle", it) }
            tile.art?.let(nameOf)?.let { item.put("image".takeUnless { tile.art is DeskArt.Glyph } ?: "icon", uriString(it)) }
            tile.progress?.let { item.put("progress", it.toDouble().coerceIn(0.0, 1.0)) }
            tile.group?.let { item.put("group", it) }
            items.put(item)
        }
        val background = layout.backdrop?.let(nameOf)?.let(::uriString)
        val id = digest(items.toString() + background).take(16)
        return JSONObject()
            .put("protocolMajor", 1)
            .put("snapshotId", "hongguo-$id")
            .put("template", layout.template)
            .put("title", layout.title)
            .put("privacy", if (layout.personal) "personal" else "public")
            .put("ttlSeconds", ttlSeconds)
            .put("background", background ?: JSONObject.NULL)
            .put("items", items)
            .toString()
    }

    /** Returns the art file name, painting it once. Names hash the art's inputs, so a change gets a new URI. */
    private fun paintIfMissing(art: DeskArt): String? {
        val name = fileName(art)
        val file = File(artDir, name)
        if (file.isFile) return name
        val bitmap = try {
            when (art) {
                is DeskArt.Lead -> poster(art.cover)?.let(DeskPainter::lead)
                is DeskArt.Shuffle -> art.covers.mapNotNull(::poster).takeIf { it.isNotEmpty() }?.let(DeskPainter::shuffle)
                is DeskArt.Feature -> poster(art.cover)?.let { DeskPainter.feature(it, art.label, art.title, art.heat) }
                is DeskArt.Ranked -> poster(art.cover)?.let { DeskPainter.ranked(it, art.rank) }
                is DeskArt.Resume -> poster(art.cover)?.let { DeskPainter.resume(it, art.fraction) }
                is DeskArt.Poster -> poster(art.cover)?.let { DeskPainter.poster(it, art.rank) }
                is DeskArt.Backdrop -> poster(art.cover)?.let(DeskPainter::backdrop)
                is DeskArt.Glyph -> DeskPainter.glyph(art.kind)
            }
        } catch (e: Exception) {
            Log.w(TAG, "paint ${art.javaClass.simpleName} failed: ${e.javaClass.simpleName}")
            null
        } ?: return null.also { Log.w(TAG, "no art for ${art.javaClass.simpleName}") }
        artDir.mkdirs()
        val temp = File(artDir, "$name.tmp")
        temp.outputStream().use { out ->
            if (art is DeskArt.Glyph) bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            else bitmap.compress(Bitmap.CompressFormat.JPEG, if (art is DeskArt.Backdrop) 80 else 86, out)
        }
        bitmap.recycle()
        return if (temp.renameTo(file)) name else null
    }

    private fun fileName(art: DeskArt): String {
        val kind = when (art) {
            is DeskArt.Lead -> "lead"
            is DeskArt.Shuffle -> "shuffle"
            is DeskArt.Feature -> "feature"
            is DeskArt.Ranked -> "ranked"
            is DeskArt.Resume -> "resume"
            is DeskArt.Poster -> "poster"
            is DeskArt.Backdrop -> "backdrop"
            is DeskArt.Glyph -> "glyph"
        }
        // Progress moves constantly; round it so a few seconds of viewing do not repaint the thumbnail.
        val rounded = if (art is DeskArt.Resume) art.copy(fraction = (art.fraction * 50).toInt() / 50f) else art
        val key = coverKey.replace(rounded.toString(), "")
        val ext = if (art is DeskArt.Glyph) "png" else "jpg"
        return "$kind-${digest("$DESIGN_VERSION|$key").take(20)}.$ext"
    }

    /** Downloads a cover once (disk cached), decoded no larger than needed. One download per cover at a time. */
    private fun poster(url: String): Bitmap? {
        val key = digest(coverKey.replace(url, "")).take(24)
        return synchronized(posterLocks.getOrPut(key) { Any() }) { posterLocked(url, File(posterDir, "$key.img")) }
    }

    private fun posterLocked(url: String, file: File): Bitmap? {
        if (!file.isFile) {
            posterDir.mkdirs()
            val request = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android) HongGuoTV").build()
            client.newCall(request).execute().use { response ->
                val body = response.body ?: return null
                if (!response.isSuccessful || body.contentLength() > MAX_POSTER_BYTES) return null
                val temp = File(posterDir, file.name + ".tmp")
                temp.outputStream().use { out -> body.byteStream().copyTo(out) }
                if (temp.length() > MAX_POSTER_BYTES || !temp.renameTo(file)) { temp.delete(); return null }
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) { file.delete(); return null }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 640) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun readStored(grid: Boolean): Stored? = try {
        val file = storedFile(grid)
        if (!file.isFile) null else JSONObject(file.readText()).let { o ->
            val uris = o.getJSONArray("uris")
            Stored(o.getString("snapshot"), List(uris.length()) { uris.getString(it) }, o.getLong("builtAt"), o.getBoolean("personal"))
                .takeIf { stored -> stored.uris.all { File(artDir, it.substringAfterLast('/')).isFile } }
        }
    } catch (e: Exception) {
        Log.w(TAG, "stored desk unreadable: ${e.javaClass.simpleName}")
        null
    }

    private fun writeStored(grid: Boolean, stored: Stored) {
        stateDir.mkdirs()
        val temp = File(stateDir, "desk.tmp")
        temp.writeText(
            JSONObject()
                .put("snapshot", stored.json)
                .put("uris", JSONArray(stored.uris))
                .put("builtAt", stored.builtAtMs)
                .put("personal", stored.personal)
                .toString(),
        )
        temp.renameTo(storedFile(grid))
    }

    private fun storedFile(grid: Boolean) = File(stateDir, "desk-${if (grid) "grid" else "row"}-v$DESIGN_VERSION.json")

    /** Keeps current art and anything painted in the last day (GenTV may still be reading the previous set). */
    private fun cleanUp(keep: Set<String>) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
        artDir.listFiles()?.filter { it.name !in keep && !it.name.startsWith("glyph-") && it.lastModified() < cutoff }?.forEach(File::delete)
        val posterCutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
        posterDir.listFiles()?.filter { it.lastModified() < posterCutoff }?.forEach(File::delete)
    }

    private fun digest(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val HOST_PACKAGE = "com.gentv.tv"
        private const val TAG = "GenTvDesk"
        private const val KEY_HAS_HISTORY = "has_history"
        private const val KEY_USED_AT = "used_at"
        private const val DESIGN_VERSION = 8
        private const val STALE_MS = 10 * 60_000L
        private const val MIN_INTERVAL_MS = 5_000L
        private const val MAX_POSTER_BYTES = 2L * 1024 * 1024
        /** The same cover is served from rotating CDN shards (p3-, p6-, …); key art by everything after the host. */
        private val coverKey = Regex("https://[^/]+")

        /** Sends GenTV the read grants it needs for one snapshot. */
        fun grant(context: Context, uris: List<String>) {
            uris.forEach { uri ->
                context.grantUriPermission(HOST_PACKAGE, android.net.Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }
}
