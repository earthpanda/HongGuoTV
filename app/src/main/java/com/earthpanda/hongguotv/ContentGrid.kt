package com.earthpanda.hongguotv

import android.app.ActivityManager
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import android.view.View
import android.view.KeyEvent

internal fun VerticalGridView.configureContentGrid(rows: Boolean = false, ranking: Boolean = false) {
    setContentGridColumns(rows)
    val edge = resources.getDimensionPixelSize(R.dimen.lantern_content_grid_inset)
    setPadding(edge, resources.designPoints(if (ranking) 20f else 12f), edge, resources.designPoints(12f))
    clipChildren = false
    clipToPadding = false
    itemAnimator = null
    setHasFixedSize(true)
    val lowRam = rows && context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
    val cacheSize = when {
        !rows -> VIDEO_GRID_COLUMNS * 2
        lowRam -> 2
        else -> 4
    }
    setItemViewCacheSize(cacheSize)
    recycledViewPool.setMaxRecycledViews(0, if (rows) 4 else VIDEO_GRID_COLUMNS * 4)
    val coverPrefetchSpace = if (rows && !lowRam) resources.designPoints(VIDEO_CARD_HEIGHT_PT + VIDEO_CARD_GAP_PT) else 0
    setExtraLayoutSpace(maxOf(coverPrefetchSpace, resources.designPoints(264f)))
    val scrollBehavior = TvGridScrollBehavior(resources.displayMetrics.density)
    setSmoothScrollByBehavior(scrollBehavior)
    setSmoothScrollMaxPendingMoves(3)
    setTag(R.id.content_grid_scroll_behavior, scrollBehavior)
    fun loadRowCover(margin: Int = 0): Boolean {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.bottom <= -margin || child.top >= height + margin) continue
            if ((getChildViewHolder(child) as? CardCoverHolder)?.loadPendingCover() == true) return true
        }
        return false
    }
    lateinit var loadCovers: Runnable
    loadCovers = Runnable {
        if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE) return@Runnable
        if (scrollBehavior.isHeld || scrollState != RecyclerView.SCROLL_STATE_IDLE) return@Runnable
        val focused = findFocus()?.let(::findContainingViewHolder)
        if (focused is HomeRowAdapter.Holder) {
            focused.cards.firstOrNull { it.root.hasFocus() }?.loadPendingContent()
        } else if (focused is CardCoverHolder) {
            focused.loadPendingCover()
        }
        if (scrollBehavior.isRecentlyNavigated) {
            postDelayed(loadCovers, 100L)
        } else if (loadRowCover() || (coverPrefetchSpace > 0 && loadRowCover(coverPrefetchSpace))) {
            postOnAnimation(loadCovers)
        }
    }
    fun scheduleCovers() {
        removeCallbacks(loadCovers)
        postOnAnimation(loadCovers)
    }
    setTag(R.id.content_grid_cover_request, Runnable { scheduleCovers() })
    lateinit var prewarm: Runnable
    prewarm = Runnable {
        if (!isAttachedToWindow || !isShown || windowVisibility != View.VISIBLE) return@Runnable
        if (scrollBehavior.isHeld) return@Runnable
        if (scrollState != RecyclerView.SCROLL_STATE_IDLE || isComputingLayout || scrollBehavior.isRecentlyNavigated) {
            postDelayed(prewarm, 150L)
            return@Runnable
        }
        val currentAdapter = adapter
        if (currentAdapter !is VideoAdapter && currentAdapter !is AccountVideoAdapter && currentAdapter !is HomeRowAdapter) return@Runnable
        if (currentAdapter is HomeRowAdapter && lowRam) return@Runnable
        val target = if (currentAdapter is HomeRowAdapter) 3 else VIDEO_GRID_COLUMNS * 3
        if (recycledViewPool.getRecycledViewCount(0) < target) {
            if (currentAdapter is HomeRowAdapter) currentAdapter.prewarmStep(this)
            else recycledViewPool.putRecycledView(currentAdapter.createViewHolder(this, 0))
            postDelayed(prewarm, 50L)
        }
    }
    setTag(R.id.content_grid_prewarm, Runnable {
        removeCallbacks(prewarm)
        postDelayed(prewarm, 150L)
    })
    addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                scheduleHeldFocusRestore(scrollBehavior)
                scheduleCovers()
                requestCardPrewarm()
            } else {
                removeCallbacks(loadCovers)
                removeCallbacks(prewarm)
            }
        }
    })
    addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) {
            scheduleCovers()
            requestCardPrewarm()
        }
        override fun onChildViewDetachedFromWindow(view: View) = Unit
    })
}

internal fun VerticalGridView.requestCardPrewarm() {
    (getTag(R.id.content_grid_prewarm) as? Runnable)?.run()
}

/** Use one layout-manager slot per row when the adapter groups the cards. */
internal fun VerticalGridView.setContentGridColumns(
    rows: Boolean,
    columns: Int = VIDEO_GRID_COLUMNS,
    widthPt: Float = VIDEO_CARD_WIDTH_PT,
    gapPt: Float = VIDEO_CARD_GAP_PT,
) {
    val gap = resources.designPoints(gapPt)
    val cardWidth = resources.designPoints(widthPt)
    setNumColumns(if (rows) 1 else columns)
    setColumnWidth(if (rows) cardWidth * columns + gap * (columns - 1) else cardWidth)
    setHorizontalSpacing(gap)
    setVerticalSpacing(gap)
}

