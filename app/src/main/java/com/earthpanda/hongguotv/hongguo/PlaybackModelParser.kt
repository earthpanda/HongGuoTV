// Ported from N3urda__hongguoTV core/PlaybackModels.kt + MediaCrypto.kt (GPL-3.0-only).
package com.earthpanda.hongguotv.hongguo

import java.io.IOException
import java.math.BigInteger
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
    val backupUrls: List<String> = emptyList(),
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
        ?: data.takeIf { it.has("video_list") || it.has("fallback_api") }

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
                fun decodedUrl(value: String): String? = runCatching {
                    val raw = cleanUrl(value)
                    if (raw.isEmpty()) null
                    else url(raw) ?: url(
                        if (seed != null) MediaCryptoPort.decryptUrl(raw, seed)
                        else String(decode64(raw), Charsets.UTF_8),
                    )
                }.getOrNull()
                val backupList = entry.optJSONArray("backup_url_list")?.let { array ->
                    (0 until array.length()).map(array::optString)
                }.orEmpty()
                val backups = listOf(entry.str("backup_url_1"), entry.str("backup_url")) +
                    backupList
                val urls = (listOf(entry.str("main_url"), entry.str("play_url")) + backups)
                    .mapNotNull(::decodedUrl).filter { it.startsWith("https://") }.distinct()
                val resolved = urls.firstOrNull() ?: return@runCatching null
                val meta = entry.optJSONObject("video_meta")
                val width = entry.optInt("vwidth", entry.optInt("width", meta?.optInt("vwidth", 0) ?: 0))
                val height = entry.optInt("vheight", entry.optInt("height", meta?.optInt("vheight", 0) ?: 0))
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
                    resolved, key, urls.drop(1),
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

