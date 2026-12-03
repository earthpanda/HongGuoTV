package com.earthpanda.hongguotv

import android.content.res.Resources
import android.util.TypedValue
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt

/** Maps 1920 design points to the current screen width, as PlayTV does for TV pages. */
open class DesignPointsActivity : ComponentActivity() {
    override fun getResources(): Resources = super.getResources().also { resources ->
        val metrics = resources.displayMetrics
        if (metrics.widthPixels > 0) metrics.xdpi = metrics.widthPixels * 72f / 1920f
    }

    protected fun showFullscreen() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

internal fun Resources.designPoints(value: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_PT, value, displayMetrics).roundToInt()
