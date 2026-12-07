package com.earthpanda.hongguotv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeSourceResolverTest {
    private val episode = EpisodeRef("series", "episode")
    private val calls = mutableListOf<String>()
    private val timeout = EpisodeSourceResult.Failed("timeout")
    private val available = EpisodeSourceResult.Available(listOf("https://example.com/video.mp4"))

    @Test fun threeFailuresPerSourceBeforeTryingTheNextSource() = runBlocking {
        val resolver = resolver(
            source("main", timeout, timeout, timeout),
            source("backup", timeout, timeout, timeout),
            source("third", available),
        )

        assertEquals("third", resolver.resolve(episode)?.sourceId)
        assertEquals(listOf("main", "main", "main", "backup", "backup", "backup", "third"), calls)
        assertEquals("main", resolver.preferredSourceId)
    }

    @Test fun successfulResolutionCarriesFailuresUntilPlaybackConfirmsSuccess() = runBlocking {
        val resolver = resolver(
            source("main", timeout, available, available, available),
            source("backup", available),
        )
        val original = requireNotNull(resolver.resolve(episode))
        assertEquals(1, original.failedAttempts)
        val second = requireNotNull(resolver.resolve(episode, original.copy(failedAttempts = 2)))
        assertEquals("main", second.sourceId)
        assertEquals(2, second.failedAttempts)
        val afterSuccess = requireNotNull(resolver.resolve(episode, second.copy(failedAttempts = 1)))
        assertEquals("main", afterSuccess.sourceId)
        assertEquals(1, afterSuccess.failedAttempts)
        assertEquals("backup", resolver.resolve(episode, second.copy(failedAttempts = 3))?.sourceId)
        assertEquals(listOf("main", "main", "main", "main", "backup"), calls)
    }

    @Test fun speculativePrefetchFailureDoesNotSpendForegroundAttempts() = runBlocking {
        val resolver = resolver(
            source("main", timeout, timeout, timeout, available),
            source("backup", available),
        )

        assertNull(resolver.resolve(episode, prefetch = true))
        assertEquals(listOf("main"), calls)
        assertEquals("main", resolver.resolve(episode)?.sourceId)
        assertEquals(listOf("main", "main", "main", "main"), calls)
    }

    @Test fun authorizationFailureAndCancellationStopTheChain() = runBlocking {
        val denied = resolver(source("main", EpisodeSourceResult.Denied(403)), source("backup", available))
        val cancelled = resolver(object : EpisodeSource {
            override val id = "main"
            override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
                calls += id
                throw CancellationException("obsolete episode")
            }
        }, source("backup", available))

        assertEquals(403, (runCatching { denied.resolve(episode) }.exceptionOrNull() as EpisodeAccessDenied).status)
        assertEquals("obsolete episode", runCatching { cancelled.resolve(episode) }.exceptionOrNull()?.message)
        assertEquals(listOf("main", "main"), calls)
    }

    private fun resolver(vararg sources: EpisodeSource) = EpisodeSourceResolver(sources.toList()) { _, _ -> }

    private fun source(id: String, vararg results: EpisodeSourceResult): EpisodeSource {
        val outcomes = ArrayDeque(results.toList())
        return object : EpisodeSource {
            override val id = id
            override suspend fun resolve(episode: EpisodeRef): EpisodeSourceResult {
                calls += id
                return outcomes.removeFirst()
            }
        }
    }
}
