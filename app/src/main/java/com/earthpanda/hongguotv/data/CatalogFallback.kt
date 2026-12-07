package com.earthpanda.hongguotv.data

import android.util.Log
import com.earthpanda.hongguotv.model.SeriesPage
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keeps each logical list on its own source and cursor; a switch starts the new source at page 1. */
internal class CatalogFallback(private val log: (String) -> Unit = { Log.i("CatalogSource", it) }) {
    data class Source(val id: String, val load: suspend (Int) -> SeriesPage)
    private data class State(
        val startedAtNs: Long,
        var sourceIndex: Int,
        var nextSourcePage: Int,
        val seen: MutableSet<String>,
        val pages: MutableMap<Int, SeriesPage>,
        var maxRank: Int = 0,
    )
    private val locks = Array(32) { Mutex() }
    private val states = ConcurrentHashMap<String, State>()

    suspend fun page(key: String, logicalPage: Int, sources: List<Source>, emptyIsFailure: Boolean = true): SeriesPage =
        locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            require(logicalPage > 0 && sources.isNotEmpty())
            var state = states[key]
            if (logicalPage == 1 && (state == null || System.nanoTime() - state.startedAtNs >= TTL_NS)) {
                state = null
                states.remove(key)
            }
            state?.pages?.get(logicalPage)?.let { return@withLock it }
            if (logicalPage > 1 && (state == null || !state.pages.containsKey(logicalPage - 1))) {
                throw IOException("剧单分页已过期，请刷新")
            }
            var failure: IOException? = null
            val initialIndex = state?.sourceIndex ?: 0
            for (index in initialIndex until sources.size) {
                val source = sources[index]
                var sourcePage = if (state?.sourceIndex == index) state.nextSourcePage else 1
                try {
                    var pagesRead = 0
                    while (pagesRead++ < MAX_SKIP_PAGES) {
                        val result = source.load(sourcePage)
                        if (emptyIsFailure && logicalPage == 1 && result.series.isEmpty()) throw IOException("剧单为空")
                        val seen = state?.seen.orEmpty()
                        val fresh = result.series.filterNot { it.id in seen }
                            .filter { !key.startsWith("rank:") || (it.rank ?: 0) > (state?.maxRank ?: 0) }
                            .distinctBy { it.id }
                        sourcePage++
                        if (fresh.isNotEmpty() || !result.hasMore) {
                            val output = SeriesPage(fresh, logicalPage.toLong(), result.hasMore)
                            val current = state ?: State(System.nanoTime(), index, sourcePage, mutableSetOf(), mutableMapOf())
                            current.sourceIndex = index
                            current.nextSourcePage = sourcePage
                            current.seen.addAll(fresh.map { it.id })
                            current.maxRank = maxOf(current.maxRank, fresh.mapNotNull { it.rank }.maxOrNull() ?: 0)
                            current.pages[logicalPage] = output
                            if (states.size >= 64 && !states.containsKey(key)) {
                                states.entries.minByOrNull { it.value.startedAtNs }?.let { states.remove(it.key, it.value) }
                            }
                            states[key] = current
                            if (index != initialIndex) log("list=${key.substringBefore(':')} switched=${source.id}")
                            return@withLock output
                        }
                    }
                    throw IOException("备用剧单重复过多，请重试")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: IOException) {
                    failure = error
                    val status = (error as? HongGuoWebHttpException)?.status?.let { " http=$it" }.orEmpty()
                    log("list=${key.substringBefore(':')} source=${source.id} error=${error.javaClass.simpleName}$status")
                }
            }
            throw IOException("剧单暂不可用", failure)
        }

    private companion object {
        const val TTL_NS = 60_000_000_000L
        const val MAX_SKIP_PAGES = 8
    }
}