/** Reference MediaCrypto: URL/key derivation plus MP4/CENC sample decryption. */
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

    // --- MP4/CENC 样本解密 ---

    /** 一段需要 CTR 解密的样本区间；encryptedOffset 用于子样本。 */
    data class Sample(val start: Long, val end: Long, val iv: ByteArray, val encryptedOffset: Long = 0)

    /** 可复用的 moov 索引与样本表；header 是改写后的文件头。 */
    data class Prepared(val header: ByteArray, val samples: List<Sample>, val durationMs: Long = 0L)

    private data class Box(val start: Int, val end: Int, val body: Int, val type: String)

    private fun box(data: ByteArray, at: Int, limit: Int = data.size): Box? {
        if (at < 0 || at + 8 > limit) return null
        var size = data.u32(at)
        var header = 8
        if (size == 1L) {
            if (at + 16 > limit) return null
            size = data.i64(at + 8)
            header = 16
        }
        if (size == 0L) size = (limit - at).toLong()
        if (size < header || size > limit - at) return null
        return Box(at, at + size.toInt(), at + header, String(data, at + 4, 4, Charsets.US_ASCII))
    }

    private fun movieDurationMs(data: ByteArray, box: Box): Long {
        val body = box.body
        if (body == box.end) return 0L
        val (scale, duration) = when {
            data[body].u() == 0 && box.end - body >= 20 ->
                data.u32(body + 12) to data.u32(body + 16).takeUnless { it == 0xffffffffL }
            data[body].u() == 1 && box.end - body >= 32 ->
                data.u32(body + 20) to data.i64(body + 24).takeIf { it > 0L }
            else -> return 0L
        }
        return if (scale > 0 && duration != null && duration <= Long.MAX_VALUE / 1_000)
            duration * 1_000 / scale
        else 0L
    }

    private fun find(data: ByteArray, type: String, start: Int, limit: Int): Box? {
        for (at in start..limit - 8) if (data[at + 4].toInt() == type[0].code) {
            val box = box(data, at, limit)
            if (box?.type == type) return box
        }
        return null
    }

    /** moov 位于文件开头时的结束偏移（音频/视频索引必须前置）。 */
    fun headerEnd(first: ByteArray, total: Long): Int {
        if (first.size < 16 || String(first, 4, 4, Charsets.US_ASCII) != "ftyp")
            throw IOException("不支持的视频容器")
        val ftyp = first.u32(0)
        if (ftyp < 8 || ftyp + 8 > first.size ||
            String(first, ftyp.toInt() + 4, 4, Charsets.US_ASCII) != "moov"
        ) throw IOException("视频索引不在文件开头")
        val size = first.u32(ftyp.toInt())
        val end = ftyp + size
        if (size < 8 || end > total || end > 8 * 1024 * 1024) throw IOException("视频索引大小异常")
        return end.toInt()
    }

    /** 解析 moov，得到需要解密的样本区间；key 为空表示明文片源。 */
    fun prepare(data: ByteArray, key: ByteArray?): Prepared {
        if (key == null) return Prepared(data.copyOf(), emptyList())
        val moov = box(data, data.u32(0).toInt()) ?: throw IOException("视频索引不完整")
        require(moov.type == "moov")
        val samples = mutableListOf<Sample>()
        val header = data.copyOf()
        var durationMs = 0L
        var cursor = moov.body
        while (cursor < moov.end) {
            val track = box(data, cursor, moov.end) ?: throw IOException("视频轨道格式异常")
            cursor = track.end
            if (track.type == "mvhd") durationMs = movieDurationMs(data, track)
            if (track.type != "trak") continue
            val stbl = find(data, "stbl", track.body, track.end) ?: continue
            val saiz = find(data, "saiz", stbl.body, stbl.end) ?: continue
            val saio = find(data, "saio", stbl.body, stbl.end) ?: throw IOException("视频加密索引缺失")
            val stsz = find(data, "stsz", stbl.body, stbl.end) ?: throw IOException("样本索引缺失")
            val stsc = find(data, "stsc", stbl.body, stbl.end) ?: throw IOException("块索引缺失")
            val chunks = find(data, "stco", stbl.body, stbl.end)
                ?: find(data, "co64", stbl.body, stbl.end)
                ?: throw IOException("块偏移缺失")
            fun count(at: Int, limit: Int): Int {
                if (at + 4 > limit) throw IOException("索引越界")
                return data.u32(at).also { if (it > 200000) throw IOException("索引数量过大") }.toInt()
            }
            val n = count(stsz.body + 8, stsz.end)
            val defaultSize = data.u32(stsz.body + 4)
            if (defaultSize == 0L && stsz.body + 12 + n.toLong() * 4 > stsz.end)
                throw IOException("样本索引截断")
            val sizes = LongArray(n) {
                if (defaultSize > 0) defaultSize else data.u32(stsz.body + 12 + it * 4)
            }
            val chunkCount = count(chunks.body + 4, chunks.end)
            val width = if (chunks.type == "co64") 8 else 4
            if (chunks.body + 8 + chunkCount.toLong() * width > chunks.end)
                throw IOException("块偏移截断")
            val offsets = LongArray(chunkCount) {
                if (width == 8) data.i64(chunks.body + 8 + it * width)
                else data.u32(chunks.body + 8 + it * width)
            }
            val entryCount = count(stsc.body + 4, stsc.end)
            if (stsc.body + 8 + entryCount.toLong() * 12 > stsc.end || entryCount == 0)
                throw IOException("块索引截断")
            val entries = (0 until entryCount).map {
                data.u32(stsc.body + 8 + it * 12) to data.u32(stsc.body + 12 + it * 12)
            }
            // ISO BMFF 辅助信息可能带 8 字节的 type/parameter 前缀。
            val sizeBase = saiz.body + 4 + (if (data.i32(saiz.body) and 1 != 0) 8 else 0)
            if (sizeBase + 5 > saiz.end) throw IOException("辅助索引截断")
            val auxDefault = data[sizeBase].u()
            val auxCount = count(sizeBase + 1, saiz.end)
            if (auxCount != n || (auxDefault == 0 && sizeBase + 5 + n > saiz.end))
                throw IOException("辅助索引数量不一致")
            val auxSizes = IntArray(n) { if (auxDefault > 0) auxDefault else data[sizeBase + 5 + it].u() }
            val offsetBase = saio.body + 4 + (if (data.i32(saio.body) and 1 != 0) 8 else 0)
            val offsetWidth = if (data[saio.body].u() == 1) 8 else 4
            if (count(offsetBase, saio.end) != 1 || offsetBase + 4 + offsetWidth > saio.end)
                throw IOException("不支持的辅助索引布局")
            var aux = if (offsetWidth == 8) data.i64(offsetBase + 4) else data.u32(offsetBase + 4)
            val auxEnd = aux + auxSizes.sumOf { it.toLong() }
            if (aux < 0 || auxEnd > data.size) throw IOException("辅助数据超出索引范围")
            var sampleIndex = 0
            var entry = 0
            for (chunk in offsets.indices) {
                while (entry + 1 < entries.size && entries[entry + 1].first <= chunk + 1) entry++
                val count = entries[entry].second
                if (count > n - sampleIndex || entries[entry].first > chunk + 1)
                    throw IOException("样本与块数量不一致")
                var position = offsets[chunk]
                repeat(count.toInt()) {
                    val length = sizes[sampleIndex]
                    val auxSize = auxSizes[sampleIndex]
                    if (position < 0 || length <= 0 || position > Long.MAX_VALUE - length || auxSize < 8)
                        throw IOException("样本索引异常")
                    val iv = data.copyOfRange(aux.toInt(), aux.toInt() + 8) + ByteArray(8)
                    if (auxSize == 8) samples += Sample(position, position + length, iv)
                    else {
                        if (auxSize < 10) throw IOException("不支持的加密样本格式")
                        val subs = (data[aux.toInt() + 8].u() shl 8) or data[aux.toInt() + 9].u()
                        if (auxSize != 10 + subs * 6) throw IOException("加密子样本索引异常")
                        var offset = position
                        var encrypted = 0L
                        for (sub in 0 until subs) {
                            val at = aux.toInt() + 10 + sub * 6
                            val clear = (data[at].u() shl 8) or data[at + 1].u()
                            val size = data.u32(at + 2)
                            offset += clear
                            if (offset + size > position + length) throw IOException("加密子样本越界")
                            if (size > 0) samples += Sample(offset, offset + size, iv, encrypted)
                            encrypted += size
                            offset += size
                        }
                        if (offset != position + length) throw IOException("加密子样本长度异常")
                    }
                    position += length
                    aux += auxSize
                    sampleIndex++
                }
            }
            if (sampleIndex != n) throw IOException("视频样本不完整")
            // 用 frma 里的原始编码（AVC/HEVC）替换加密标签，而不是写死 HEVC。
            var at = stbl.body
            while (at + 8 <= stbl.end) {
                val sinf = find(data, "sinf", at, stbl.end) ?: break
                val frma = find(data, "frma", sinf.body, sinf.end) ?: throw IOException("原始编码格式缺失")
                if (frma.body + 4 > frma.end) throw IOException("原始编码格式无效")
                val original = data.copyOfRange(frma.body, frma.body + 4)
                var entryAt = sinf.start - 1
                while (entryAt >= stbl.body) {
                    val type = String(data, entryAt, 4, Charsets.US_ASCII)
                    if (type == "encv" || type == "enca") {
                        original.copyInto(header, entryAt)
                        break
                    }
                    entryAt--
                }
                "free".toByteArray().copyInto(header, sinf.start + 4)
                header.fill(0.toByte(), sinf.body, sinf.end)
                at = sinf.end
            }
        }
        if (samples.isEmpty()) throw IOException("视频加密索引不可用")
        val sorted = samples.sortedBy { it.start }
        if (sorted.zipWithNext().any { (a, b) -> a.end > b.start }) throw IOException("视频样本重叠")
        return Prepared(header, sorted, durationMs)
    }

    /** 解密从绝对偏移 start 开始的一段数据；索引头部按 Prepared.header 还原。 */
    fun decrypt(data: ByteArray, start: Long, key: ByteArray?, prepared: Prepared): ByteArray {
        require(start >= 0)
        val result = data.copyOf()
        val end = start + data.size
        if (start < prepared.header.size)
            prepared.header.copyInto(
                result,
                0,
                start.toInt(),
                minOf(end, prepared.header.size.toLong()).toInt(),
            )
        if (key == null) return result
        val samples = prepared.samples
        var low = 0
        var high = samples.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (samples[middle].end <= start) low = middle + 1 else high = middle
        }
        for (i in low until samples.size) {
            val sample = samples[i]
            if (sample.start >= end) break
            val begin = maxOf(start, sample.start)
            val stop = minOf(end, sample.end)
            if (begin >= stop) continue
            val relative = begin - sample.start + sample.encryptedOffset
            val skip = (relative % 16).toInt()
            val counter = (BigInteger(1, sample.iv) + BigInteger.valueOf(relative / 16))
                .and(BigInteger.ONE.shiftLeft(128) - BigInteger.ONE)
                .toByteArray()
            val iv = ByteArray(16)
            counter.copyInto(
                iv,
                maxOf(0, 16 - counter.size),
                maxOf(0, counter.size - 16),
                counter.size,
            )
            val decrypted = aes(
                "CTR",
                key,
                iv,
                ByteArray(skip) + result.copyOfRange((begin - start).toInt(), (stop - start).toInt()),
            )
            decrypted.copyInto(result, (begin - start).toInt(), skip)
        }
        return result
    }
}
