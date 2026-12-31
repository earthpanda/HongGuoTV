package com.example.appupdater

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DistributionTest {
    private val hash = "a".repeat(64)
    private val service = Distribution("https://distribution.invalid", setOf(hash))
    private fun manifest() = JSONObject().put("schemaVersion",1)
        .put("distributionVersion",1).put("packageName","org.example.demo")
        .put("versionCode",12).put("versionName","1.2").put("minSdk",26)
        .put("apkUrl","https://distribution.invalid/v1/files/$hash.apk")
        .put("sha256",hash).put("size",12000)
        .put("supportedAbis",org.json.JSONArray()).put("signerSha256",org.json.JSONArray().put(hash))

    @Test fun sourceAndIdentityAreBound() {
        assertEquals(12L, service.parse(manifest(),"org.example.demo").release.versionCode)
        assertThrows(Exception::class.java) { service.parse(manifest(),"org.example.other") }
        assertThrows(Exception::class.java) { service.parse(manifest().put("sha256","b".repeat(64)),"org.example.demo") }
        assertThrows(Exception::class.java) { ReleaseSource.parse("example/demo",1,manifest()) }
        val original = manifest().put("apkUrl","https://github.com/example/demo/releases/download/v1.2/demo.apk")
        assertNotNull(ReleaseSource.parse("example/demo",1,original))
        assertThrows(Exception::class.java) { service.parse(original,"org.example.demo") }
    }
}
