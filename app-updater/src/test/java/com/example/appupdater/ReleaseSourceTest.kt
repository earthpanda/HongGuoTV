package com.example.appupdater

import org.json.JSONObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReleaseSourceTest {
    private val repository = "example/project"
    private fun manifest() = JSONObject()
        .put("schemaVersion", 1)
        .put("versionCode", 3)
        .put("versionName", "0.2.0")
        .put("apkUrl", "https://github.com/example/project/releases/download/v0.2.0/project.apk")
        .put("size", 1234)
        .put("sha256", "a".repeat(64))

    @Test fun newerReleaseUsesNumericVersionCode() {
        val release = ReleaseSource.parse(repository, 2, manifest())!!
        assertEquals(3L, release.versionCode)
        assertEquals("0.2.0", release.versionName)
        assertNull(ReleaseSource.parse(repository, 3, manifest()))
        assertNull(ReleaseSource.parse(repository, 4, manifest()))
    }

    @Test fun refusesInvalidSourceAndIntegrityMetadata() {
        fun rejected(data: JSONObject) = assertThrows(Exception::class.java) { ReleaseSource.parse(repository, 1, data) }
        rejected(manifest().put("apkUrl", "https://github.com/other/project/releases/download/v1/project.apk"))
        rejected(manifest().put("apkUrl", "http://github.com/example/project/releases/download/v1/project.apk"))
        rejected(manifest().put("apkUrl", "https://github.com/example/project/releases/download/v1/project.apk?token=x"))
        rejected(manifest().put("sha256", "invalid"))
        rejected(manifest().put("size", MAX_APK_BYTES + 1))
        rejected(manifest().put("schemaVersion", 2))
    }

    @Test fun proxyRoutesAlwaysRetainDirectFallback() {
        val url = "https://github.com/example/project/releases/latest/download/update.json"
        val routes = ReleaseSource.routes(url, listOf("https://mirror.example/", "http://unsafe.example/", "https://mirror.example/"))
        assertEquals(listOf("https://mirror.example/$url", url), routes)
    }

    @Test fun slowAndFailedRoutesDoNotBlockAValidResponse() = runBlocking {
        var cancelled = false
        val result = firstSuccessful(listOf(
            suspend { try { delay(5_000); "slow" } finally { cancelled = true } },
            suspend { throw java.io.IOException("failed") },
            suspend { delay(30); "ready" },
        ))
        assertEquals("ready", result)
        assertTrue(cancelled)
    }
}
