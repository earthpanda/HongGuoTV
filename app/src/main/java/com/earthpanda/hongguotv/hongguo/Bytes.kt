// Ported from N3urda__hongguoTV (GPL-3.0-only); SM3 is a local implementation so no extra dependency is required.
package com.earthpanda.hongguotv.hongguo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun Byte.u() = toInt() and 255

internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0)
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.u()) }

internal fun decode64(s: String): ByteArray {
    val normalized = s.replace('-', '+').replace('_', '/')
    require(normalized.length % 4 != 1) { "Invalid Base64 length" }
    return android.util.Base64.decode(normalized.padEnd((normalized.length + 3) / 4 * 4, '='), android.util.Base64.NO_WRAP)
}

internal fun ByteArray.base64(): String =
    android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)

internal fun le32(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()

internal fun be32(n: Int) = ByteBuffer.allocate(4).putInt(n).array()

internal fun le64(n: Long) =
    ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()

internal fun ByteArray.i32(at: Int, little: Boolean = false) =
    ByteBuffer.wrap(this, at, 4)
        .order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        .int

internal fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffffffffL

internal fun ByteArray.i64(at: Int, little: Boolean = false) =
    ByteBuffer.wrap(this, at, 8)
        .order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        .long

internal fun digest(algorithm: String, value: ByteArray): ByteArray =
    MessageDigest.getInstance(algorithm).digest(value)

internal fun aes(mode: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    Cipher.getInstance("AES/$mode/NoPadding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(data)
    }

internal fun xor(a: ByteArray, b: ByteArray) =
    ByteArray(a.size) { (a[it].u() xor b[it % b.size].u()).toByte() }

internal fun rol(v: Int, n: Int) = Integer.rotateLeft(v, n)

internal fun ror(v: Int, n: Int) = Integer.rotateRight(v, n)

/** SM3 (GB/T 32905-2016). */
internal fun sm3(value: ByteArray): ByteArray {
    val iv = intArrayOf(
        0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600.toInt(),
        0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt(),
    )
    val bitLength = value.size.toLong() * 8
    val padding = (64 - (value.size + 9) % 64) % 64
    val padded = value + byteArrayOf(0x80.toByte()) + ByteArray(padding) + ByteBuffer.allocate(8).putLong(bitLength).array()
    val state = iv.copyOf()
    val w = IntArray(68)
    val w1 = IntArray(64)
    var offset = 0
    while (offset < padded.size) {
        for (i in 0 until 16) {
            w[i] = padded.i32(offset + i * 4)
        }
        for (i in 16 until 68) {
            w[i] = p1(w[i - 16] xor w[i - 9] xor Integer.rotateLeft(w[i - 3], 15)) xor
                Integer.rotateLeft(w[i - 13], 7) xor w[i - 6]
        }
        for (i in 0 until 64) w1[i] = w[i] xor w[i + 4]
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (j in 0 until 64) {
            val tj = if (j < 16) 0x79cc4519 else 0x7a879d8a
            val ss1 = Integer.rotateLeft(
                Integer.rotateLeft(a, 12) + e + Integer.rotateLeft(tj, j and 31), 7,
            )
            val ss2 = ss1 xor Integer.rotateLeft(a, 12)
            val ff = if (j < 16) a xor b xor c else (a and b) or (a and c) or (b and c)
            val gg = if (j < 16) e xor f xor g else (e and f) or (e.inv() and g)
            val tt1 = ff + d + ss2 + w1[j]
            val tt2 = gg + h + ss1 + w[j]
            d = c
            c = Integer.rotateLeft(b, 9)
            b = a
            a = tt1
            h = g
            g = Integer.rotateLeft(f, 19)
            f = e
            e = p0(tt2)
        }
        state[0] = state[0] xor a
        state[1] = state[1] xor b
        state[2] = state[2] xor c
        state[3] = state[3] xor d
        state[4] = state[4] xor e
        state[5] = state[5] xor f
        state[6] = state[6] xor g
        state[7] = state[7] xor h
        offset += 64
    }
    val out = ByteBuffer.allocate(32)
    state.forEach(out::putInt)
    return out.array()
}

private fun p0(x: Int) = x xor Integer.rotateLeft(x, 9) xor Integer.rotateLeft(x, 17)

private fun p1(x: Int) = x xor Integer.rotateLeft(x, 15) xor Integer.rotateLeft(x, 23)
