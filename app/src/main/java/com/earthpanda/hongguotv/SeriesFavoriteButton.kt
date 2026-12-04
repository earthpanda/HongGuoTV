package com.earthpanda.hongguotv

import android.database.sqlite.SQLiteException
import android.widget.ImageButton
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.earthpanda.hongguotv.model.SeriesSummary
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class SeriesFavoriteButton(
    private val activity: DesignPointsActivity,
    private val view: ImageButton,
) {
    private val library get() = (activity.application as HongGuoTvApplication).container.library
    private var series: SeriesSummary? = null
    private var lookup: Job? = null
    private var saving: Job? = null

    init {
        view.setOnClickListener {
            val target = series ?: return@setOnClickListener
            if (saving?.isActive == true) return@setOnClickListener
            lookup?.cancel()
            saving = activity.lifecycleScope.launch {
                try {
                    val favorite = library.toggleFavorite(target)
                    if (series?.id == target.id) render(favorite)
                } catch (error: SQLiteException) {
                    activity.showFavoriteError(error)
                }
            }
        }
    }

    fun bind(next: SeriesSummary?) {
        val changed = series?.id != next?.id
        series = next
        view.isVisible = next != null
        if (changed) {
            render(false)
            refresh()
        }
    }

    fun refresh() {
        lookup?.cancel()
        val target = series ?: return
        lookup = activity.lifecycleScope.launch {
            saving?.join()
            try {
                render(library.isFavorite(target.id))
            } catch (error: SQLiteException) {
                activity.showFavoriteError(error)
            }
        }
    }

    private fun render(favorite: Boolean) {
        view.isSelected = favorite
        view.contentDescription = activity.getString(
            if (favorite) R.string.library_unfavorite else R.string.library_favorite,
        )
    }
}
