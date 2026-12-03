// 内容密钥注册表：取流时按上游 URL 登记，代理按同一条 URL 取回密钥。
package com.earthpanda.hongguotv.hongguo

internal object MediaContentKeys {
    private const val CAPACITY = 32
    private val keys = object : LinkedHashMap<String, ByteArray>(CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) =
            size > CAPACITY
    }

    @Synchronized
    fun put(url: String, key: ByteArray) {
        keys[url] = key.copyOf()
    }

    @Synchronized
    fun get(url: String): ByteArray? = keys[url]?.copyOf()
}