internal fun View.contentGrid(): VerticalGridView? {
    var ancestor = parent
    while (ancestor != null && ancestor !is VerticalGridView) ancestor = ancestor.parent
    return ancestor as? VerticalGridView
}

internal fun View.contentGridScrollBehavior() = contentGrid()?.scrollBehavior()

internal fun VerticalGridView.deferCardFocusEffects(): Boolean =
    scrollState != RecyclerView.SCROLL_STATE_IDLE ||
        scrollBehavior()?.let { it.isHeld || it.isRecentlyNavigated } == true

internal fun VerticalGridView.requestContentCovers() {
    (getTag(R.id.content_grid_cover_request) as? Runnable)?.run()
}

internal fun VerticalGridView.onContentGridKey(event: KeyEvent) {
    if (!isContentDirection(event.keyCode)) return
    val behavior = scrollBehavior() ?: return
    when (event.action) {
        KeyEvent.ACTION_DOWN -> {
            val vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            if (event.repeatCount == 0) {
                if (behavior.restoreHeldColumn) cancelContentGridKey()
                behavior.startColumn = if (vertical) focusedHomeRow()?.cards?.indexOfFirst { it.root.hasFocus() }
                    ?.takeIf { it >= 0 } else null
            }
            behavior.onKeyDown(event)
            val holder = findFocus()?.let(::findContainingViewHolder)
            val focused = when (holder) {
                is HomeRowAdapter.Holder -> holder.cards.firstOrNull { it.root.hasFocus() }
                is VideoAdapter.Holder -> holder.card
                else -> null
            }
            focused?.deferFocusEffects()
            if (behavior.isHeld && holder is HomeRowAdapter.Holder && !behavior.restoreHeldColumn) {
                behavior.restoreHeldColumn = true
                behavior.focusRestoreAttempts = 0
                behavior.focusRestoreVersion++
            }
        }
        KeyEvent.ACTION_UP -> {
            if (behavior.onKeyUp(event.keyCode) && behavior.restoreHeldColumn) {
                scheduleHeldFocusRestore(behavior)
            }
            requestContentCovers()
            requestCardPrewarm()
        }
    }
}

private fun VerticalGridView.scrollBehavior() =
    getTag(R.id.content_grid_scroll_behavior) as? TvGridScrollBehavior

private fun VerticalGridView.focusedHomeRow(): HomeRowAdapter.Holder? {
    val focused = findFocus() ?: return null
    return findContainingViewHolder(focused) as? HomeRowAdapter.Holder
}

private fun VerticalGridView.scheduleHeldFocusRestore(behavior: TvGridScrollBehavior) {
    if (!behavior.restoreHeldColumn || behavior.isHeld || scrollState != RecyclerView.SCROLL_STATE_IDLE) return
    val version = ++behavior.focusRestoreVersion
    // Leanback can still be delivering the last pending move when it first reports idle.
    postOnAnimationDelayed({
        if (behavior.focusRestoreVersion == version) restoreHeldFocus(behavior, version)
    }, 64L)
}

private fun VerticalGridView.restoreHeldFocus(behavior: TvGridScrollBehavior, version: Int) {
    if (behavior.isHeld || scrollState != RecyclerView.SCROLL_STATE_IDLE) return
    if (!hasFocus()) {
        cancelContentGridKey()
        return
    }
    fun retry() {
        if (++behavior.focusRestoreAttempts <= 5) scheduleHeldFocusRestore(behavior)
    }
    if (isComputingLayout || isLayoutRequested) {
        retry()
        return
    }
    val row = focusedHomeRow()
    val column = behavior.startColumn
    val target = row?.let {
        if (column == null) it.cards.firstOrNull { card -> card.root.hasFocus() }
        else it.cards.getOrNull(column)?.takeIf { card -> card.root.visibility == View.VISIBLE }
            ?: it.cards.lastOrNull { card -> card.root.visibility == View.VISIBLE }
    }
    if (target != null && !target.root.hasFocus()) target.root.requestFocus()
    if (target == null || !target.root.hasFocus()) {
        retry()
        return
    }

    postOnAnimation {
        if (behavior.focusRestoreVersion != version || behavior.isHeld ||
            scrollState != RecyclerView.SCROLL_STATE_IDLE) return@postOnAnimation
        if (focusedHomeRow() !== row || !target.root.hasFocus()) {
            retry()
            return@postOnAnimation
        }
        behavior.startColumn = null
        behavior.restoreHeldColumn = false
        target.setFocusVisual(focused = true, animate = true)
    }
}

internal fun isContentDirection(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
    else -> false
}

internal fun VerticalGridView.cancelContentGridKey() {
    val behavior = scrollBehavior() ?: return
    behavior.clearHeldKey()
    behavior.startColumn = null
    behavior.focusRestoreVersion++
    if (behavior.restoreHeldColumn) {
        behavior.restoreHeldColumn = false
        focusedHomeRow()?.cards?.firstOrNull { it.root.hasFocus() }?.let {
            it.setFocusVisual(focused = true, animate = false)
        }
    }
}
