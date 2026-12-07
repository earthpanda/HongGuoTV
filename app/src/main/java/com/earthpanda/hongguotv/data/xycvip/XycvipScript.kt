package com.earthpanda.hongguotv.data.xycvip

import android.content.Context
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.brotli.dec.BrotliInputStream

internal class XycvipScript(private val client: OkHttpClient, private val context: Context) {
    private val lock = Mutex()
    private var script: String? = null

    suspend fun load(): String = lock.withLock {
        script ?: loadBundledOrDownload().also { script = it }
    }

    private fun loadBundledOrDownload(): String = try {
        context.assets.open("hongguo-api-1.0.10.br").use { decodeArchive(it.readLimited(MAX_BLOB)) }
    } catch (problem: IOException) {
        Log.w("XycvipSource", "bundled script unavailable: ${problem.javaClass.simpleName}")
        download()
    }

    private fun download(): String = decodeArchive(downloadArchive())

    private fun decodeArchive(blob: ByteArray): String {
        if (digest(blob) != ARCHIVE_HASH) throw IOException("xycvip archive checksum mismatch")
        if (blob.size <= HEADER_SIZE || blob.copyOfRange(0, 4).toString(Charsets.US_ASCII) != "HGJS" ||
            blob[4] != 1.toByte()
        ) throw IOException("xycvip script archive invalid")
        val key = MessageDigest.getInstance("SHA-256").digest(DISTRIBUTION_PIN.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(blob, 5, 16))
        }
        val compressed = cipher.doFinal(blob, HEADER_SIZE, blob.size - HEADER_SIZE)
        val plain = BrotliInputStream(ByteArrayInputStream(compressed)).use { it.readLimited(MAX_BLOB * 4) }
        if (digest(plain) != PLAIN_HASH) {
            throw IOException("xycvip script checksum mismatch")
        }
        return plain.toString(Charsets.UTF_8)
    }

    private fun downloadArchive(): ByteArray {
        var error: IOException? = null
        for (address in ARCHIVE_URLS) {
            try {
                val request = Request.Builder().url(address).build()
                val blob = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("xycvip script HTTP ${response.code}")
                    response.body?.byteStream()?.readLimited(MAX_BLOB) ?: throw IOException("xycvip script response empty")
                }
                if (digest(blob) == ARCHIVE_HASH) return blob
                error = IOException("xycvip archive checksum mismatch")
            } catch (problem: IOException) {
                error = problem
            }
        }
        throw IOException("xycvip archive unavailable", error)
    }

    private fun digest(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val ARCHIVE_REVISION = "ce9b623225f2b892b365b2bb10f3c65dd6c93b4c"
        val ARCHIVE_URLS = listOf(
            "https://cdn.jsdelivr.net/gh/xycvip/HongGuoAPI@$ARCHIVE_REVISION/output/main.br",
            "https://raw.githubusercontent.com/xycvip/HongGuoAPI/$ARCHIVE_REVISION/output/main.br",
        )
        // SHA-256 values published in the HongGuoAPI v1.0.10 distribution index.
        const val ARCHIVE_HASH = "c6a2ad131df3683d45b95f72411cb6094c371483a61f2df65a998170a6bb843a"
        const val PLAIN_HASH = "66615d4104a8bd52bb38f666c28c9ef82535ac37f457480123fc235ee2fad400"
        const val MAX_BLOB = 4 * 1024 * 1024
        const val HEADER_SIZE = 21
        // Public distribution format used by xycvip/HongGuoTV's JsScriptUpdater.
        const val DISTRIBUTION_PIN = "316311310"
    }
}

internal fun InputStream.readLimited(maxBytes: Int): ByteArray {
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream()
    while (true) {
        val bytes = read(buffer)
        if (bytes == -1) return output.toByteArray()
        if (output.size() + bytes > maxBytes) throw IOException("xycvip response too large")
        output.write(buffer, 0, bytes)
    }
}
