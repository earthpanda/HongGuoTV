package com.earthpanda.hongguotv.data

import com.earthpanda.hongguotv.model.SeriesPage
import com.earthpanda.hongguotv.model.SeriesSummary
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CatalogFallbackTest {
    private fun page(vararg ids: String, more: Boolean = true) = SeriesPage(
        ids.map { SeriesSummary(it, it, null, 1) }, 0, more,
    )

    @Test fun switchesFromFirstPageAndKeepsBackupPagination() = runBlocking {
        val calls = mutableListOf<String>()
        val fallback = CatalogFallback { }
        val sources = listOf(
            CatalogFallback.Source("first") { calls += "first:$it"; throw IOException("unavailable") },
            CatalogFallback.Source("second") { calls += "second:$it"; page("b$it") },
        )
        assertEquals(listOf("b1"), fallback.page("category", 1, sources).series.map { it.id })
        assertEquals(listOf("b2"), fallback.page("category", 2, sources).series.map { it.id })
        assertEquals(listOf("first:1", "second:1", "second:2"), calls)
    }

    @Test fun switchingLaterStartsAtBackupFirstPageAndSkipsAlreadyShownItems() = runBlocking {
        val fallback = CatalogFallback { }
        val calls = mutableListOf<String>()
        val sources = listOf(
            CatalogFallback.Source("first") { if (it == 1) page("a", "b") else throw IOException() },
            CatalogFallback.Source("second") {
                calls += "second:$it"
                if (it == 1) page("a", "b") else page("c", more = false)
            },
        )
        fallback.page("category", 1, sources)
        val second = fallback.page("category", 2, sources)
        assertEquals(listOf("c"), second.series.map { it.id })
        assertFalse(second.hasMore)
        assertEquals(listOf("second:1", "second:2"), calls)
    }

    @Test fun validEmptySearchDoesNotSwitchSources() = runBlocking {
        val fallback = CatalogFallback { }
        var usedBackup = false
        val sources = listOf(
            CatalogFallback.Source("search") { page(more = false) },
            CatalogFallback.Source("backup") { usedBackup = true; page("other") },
        )
        assertFalse(fallback.page("search", 1, sources, emptyIsFailure = false).hasMore)
        assertFalse(usedBackup)
    }

    @Test fun rankingSwitchDoesNotReuseEarlierPositions() = runBlocking {
        fun ranked(id: String, rank: Int) = SeriesSummary(id, id, null, 1, rank = rank)
        val fallback = CatalogFallback { }
        val sources = listOf(
            CatalogFallback.Source("first") {
                if (it == 1) SeriesPage(listOf(ranked("a", 1), ranked("b", 2)), 1, true) else throw IOException()
            },
            CatalogFallback.Source("second") {
                if (it == 1) SeriesPage(listOf(ranked("x", 1), ranked("y", 2)), 1, true)
                else SeriesPage(listOf(ranked("c", 3)), 2, false)
            },
        )
        fallback.page("rank:hot", 1, sources)
        assertEquals(listOf(3), fallback.page("rank:hot", 2, sources).series.map { it.rank })
    }
}
