package com.earthpanda.hongguotv

import android.app.AlertDialog
import android.app.Dialog
import android.database.sqlite.SQLiteException
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.earthpanda.hongguotv.databinding.DialogSeriesFavoriteBinding
import com.earthpanda.hongguotv.model.SeriesSummary
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class SeriesFavoriteMenu(private val activity: DesignPointsActivity) : DefaultLifecycleObserver {
    private val library get() = (activity.application as HongGuoTvApplication).container.library
    private var opening: Job? = null
    private var dialog: Dialog? = null

    init {
        activity.lifecycle.addObserver(this)
    }

    fun handleKey(
        event: KeyEvent,
        target: () -> Pair<View, SeriesSummary>?,
        onHistoryRemoved: (() -> Unit)? = null,
        onChanged: () -> Unit = {},
    ): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_MENU) return false
        val (anchor, series) = target() ?: return false
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled && opening?.isActive != true && dialog == null) {
            opening = activity.lifecycleScope.launch {
                val saved = try {
                    library.isFavorite(series.id)
                } catch (error: SQLiteException) {
                    activity.showFavoriteError(error)
                    return@launch
                }
                val current = target()
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    current != null && current.first === anchor && current.second.id == series.id
                ) show(anchor, series, saved, onHistoryRemoved, onChanged)
            }
        }
        return true
    }

    private fun show(
        anchor: View,
        series: SeriesSummary,
        saved: Boolean,
        onHistoryRemoved: (() -> Unit)?,
        onChanged: () -> Unit,
    ) {
        val popup = Dialog(activity, android.R.style.Theme_Material_Dialog)
        popup.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val binding = DialogSeriesFavoriteBinding.inflate(activity.layoutInflater)
        binding.favoriteMenuTitle.text = series.title
        val action = binding.favoriteMenuAction
        action.setText(if (saved) R.string.library_unfavorite else R.string.library_favorite)
        val iconSize = activity.resources.designPoints(26f)
        val icon = activity.getDrawable(if (saved) R.drawable.ic_favorite_filled else R.drawable.ic_favorite_outline)
        icon?.setBounds(0, 0, iconSize, iconSize)
        action.setCompoundDrawablesRelative(icon, null, null, null)
        action.setOnClickListener {
            if (!action.isClickable) return@setOnClickListener
            action.isClickable = false
            activity.lifecycleScope.launch {
                try {
                    library.setFavorite(series, !saved)
                    popup.dismiss()
                    onChanged()
                } catch (error: SQLiteException) {
                    action.isClickable = true
                    activity.showFavoriteError(error)
                }
            }
        }
        binding.favoriteMenuRemoveHistory.apply {
            visibility = if (onHistoryRemoved == null) View.GONE else View.VISIBLE
            setOnClickListener {
                popup.dismiss()
                activity.confirmHistoryRemoval(series.id) { onHistoryRemoved?.invoke() }
            }
        }
        popup.setContentView(binding.root)
        popup.setOnDismissListener { if (dialog === popup) dialog = null }
        popup.setOnKeyListener { _, code, key ->
            if (code != KeyEvent.KEYCODE_MENU) false
            else {
                if (key.action == KeyEvent.ACTION_UP && !key.isCanceled) popup.dismiss()
                true
            }
        }
        position(popup, binding.root, anchor)
        dialog = popup
        popup.show()
        action.requestFocus()
    }

    private fun position(popup: Dialog, content: View, anchor: View) {
        val frame = Rect()
        anchor.getWindowVisibleDisplayFrame(frame)
        val margin = activity.resources.designPoints(20f)
        val width = minOf(activity.resources.designPoints(384f), (frame.width() - 2 * margin).coerceAtLeast(1))
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((frame.height() - 2 * margin).coerceAtLeast(1), View.MeasureSpec.AT_MOST),
        )
        val height = content.measuredHeight
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        val anchorLeft = location[0] - frame.left
        val anchorTop = location[1] - frame.top
        val maxLeft = (frame.width() - width - margin).coerceAtLeast(margin)
        val maxTop = (frame.height() - height - margin).coerceAtLeast(margin)
        val centeredLeft = (anchorLeft + (anchor.width - width) / 2).coerceIn(margin, maxLeft)
        val centeredTop = (anchorTop + (anchor.height - height) / 2).coerceIn(margin, maxTop)
        val below = anchorTop + anchor.height + margin
        val right = anchorLeft + anchor.width + margin
        val left = anchorLeft - width - margin
        val above = anchorTop - height - margin
        val (x, y) = when {
            below in margin..maxTop -> centeredLeft to below
            right in margin..maxLeft -> right to centeredTop
            left in margin..maxLeft -> left to centeredTop
            above in margin..maxTop -> centeredLeft to above
            else -> centeredLeft to centeredTop
        }
        popup.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply {
                gravity = Gravity.TOP or Gravity.LEFT
                this.x = x
                this.y = y
                this.width = width
                this.height = height
                dimAmount = 0.2f
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        opening?.cancel()
        dialog?.dismiss()
    }
}

internal fun DesignPointsActivity.confirmHistoryRemoval(seriesId: String, onRemoved: () -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(R.string.library_remove_history)
        .setMessage(R.string.library_remove_history_hint)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.library_remove) { _, _ ->
            lifecycleScope.launch {
                try {
                    (application as HongGuoTvApplication).container.library.removeHistory(seriesId)
                    onRemoved()
                } catch (error: SQLiteException) {
                    Log.e("LocalLibrary", "Could not remove playback history", error)
                    Toast.makeText(this@confirmHistoryRemoval, R.string.library_history_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
        .show()
}

internal fun DesignPointsActivity.showFavoriteError(error: SQLiteException) {
    Log.e("LocalLibrary", "Could not access favorites", error)
    Toast.makeText(this, R.string.library_favorite_error, Toast.LENGTH_SHORT).show()
}
