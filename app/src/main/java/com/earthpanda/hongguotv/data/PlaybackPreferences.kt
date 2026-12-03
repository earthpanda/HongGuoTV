package com.earthpanda.hongguotv.data

import android.content.Context

internal enum class PictureMode { FIT, CROP, STRETCH }

/** User playback preferences are independent of the content provider. */
internal class PlaybackPreferences(context: Context) {
    private val values = context.applicationContext.getSharedPreferences("playback_preferences", Context.MODE_PRIVATE)
    var autoNext: Boolean
        get() = values.getBoolean("auto_next", true)
        set(value) { values.edit().putBoolean("auto_next", value).apply() }
    var speed: Float
        get() = values.getFloat("speed", 1f).takeIf { it in 0.5f..2f } ?: 1f
        set(value) { values.edit().putFloat("speed", value).apply() }
    var danmakuEnabled: Boolean
        get() = values.getBoolean("danmaku_enabled", false)
        set(value) { values.edit().putBoolean("danmaku_enabled", value).apply() }
    var danmakuSpeed: Int
        get() = values.getInt("danmaku_speed", 1).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_speed", value.coerceIn(0, 2)).apply() }
    var danmakuSize: Int
        get() = values.getInt("danmaku_size", 1).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_size", value.coerceIn(0, 2)).apply() }
    var danmakuOpacity: Int
        get() = values.getInt("danmaku_opacity", 2).coerceIn(0, 2)
        set(value) { values.edit().putInt("danmaku_opacity", value.coerceIn(0, 2)).apply() }
    var pictureMode: PictureMode
        get() = PictureMode.entries.getOrElse(values.getInt("picture_mode", 0)) { PictureMode.FIT }
        set(value) { values.edit().putInt("picture_mode", value.ordinal).apply() }
    var danmakuRows: Int
        get() = values.getInt("danmaku_rows", 2).takeIf { it in listOf(1, 2, 4) } ?: 2
        set(value) { values.edit().putInt("danmaku_rows", value).apply() }
}
