// Ported from N3urda__hongguoTV core/PlaybackModels.kt + MediaCrypto.kt (GPL-3.0-only).
package com.earthpanda.hongguotv.hongguo

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal data class Rendition(
    val quality: Int,
    val codec: String,
    val width: Int?,
    val height: Int?,
    val url: String,
    val key: ByteArray?,
    val backupUrl: String? = null,
)

/** Pure parsing of the App playback model; no network and no entitlement changes. */
internal object PlaybackModelParser {
    fun checkStatus(root: JSONObject) {
        val code = root.optInt("Code", root.optInt("code", 0))
        if (code != 0) throw IOException("播放模型被拒绝（错误码 $code）")
    }

    fun objectValue(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
            ?: runCatching { JSONObject(String(decode64(value), Charsets.UTF_8)) }.getOrNull()
        else -> null
    }

    fun model(data: JSONObject): JSONObject? = objectValue(data.opt("video_model"))
        ?: data.takeIf { it.optJSONArray("video_list") != null }

    fun fallback(model: JSONObject): String? {
        val raw = model.opt("fallback_api")
        val value = when (raw) {
            is JSONArray -> raw.optString(0)
            else -> objectValue(raw)?.str("fallback_api") ?: (raw as? String).orEmpty()
        }
        return url(value)?.takeIf { it.startsWith("https://") }
    }

    private fun url(raw: String): String? = cleanUrl(raw).trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }?.toString()

    fun renditions(model: JSONObject): List<Rendition> {
        val list = model.opt("video_list")
        val entries = when (list) {
            is JSONObject -> list.keys().asSequence()
                .mapNotNull { key -> list.optJSONObject(key)?.let { key to it } }.toList()
            is JSONArray -> list.objects().map { "" to it }
            else -> emptyList()
        }
        return entries.mapNotNull { (name, entry) ->
            runCatching {
                val codec = listOf(
                    entry.str("codec_type"),
                    entry.str("gear_des_key"),
                    entry.optJSONObject("video_meta")?.str("codec_type").orEmpty(),
                ).joinToString(" ").lowercase()
                if (codec.contains("bytevc2") ||
                    Regex("(^|[^a-z0-9])bvc2([^a-z0-9]|$)").containsMatchIn(codec)
                ) return@runCatching null
                val seed = model.str("key_seed").takeIf { it.isNotEmpty() }?.let(::decode64)
                val encryption = entry.optJSONObject("encrypt_info")
                val key = encryption?.str("spade_a").orEmpty().ifEmpty { entry.str("spade_a") }
                    .takeIf { it.isNotEmpty() }?.let(MediaCryptoPort::deriveKey)
                if (encryption != null && key == null &&
                    encryption.opt("encrypt") !in listOf(false, 0, "0", "false")
                ) return@runCatching null
                fun decodedUrl(field: String): String? = runCatching {
                    val raw = cleanUrl(entry.str(field))
                    if (raw.isEmpty()) null
                    else url(raw) ?: url(
                        if (seed != null) MediaCryptoPort.decryptUrl(raw, seed)
                        else String(decode64(raw), Charsets.UTF_8),
                    )
                }.getOrNull()
                val backup = decodedUrl("backup_url_1")
                val resolved = decodedUrl("main_url") ?: decodedUrl("play_url") ?: backup
                    ?: return@runCatching null
                val meta = entry.optJSONObject("video_meta")
                val width = entry.optInt("vwidth", meta?.optInt("vwidth", 0) ?: 0)
                val height = entry.optInt("vheight", meta?.optInt("vheight", 0) ?: 0)
                val dimensions = if (width > 0 && height > 0) minOf(width, height).toString() else ""
                val quality = qualityNumber(
                    entry.str("quality_desc")
                        .ifEmpty { meta?.str("definition").orEmpty() }
                        .ifEmpty { dimensions.ifEmpty {
                            entry.str("height").ifEmpty {
                                entry.str("vheight").ifEmpty {
                                    entry.str("quality").ifEmpty { name }
                                }
                            }
                        } },
                )
                val label = entry.str("codec_type")
                    .ifEmpty { meta?.str("codec_type").orEmpty() }.lowercase()
                Rendition(
                    quality, label, width.takeIf { it > 0 }, height.takeIf { it > 0 },
                    resolved, key, backup?.takeUnless { it == resolved },
                )
            }.getOrNull()
        }
    }

    fun qualityNumber(value: String): Int =
        Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt()
            ?: mapOf("1920" to 1080, "1280" to 720, "1024" to 576, "854" to 480, "640" to 360)[value]
            ?: value.toIntOrNull()
            ?: 0
}

internal fun cleanUrl(s: String) =
    s.replace("\\/", "/")
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

/** The subset of the reference MediaCrypto needed to resolve obfuscated URLs and content keys. */
internal object MediaCryptoPort {
    fun deriveKey(value: String): ByteArray {
        val raw = decode64(value)
        require(raw.size >= 3) { "内容密钥格式异常" }
        val length = minOf(raw.size - (raw[0].u() xor raw[1].u() xor raw[2].u()) + 47, raw.size - 1)
        require(length >= 33)
        val work = raw.copyOfRange(1, 1 + length)
        var a = 85
        var b = 246
        for (i in work.indices) {
            val old = work[i].u()
            val previous = if (i and 1 != 0) a else b
            if (i and 1 != 0) a = old else b = old
            work[i] = (-21 - Integer.bitCount(i) + (previous xor old)).toByte()
        }
        return hex(String(work.copyOfRange(1, 33), Charsets.US_ASCII)).also { require(it.size == 16) }
    }

    fun decryptUrl(value: String, seed: ByteArray): String {
        val raw = decode64(value)
        require(raw.size >= 20 && raw[0].u() == 0xa8 && raw[2].u() == 1 && raw[3].u() == 0)
        val constants = hex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524" +
                "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
        val h = digest("SHA-512", digest("SHA-512", seed) + constants)
        val bytes = aes(
            "CBC", h.copyOfRange(0, 16), h.copyOfRange(16, 32),
            raw.copyOfRange(4, 4 + (raw.size - 4) / 16 * 16),
        )
        var end = bytes.size
        val padding = bytes.last().u()
        if (padding in 1..16 && padding <= end) end -= padding
        while (end > 0 && bytes[end - 1].u() == 0) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}
