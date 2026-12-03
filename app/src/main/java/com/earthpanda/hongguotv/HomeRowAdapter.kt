package com.earthpanda.hongguotv

import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

internal const val VIDEO_GRID_COLUMNS = 7
internal const val VIDEO_CARD_WIDTH_PT = 232f
internal const val VIDEO_CARD_GAP_PT = 26f
internal const val VIDEO_CARD_HEIGHT_PT = 382f

private const val VIDEO_POSTER_HEIGHT_PT = 348f

/** A RecyclerView item is a row of independently focusable cards. */
internal class HomeRowAdapter(
    private val onClick: (Int) -> Unit,
    private val onLongClick: ((Int) -> Boolean)? = null,
    private val ranking: Boolean = false,
) : RecyclerView.Adapter<HomeRowAdapter.Holder>() {
    private val columns = VIDEO_GRID_COLUMNS
    private data class Row(val index: Int, val cards: List<CardItem>)
    private data class CardChanges(val mask: Int)

    private val differ = AsyncListDiffer(this, object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(oldItem: Row, newItem: Row) = oldItem.index == newItem.index
        override fun areContentsTheSame(oldItem: Row, newItem: Row) = oldItem == newItem

        override fun getChangePayload(oldItem: Row, newItem: Row): CardChanges {
            var mask = 0
            for (column in 0 until maxOf(oldItem.cards.size, newItem.cards.size)) {
                if (oldItem.cards.getOrNull(column) != newItem.cards.getOrNull(column)) {
                    mask = mask or (1 shl column)
                }
            }
            return CardChanges(mask)
        }
    })
    private var latest = emptyList<CardItem>()
    private val precreatedCards = ArrayDeque<Card>()

    fun submit(items: List<CardItem>, onCommitted: (() -> Unit)? = null) {
        if (latest == items && onCommitted == null) return
        latest = items.toList()
        val rows = latest.chunked(columns).mapIndexed { index, cards -> Row(index, cards) }
        if (onCommitted != null && differ.currentList == rows) {
            differ.submitList(rows)
            onCommitted()
        } else {
            differ.submitList(rows) { onCommitted?.invoke() }
        }
    }

    internal class Card(
        val root: View,
        val tile: VideoTile,
        private val title: TextView,
        private val cover: CardCoverState,
        private val normalTitleColor: Int,
        private val focusedTitleColor: Int,
        private val showHeat: Boolean,
    ) {
        private var boundItem: CardItem? = null
        private var detailsPending = false
        private var showsFocus = false
        private var showsFocusEffects = false
        private val restoreFocusEffects = object : Runnable {
            override fun run() {
                if (!root.hasFocus() || !root.isShown) return
                if (root.contentGrid()?.deferCardFocusEffects() == true) {
                    root.postDelayed(this, 100L)
                } else {
                    setFocusEffects(visible = true, animate = true)
                }
            }
        }

        fun setFocusVisual(focused: Boolean, animate: Boolean) {
            root.removeCallbacks(restoreFocusEffects)
            if (showsFocus != focused) {
                showsFocus = focused
                title.setTextColor(if (focused) focusedTitleColor else normalTitleColor)
            }
            val deferred = focused && root.contentGrid()?.deferCardFocusEffects() == true
            setFocusEffects(visible = focused && !deferred, animate = focused && animate)
            if (deferred) root.postDelayed(restoreFocusEffects, 100L)
        }

        fun deferFocusEffects() {
            if (showsFocusEffects) setFocusVisual(focused = true, animate = false)
        }

        private fun setFocusEffects(visible: Boolean, animate: Boolean) {
            if (showsFocusEffects == visible) return
            showsFocusEffects = visible
            title.ellipsize = if (visible) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
            title.isSelected = visible
            applyCardFocus(tile, focused = visible, animate = animate)
        }

        fun bind(item: CardItem?) {
            root.visibility = if (item == null) View.GONE else View.VISIBLE
            if (boundItem == item) return

            boundItem = item
            detailsPending = item != null
            tile.hideDuration()
            root.contentDescription = null
            cover.prepare(item?.cover)
            if (item != null) {
                val nextTitle = item.title.ifBlank { "视频" }
                if (!TextUtils.equals(title.text, nextTitle)) title.text = nextTitle
            }
        }

        fun loadPendingContent(): Boolean {
            val item = boundItem ?: return false
            if (!detailsPending) return false
            detailsPending = false
            val label = if (showHeat) item.series?.heat else regularLabel(item)
            tile.setDurationText(label)
            root.contentDescription = listOfNotNull(
                item.title.takeIf { it.isNotBlank() },
                item.author.takeIf { it.isNotBlank() },
                label,
            ).joinToString("，")
            cover.load()
            return true
        }

        private fun regularLabel(item: CardItem): String? =
            item.watching?.let { entry ->
                val progress = entry.progress
                when {
                    progress.durationMs > 0 && progress.positionMs >= progress.durationMs ->
                        root.context.getString(R.string.library_episode_completed, entry.episodeNumber)
                    progress.durationMs > 0 -> root.context.getString(
                        R.string.library_episode_progress,
                        entry.episodeNumber,
                        formatVideoDuration(progress.positionMs),
                        formatVideoDuration(progress.durationMs),
                    )
                    else -> root.context.getString(R.string.series_episode_label, entry.episodeNumber)
                }
            } ?: item.series?.rank?.let {
                root.context.getString(R.string.home_rank_label, it)
            } ?: item.series?.episodeCount?.takeIf { it > 0 }?.let {
                root.context.getString(R.string.series_episode_count, it)
            } ?: item.video?.durationMs?.takeIf { it > 0 }?.let(::formatVideoDuration)

        fun recycle() {
            cover.clear()
            boundItem = null
            detailsPending = false
            tile.hideDuration()
            root.contentDescription = null
            setFocusVisual(focused = false, animate = false)
        }
    }

    internal class Holder(row: FrameLayout, val cards: List<Card>) : RecyclerView.ViewHolder(row), CardCoverHolder {
        override fun loadPendingCover(): Boolean {
            for (card in cards) {
                if (card.root.hasFocus() && card.loadPendingContent()) return true
            }
            for (card in cards) {
                if (!card.root.hasFocus() && card.loadPendingContent()) return true
            }
            return false
        }
    }

    // Create one card per idle step so that preparing a row fits between frames.
    fun prewarmStep(parent: RecyclerView) {
        if (parent.adapter !== this) return
        precreatedCards.addLast(createCard(parent, showHeat = ranking))
        if (precreatedCards.size == columns) {
            parent.recycledViewPool.putRecycledView(createViewHolder(parent, 0))
        }
    }

    companion object {
        private val titleTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val focusedState = intArrayOf(android.R.attr.state_focused)

        fun createCard(parent: ViewGroup, showHeat: Boolean = false): Card {
            val context = parent.context
            val resources = parent.resources
            val match = ViewGroup.LayoutParams.MATCH_PARENT
            val root = FrameLayout(context).apply {
                isFocusable = true
                isClickable = true
                defaultFocusHighlightEnabled = false
                clipChildren = false
                clipToPadding = false
            }
            val tile = VideoTile(context).apply {
                id = R.id.tile
                setBackgroundResource(R.drawable.lantern_video_card_placeholder)
                foreground = context.getDrawable(R.drawable.lantern_video_card_border)
                isDuplicateParentStateEnabled = true
            }
            val cover = ImageView(context).apply {
                id = R.id.cover
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            tile.addView(cover, FrameLayout.LayoutParams(match, match))
            val duration = TextView(context, null, 0, R.style.LanternCardDuration).apply {
                id = R.id.duration
                visibility = View.GONE
                setBackgroundResource(R.drawable.ranking_heat_background)
                setTextColor(context.getColor(R.color.ranking_heat_text))
                setTextSize(TypedValue.COMPLEX_UNIT_PT, 17f)
                setPadding(resources.designPoints(10f), 0, resources.designPoints(10f), 0)
                gravity = Gravity.CENTER
            }
            tile.addView(duration, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.designPoints(32f),
                Gravity.TOP or Gravity.END,
            ).apply {
                marginEnd = resources.designPoints(8f)
                topMargin = marginEnd
            })
            root.addView(tile, FrameLayout.LayoutParams(match, resources.designPoints(VIDEO_POSTER_HEIGHT_PT)))

            val titleColors = context.getColorStateList(R.color.lantern_card_title)
            val title = TextView(context).apply {
                id = R.id.title
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                marqueeRepeatLimit = -1
                typeface = titleTypeface
                setTextColor(titleColors.defaultColor)
                setTextSize(TypedValue.COMPLEX_UNIT_PT, 20f)
            }
            root.addView(title, FrameLayout.LayoutParams(match, resources.designPoints(28f)).apply {
                topMargin = resources.designPoints(VIDEO_POSTER_HEIGHT_PT + 5f)
            })
            return Card(
                root, tile, title, CardCoverState(cover),
                titleColors.defaultColor, titleColors.getColorForState(focusedState, titleColors.defaultColor),
                showHeat,
            ).also { configureCardFocus(root, tile, it::setFocusVisual) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val resources = parent.resources
        val width = resources.designPoints(VIDEO_CARD_WIDTH_PT)
        val gap = resources.designPoints(VIDEO_CARD_GAP_PT)
        val height = resources.designPoints(VIDEO_CARD_HEIGHT_PT)
        val row = FrameLayout(parent.context).apply {
            layoutParams = RecyclerView.LayoutParams(width * columns + gap * (columns - 1), height)
            clipChildren = false
            clipToPadding = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val cards = (0 until columns).map { column ->
            val card = if (precreatedCards.isEmpty()) createCard(parent, showHeat = ranking) else precreatedCards.removeFirst()
            val params = FrameLayout.LayoutParams(width, height).apply {
                marginStart = column * (width + gap)
            }
            row.addView(card.root, params)
            card
        }
        val holder = Holder(row, cards)
        cards.forEachIndexed { column, card ->
            card.root.setOnClickListener {
                currentIndex(holder, column)?.let(onClick)
            }
            onLongClick?.let { action ->
                card.root.setOnLongClickListener { currentIndex(holder, column)?.let(action) == true }
            }
        }
        return holder
    }

    private fun currentIndex(holder: Holder, column: Int): Int? {
        val rowIndex = holder.bindingAdapterPosition
        if (rowIndex == RecyclerView.NO_POSITION) return null
        val index = rowIndex * columns + column
        val shown = differ.currentList.getOrNull(rowIndex)?.cards?.getOrNull(column)
        val current = latest.getOrNull(index)
        return index.takeIf {
            shown != null && current != null && shown.id == current.id &&
                (shown.liveRoom != null) == (current.liveRoom != null)
        }
    }

    override fun getItemCount() = differ.currentList.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        bindCards(holder, position, (1 shl columns) - 1)
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty() || payloads.any { it !is CardChanges }) {
            onBindViewHolder(holder, position)
            return
        }
        val mask = payloads.fold(0) { combined, payload -> combined or (payload as CardChanges).mask }
        bindCards(holder, position, mask)
    }

    private fun bindCards(holder: Holder, position: Int, mask: Int) {
        val items = differ.currentList[position].cards
        holder.cards.forEachIndexed { index, card ->
            if (mask and (1 shl index) != 0) card.bind(items.getOrNull(index))
        }
        scheduleAttachedCover(holder)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.cards.forEach { it.recycle() }
        super.onViewRecycled(holder)
    }

    override fun onFailedToRecycleView(holder: Holder): Boolean {
        holder.cards.forEach { it.tile.animate().cancel() }
        return !holder.itemView.hasTransientState()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        precreatedCards.clear()
        super.onDetachedFromRecyclerView(recyclerView)
    }
}
