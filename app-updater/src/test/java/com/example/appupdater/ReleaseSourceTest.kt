package com.example.appupdater

import org.json.JSONObject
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
}
