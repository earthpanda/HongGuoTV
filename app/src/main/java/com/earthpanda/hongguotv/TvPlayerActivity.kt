package com.earthpanda.hongguotv

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.content.Intent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.view.isVisible
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.leanback.widget.OnChildViewHolderSelectedListener
import androidx.leanback.widget.ViewHolderTask
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackErrorCode
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import com.earthpanda.hongguotv.databinding.ActivityTvPlayerBinding
import com.earthpanda.hongguotv.data.SeriesPlaybackUnavailable
import com.earthpanda.hongguotv.data.ResolvedEpisodeSource
import com.earthpanda.hongguotv.data.MAX_EPISODE_SOURCE_FAILURES
import com.earthpanda.hongguotv.databinding.ItemCommentBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeoutOrNull
import com.earthpanda.hongguotv.model.DanmakuMessage
import com.earthpanda.hongguotv.model.ShortComment
import com.earthpanda.hongguotv.data.DEMO_MEDIA_URI
import com.earthpanda.hongguotv.data.DEMO_COLOR_BARS_URI
import com.earthpanda.hongguotv.data.PlaybackPreferences
import com.earthpanda.hongguotv.data.PictureMode
import com.earthpanda.hongguotv.model.SeriesEpisode
import com.earthpanda.hongguotv.model.SeriesDetail
import java.io.File

private const val RECOMMENDED_MIN_DURATION_MS = 20_000L

class TvPlayerActivity : DesignPointsActivity() {
    internal companion object {
        private const val STATE_EPISODE_ID = "current_episode"
        private const val STATE_SERIES_ID = "current_series"

        fun seriesIntent(context: android.content.Context, seriesId: String, episodeId: String? = null) =
            Intent(context, TvPlayerActivity::class.java)
                .putExtra(SeriesDetailActivity.EXTRA_SERIES_ID, seriesId)
                .putExtra(SeriesDetailActivity.EXTRA_EPISODE_ID, episodeId)
    }

    private var tvPlayer: TvPlayer? = null
    private val playbackData by lazy {
        ViewModelProvider(this, viewModelFactory {
            initializer {
                val container = (application as HongGuoTvApplication).container
                PlaybackDataViewModel(
                    container.content,
                    container.seriesPlayback,
                    if (seriesId == null) PlaybackQueue.items else emptyList(),
                    if (seriesId == null) PlaybackQueue.index else 0,
                )
            }
        })[PlaybackDataViewModel::class.java]
    }
    private val seriesId get() = intent.getStringExtra(SeriesDetailActivity.EXTRA_SERIES_ID)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (seriesId == null && playbackData.items.isEmpty()) {
            finish()
            return
        }
        PlaybackQueue.items = emptyList()
        val binding = ActivityTvPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        showFullscreen()
        val player = TvPlayer(
            this, binding, playbackData, savedInstanceState,
            onEpisodePlaying = { id ->
                if (seriesId != null) setResult(RESULT_OK, Intent().putExtra(SeriesDetailActivity.EXTRA_EPISODE_ID, id))
            },
        )
        tvPlayer = player
        binding.root.requestFocus()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!player.handleBack()) finish()
            }
        })
        val episodeId = savedInstanceState?.getString(STATE_EPISODE_ID)
            ?: intent.getStringExtra(SeriesDetailActivity.EXTRA_EPISODE_ID)
        lifecycleScope.launch {
            try {
                if (playbackData.items.isEmpty()) {
                    val playingSeriesId = savedInstanceState?.getString(STATE_SERIES_ID) ?: requireNotNull(seriesId)
                    playbackData.loadSeriesQueue(playingSeriesId, episodeId)
                }
                val startupWarmup = EpisodeStartupWarmup.take(playbackData.items.getOrNull(playbackData.index)?.id)
                player.playQueue(playbackData.items, playbackData.index, startupWarmup = startupWarmup)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = if (error is SeriesPlaybackUnavailable) R.string.series_no_episodes
                    else R.string.series_playback_error
                Toast.makeText(this@TvPlayerActivity, message, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent) =
        tvPlayer?.handleKey(event) == true || super.dispatchKeyEvent(event)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        tvPlayer?.handleTouch()
        return super.dispatchTouchEvent(event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_EPISODE_ID, tvPlayer?.currentItemId)
        outState.putString(STATE_SERIES_ID, playbackData.seriesDetail?.summary?.id)
        tvPlayer?.saveTimer(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() { super.onStart(); tvPlayer?.start() }
    override fun onStop() { tvPlayer?.stopAndReleaseSession(); super.onStop() }
    override fun onDestroy() { tvPlayer?.release(); super.onDestroy() }
}

internal class TvPlayer(
    private val activity: DesignPointsActivity,
    private val binding: ActivityTvPlayerBinding,
    private val playbackData: PlaybackDataViewModel,
    savedInstanceState: Bundle? = null,
    private val onEpisodePlaying: (String) -> Unit = {},
    private val onSeriesContinued: (SeriesPlaybackQueue) -> Unit = {},
    private val onBrowse: ((Int, Boolean) -> Unit)? = null,
    private val onWatchSeries: (() -> Unit)? = null,
    private val onSelectEpisode: ((SeriesEpisode) -> Unit)? = null,
    private val onControlsVisibility: (Boolean) -> Unit = {},
    private val onFocusAboveControls: () -> Boolean = { false },
    private val keepControlsVisible: () -> Boolean = { false },
) {
    private companion object {
        const val STATE_MENU_TIMER = "player_menu_timer"
        const val STATE_MENU_TIMER_END = "player_menu_timer_end"
    }

    private val resources get() = activity.resources
    private val lifecycle get() = activity.lifecycle
    private val applicationContext get() = activity.applicationContext
    private val lifecycleScope get() = activity.lifecycleScope
    private val window get() = activity.window
    private fun getString(id: Int, vararg args: Any) = activity.getString(id, *args)

    private var browsing = onBrowse != null
    private val inSeries get() = !browsing && playbackData.seriesDetail != null
    private var suspendedPosition: Long? = null
    private var suspendedPaused = false
    private var resumeAfterTab = false
    private var coverUrl: String? = null
    val currentItemId get() = activeItem?.id
    private var player: AndroidPlayer? = null
    private var proxy: MediaProxy? = null
    private val replacedProxies = mutableListOf<MediaProxy>()
    private var job: Job? = null
    private var snapshot = PlaybackSnapshot()
    private var items = emptyList<CardItem>()
    private var itemIndex = 0
    private var handledEnd = false
    private var activeItem: CardItem? = null
    private val playedSeriesIds = mutableSetOf<String>()
    private var preparedContinuation: Deferred<SeriesPlaybackQueue?>? = null
    private var continuationSwitch: Job? = null
    private var startFromBeginning = false
    private var activeSources: ResolvedSources? = null
    private var requestedQuality: Int? = null
    private var playingQuality: Int? = null
    private val automaticQualityLimit = 720.takeIf {
        android.os.Build.MODEL.equals("DBBOX-A2", ignoreCase = true) &&
            android.os.Build.SUPPORTED_64_BIT_ABIS.isEmpty()
    }
    private val preferredQuality get() = requestedQuality ?: automaticQualityLimit
    private var danmakuEnabled = false
    private var danmakuMessages = emptyList<DanmakuMessage>()
    private var lastDanmakuPosition = -1L
    private var danmakuJob: Job? = null
    private var lastProgressSave = 0L
    private var restoreMs = 0L
    private var restored = false
    private var pendingSeekTarget: Long? = null
    private var pendingSeekStartedMs = 0L
    private data class RemoteSeek(val keyCode: Int, val startMs: Long, val originMs: Long, val durationMs: Long)
    private var remoteSeek: RemoteSeek? = null
    private var previewSeekTarget: Long? = null
    private var queuedSeekTarget: Long? = null
    private val handler = Handler(Looper.getMainLooper())
    private val hidePlaybackNotice = Runnable { binding.noVideoStream.isVisible = false }
    private var queuedEpisodeIndex: Int? = null
    private var lastEpisodeKeyAt = -1_000L
    private val playQueuedEpisode = Runnable {
        val target = queuedEpisodeIndex ?: return@Runnable
        queuedEpisodeIndex = null
        if (target != itemIndex) changeVideo(target - itemIndex)
        else if (snapshot.phase == PlaybackPhase.FAILED) startItem()
    }
    private val holdDelayMs = ViewConfiguration.getLongPressTimeout().toLong()
    private val updateSeekPreview = object : Runnable {
        override fun run() {
            val gesture = remoteSeek ?: return
            val held = (SystemClock.uptimeMillis() - gesture.startMs - holdDelayMs).coerceAtLeast(0)
            previewSeekTarget = RemoteSeekMath.target(gesture.originMs, gesture.durationMs, gesture.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, held)
            renderPosition()
            handler.postDelayed(this, 33)
        }
    }
    private val commitQueuedSeek = Runnable { submitQueuedSeek() }
    private var hideScheduled = false
    private val hideControls = Runnable {
        hideScheduled = false
        if (canAutoHideControls()) setControls(false)
    }
    private var panel = ""
    private var panelReturnFocus: View? = null
    private var controlsBeforeMenu = false
    private lateinit var playerMenu: PlayerMenu
    private var speedChangeJob: Job? = null
    private var timerMinutes = 0
    private var timerEndsAt = 0L
    private val stopOnTimer = Runnable {
        timerMinutes = 0
        timerEndsAt = 0L
        player?.pause()
        if (panel == "menu") playerMenu.clearTimer()
        Toast.makeText(activity, R.string.player_menu_timer_ended, Toast.LENGTH_SHORT).show()
    }
    private val danmakuRows by lazy {
        List(4) { index ->
            TextView(activity).apply {
                setTextColor(android.graphics.Color.WHITE)
                setShadowLayer(4f, 1f, 1f, android.graphics.Color.BLACK)
                maxLines = 1
                visibility = View.GONE
                binding.danmaku.addView(this, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START,
                ).apply { topMargin = resources.designPoints(44f) * index })
            }
        }
    }
    private val commentAdapter = CommentAdapter()
    private var playbackForeground = false
    private val mediaRoutes = MediaRouteSelector()
    private var playbackGeneration = 0L
    private var needsStart = false
    private var onPlaybackFrame: (() -> Unit)? = null
    private val pipeline = DualPlaybackPipeline(
        binding.videoFrame, binding.video, lifecycleScope, ::onActiveOutputLost,
        onActiveFrame = { onPlaybackFrame?.invoke() },
    )
    private val episodePrefetcher = EpisodePrefetcher(
        lifecycle = lifecycle,
        isForeground = { playbackForeground },
        preferredSourceId = { playbackData.preferredEpisodeSourceId },
        resolve = { resolveSources(it, prefetch = true).preferQuality(preferredQuality) },
        prepareStandby = ::prepareStandby,
        discardStandby = pipeline::discard,
    )
    private lateinit var playbackPreferences: PlaybackPreferences
    private var speedApplied = false
    private val favoriteButton = SeriesFavoriteButton(activity, binding.actionFavorite)

    private fun controlActions(): List<View> = listOf(
        binding.actionWatchSeries, binding.actionNext, binding.actionFavorite,
        binding.actionComments, binding.actionAuthor, binding.actionDanmaku,
    )
    private var lastFocusedAction: View? = null

    private fun retirePlayer(target: AndroidPlayer): Job {
        if (player === target) player = null
        return pipeline.retire(target)
    }

    init {
        playbackPreferences = PlaybackPreferences(activity)
        danmakuEnabled = playbackPreferences.danmakuEnabled
        applyDanmakuAppearance()
        playerMenu = PlayerMenu(
            binding.playerMenu, playbackPreferences, ::selectEpisode, ::selectQuality, ::setPlaybackSpeed,
            ::placePicture, ::setDanmaku, ::applyDanmakuAppearance, ::setStopTimer, ::restartEpisode,
        )
        timerMinutes = savedInstanceState?.getInt(STATE_MENU_TIMER) ?: 0
        timerEndsAt = savedInstanceState?.getLong(STATE_MENU_TIMER_END) ?: 0L
        if (timerEndsAt > 0) handler.postDelayed(stopOnTimer, (timerEndsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        binding.videoFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placePicture() }
        binding.panelList.setNumColumns(1)
        binding.panelList.addOnChildViewHolderSelectedListener(object : OnChildViewHolderSelectedListener() {
            override fun onChildViewHolderSelected(parent: RecyclerView, child: RecyclerView.ViewHolder?, position: Int, subposition: Int) {
                if (child != null && parent.hasFocus()) maybeLoadMoreComments(position)
            }
        })
        binding.panelList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (panel != "comments" || dy <= 0) return
                val last = (0 until recyclerView.childCount).maxOfOrNull { index ->
                    recyclerView.getChildAdapterPosition(recyclerView.getChildAt(index))
                } ?: return
                maybeLoadMoreComments(last)
            }
        })
        setControls(false)
        controlActions().forEach { view ->
            view.setOnFocusChangeListener { _, focused ->
                if (focused) lastFocusedAction = view
            }
        }
        configurePlaybackTouch()
        binding.playIndicator.setOnClickListener { togglePlayback() }
        binding.actionNext.setOnClickListener { binding.root.requestFocus(); changeVideo(1) }
        binding.actionWatchSeries.setOnClickListener { onWatchSeries?.invoke() }
        binding.actionComments.setOnClickListener { activeItem?.let { handleAction(0, it) } }
        binding.actionAuthor.setOnClickListener { activeItem?.let { handleAction(1, it) } }
        binding.actionDanmaku.setOnClickListener { activeItem?.let { handleAction(8, it) } }
        binding.settingsHint.setOnClickListener { openPlayerMenu(settings = true) }
        binding.commentRetry.setOnClickListener { playbackData.loadComments() }
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { playbackData.comments.collect(::renderComments) }
        }
    }

    fun saveTimer(outState: Bundle) {
        outState.putInt(STATE_MENU_TIMER, timerMinutes)
        outState.putLong(STATE_MENU_TIMER_END, timerEndsAt)
    }

    fun playQueue(
        queue: List<CardItem>,
        index: Int,
        browsing: Boolean = false,
        detail: SeriesDetail? = playbackData.seriesDetail,
        startupWarmup: PlaybackWarmup? = null,
        fromBeginning: Boolean = false,
    ) {
        clearQueuedEpisodeChange()
        this.browsing = browsing
        playbackData.setQueue(queue, index, detail)
        detail?.summary?.id?.let(playedSeriesIds::add)
        items = queue
        itemIndex = index
        favoriteButton.bind(detail?.summary ?: queue.getOrNull(index)?.series)
        binding.actionWatchSeries.isVisible = browsing
        binding.actionNextLabel.setText(when {
            browsing -> R.string.player_next_series
            inSeries -> R.string.player_next_episode
            else -> R.string.player_next_video
        })
        if (activeItem?.id != queue[index].id || job?.isActive != true) {
            startFromBeginning = fromBeginning
            if (startupWarmup != null) episodePrefetcher.offer(startupWarmup)
            startItem()
        } else {
            startupWarmup?.close()
            if (!browsing) {
                setControls(false)
                if (snapshot.phase == PlaybackPhase.PLAYING) {
                    episodePrefetcher.schedule(items, itemIndex, restart = true)
                }
            }
        }
    }

    fun handleBack(): Boolean {
        when {
            panel.isNotEmpty() -> closePanel()
            remoteSeek != null -> cancelRemoteSeek()
            binding.bottomControls.isVisible -> setControls(false)
            else -> return false
        }
        return true
    }

    fun prepareItem(cover: String?) {
        if (panel.isNotEmpty()) closePanel()
        stop()
        job?.cancel()
        job = null
        danmakuJob?.cancel()
        activeItem = null
        activeSources = null
        playingQuality = null
        favoriteButton.bind(null)
        snapshot = PlaybackSnapshot()
        suspendedPosition = null
        suspendedPaused = false
        needsStart = false
        startFromBeginning = false
        resumeAfterTab = false
        items = emptyList()
        playbackData.setQueue(emptyList(), 0, null)
        binding.videoCover.isVisible = true
        displayCover(cover)
        binding.title.text = ""
        binding.eyebrow.text = ""
        binding.status.text = ""
        binding.actionWatchSeries.isVisible = false
        binding.noVideoStream.isVisible = false
        clearDanmaku()
        if (!keepControlsVisible()) setControls(false)
    }

    fun suspendEmbedded() {
        resumeAfterTab = job?.isActive == true &&
            snapshot.phase !in setOf(PlaybackPhase.PAUSED, PlaybackPhase.ENDED, PlaybackPhase.FAILED)
        stop()
        dismissControls()
    }

    private fun releaseSession() {
        if (job != null) {
            needsStart = activeItem != null
            suspendedPosition = snapshot.positionMs.takeIf { it > 0 } ?: restoreMs.takeIf { it > 0 }
            suspendedPaused = snapshot.phase == PlaybackPhase.PAUSED && !resumeAfterTab
        }
        job?.cancel()
        job = null
        danmakuJob?.cancel()
        player?.let(::retirePlayer)
        proxy?.close()
        proxy = null
        closeReplacedProxies()
        resumeAfterTab = false
    }

    fun resumeEmbedded() {
        start()
        if (resumeAfterTab) {
            resumeAfterTab = false
            player?.play()
        }
    }

    private fun displayCover(url: String?) {
        if (coverUrl == url) return
        coverUrl = url
        CardImageLoader.loadPlayerCover(binding.videoCoverImage, url)
    }

    private fun closeReplacedProxies() {
        replacedProxies.forEach(MediaProxy::close)
        replacedProxies.clear()
    }

    private fun startItem(sourceOverride: ResolvedSources? = null, fromEndOfStream: Boolean = false) {
        val item = items.getOrNull(itemIndex) ?: return
        if (!playbackForeground) {
            needsStart = true
            return
        }
        needsStart = false
        cancelSeriesContinuation()
        val fromBeginning = startFromBeginning
        startFromBeginning = false
        val generation = ++playbackGeneration
        onPlaybackFrame = null
        val startedAt = SystemClock.elapsedRealtime()
        val quality = preferredQuality
        val nextCandidate = episodePrefetcher.take(item.id)?.let { candidate ->
            val candidateSources = ResolvedSources(candidate.urls, candidate.resolvedAtMs, candidate.source)
            if (sourceOverride == null && candidateSources.preferQuality(quality).urls.firstOrNull() == candidate.urls.firstOrNull()) {
                candidate
            } else {
                candidate.close()
                null
            }
        }
        val wasWarmed = nextCandidate?.warmed == true
        saveProgress(completed = fromEndOfStream || snapshot.phase == PlaybackPhase.ENDED)
        val previousItem = activeItem
        val seriesId = item.series?.id ?: item.video?.seriesId
        val sameSeries = seriesId != null && seriesId == (previousItem?.series?.id ?: previousItem?.video?.seriesId)
        if (panel == "comments" && activeItem?.id != item.id) closePanel()
        activeItem = item
        activeSources = sourceOverride
        playingQuality = null
        favoriteButton.bind(playbackData.seriesDetail?.summary ?: item.series)
        if (panel == "menu") {
            playerMenu.updateCurrentEpisode(item.id)
            playerMenu.updateResolution(0, availableQualities(), requestedQuality)
        }
        job?.cancel()
        danmakuJob?.cancel(); danmakuMessages = emptyList(); lastDanmakuPosition = -1
        clearDanmaku()
        val previousPlayer = player
        val preparedPlayer = pipeline.promote(
            nextCandidate.takeIf { suspendedPosition == null && !suspendedPaused },
            previousPlayer,
            playbackPreferences.speed.toDouble(),
        )
        if (preparedPlayer != null) {
            player = preparedPlayer
        } else if (previousPlayer?.state?.value?.phase in setOf(
                PlaybackPhase.PLAYING, PlaybackPhase.PREPARING, PlaybackPhase.BUFFERING,
            )) {
            previousPlayer?.pause()
        }
        nextCandidate?.promoteRequest()
        episodePrefetcher.cancel()
        val preparedBridge = nextCandidate?.bridge
        var preparedBridgeUsed = preparedPlayer != null
        speedApplied = preparedPlayer != null
        // loadNetwork queues the replacement asynchronously. Keep the previous
        // sources reachable until the native player reports the new state.
        proxy?.let(replacedProxies::add)
        proxy = preparedBridge.takeIf { preparedPlayer != null }
        if (preparedPlayer != null) closeReplacedProxies()
        snapshot = PlaybackSnapshot()
        handledEnd = false
        lastProgressSave = 0; restoreMs = 0; restored = false
        cancelRemoteSeek()
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = null
        binding.videoCover.isVisible = !sameSeries && preparedPlayer == null
        if (!sameSeries) {
            handler.removeCallbacks(hidePlaybackNotice)
            hidePlaybackNotice.run()
            displayCover(item.cover)
        }
        binding.title.text = item.title.ifBlank { "视频" }
        val socialAvailable = item.video?.let(playbackData::supportsEpisodeSocial) == true
        binding.eyebrow.text = when {
            item.live -> "直播 · ${item.author}"
            item.series != null && item.video == null -> getString(R.string.player_recommend_preview)
            socialAvailable -> item.video?.let { "@${item.author}   赞 ${it.likeCount} · 评论 ${it.commentCount}   ${formatVideoDuration(it.durationMs)}" }
            else -> ""
        }
        binding.actionComments.isVisible = socialAvailable
        binding.actionDanmaku.isVisible = socialAvailable
        binding.actionAuthor.visibility = if (item.video?.authorSecUid?.isNotBlank() == true) View.VISIBLE else View.GONE
        binding.actionDanmakuLabel.text = if (danmakuEnabled) "弹幕：开" else "弹幕：关"
        if (danmakuEnabled && socialAvailable) loadDanmaku(item)
        binding.status.text = ""
        if (!keepControlsVisible()) setControls(false)
        val positionToRestore = suspendedPosition
        suspendedPosition = null
        val playWhenReady = !suspendedPaused
        suspendedPaused = false
        job = lifecycleScope.launch {
            var searchingForPicture = false
            var unavailableMessage: String? = null
            var skipUnavailable = true
            try {
                val resume = if (fromBeginning) null else item.video?.let { playbackData.resumeProgress(it) }
                restoreMs = positionToRestore ?: resume?.positionMs ?: 0L
                android.util.Log.i("LanternPlayback", "switch prepared elapsedMs=${SystemClock.elapsedRealtime() - startedAt} restore=${restoreMs > 1000}")
                val preloadedSources = sourceOverride?.takeIf { it.isRecent() }
                    ?: episodePrefetcher.sourcesFor(item.id, nextCandidate)
                var sources = (preloadedSources ?: resolveSources(item)).preferQuality(quality)
                check(item.liveRoom != null || sources.urls.isNotEmpty()) { "该分集暂不可播放" }
                var sourceFailures = sources.source?.failedAttempts ?: 0
                var refreshedSources = false
                android.util.Log.i("LanternPlayback", "switch source elapsedMs=${SystemClock.elapsedRealtime() - startedAt} source=${sources.sourceId} candidates=${sources.urls.size} preloaded=${preloadedSources != null}")
                var retries = 0
                var outputFallback = false
                var retriedStartup = false
                var lastPosition = restoreMs
                while (true) {
                activeSources = sources
                val useStandby = retries == 0 && !refreshedSources && !outputFallback &&
                    preparedPlayer != null && player === preparedPlayer
                val mediaUrl = item.liveRoom?.let {
                    playbackData.resolveLive(it).streamUrl
                } ?: sources.urls.takeIf { it.isNotEmpty() }?.let { it[retries % it.size] } ?: item.url
                playingQuality = sources.qualityOf(mediaUrl)
                if (panel == "menu") playerMenu.updateResolution(0, availableQualities(), menuSelectedQuality())
                if (!useStandby && !pipeline.awaitActiveOutput()) {
                    unavailableMessage = "视频输出暂不可用，请稍后重试"
                    skipUnavailable = false
                    break
                }
                val demoResource = when (mediaUrl) {
                    DEMO_MEDIA_URI -> R.raw.demo_clip
                    DEMO_COLOR_BARS_URI -> R.raw.demo_color_bars
                    else -> null
                }
                val bridge = when {
                    demoResource != null -> null
                    !retriedStartup && retries == 0 && !outputFallback && !refreshedSources &&
                        item.liveRoom == null && preparedBridge != null -> preparedBridge
                    else -> MediaProxy(mediaUrl, contentKey = sources.source?.contentKeys?.get(mediaUrl))
                }
                if (preparedBridge != null && bridge === preparedBridge) preparedBridgeUsed = true
                proxy = bridge
                val created = player ?: AndroidPlayer.create(applicationContext).also {
                    if (!pipeline.bind(it)) {
                        pipeline.retire(it)
                        error("无法连接视频输出")
                    }
                    player = it
                }
                val duration = resume?.durationMs ?: item.video?.durationMs ?: 0L
                val initialPosition = restoreMs.takeIf {
                    !item.live && if (sourceOverride != null) {
                        it > 0L && (duration <= 0L || it < duration)
                    } else it > 1_000L && it < duration - 3_000L
                } ?: 0L
                created.setOnEndOfStreamListener {
                    val next = items.getOrNull(itemIndex + 1)
                    val candidate = next?.let { episodePrefetcher.peek(it.id) }
                    if (generation == playbackGeneration && player === created &&
                        !browsing && !item.live && playbackForeground && !handledEnd &&
                        playbackPreferences.autoNext && queuedEpisodeIndex == null &&
                        pendingSeekTarget == null && queuedSeekTarget == null && remoteSeek == null &&
                        suspendedPosition == null && !suspendedPaused &&
                        candidate != null &&
                        ResolvedSources(candidate.urls, candidate.resolvedAtMs, candidate.source)
                            .preferQuality(preferredQuality).urls.firstOrNull() == candidate.urls.firstOrNull() &&
                        pipeline.canPromote(candidate, created, playbackPreferences.speed.toDouble())
                    ) {
                        handledEnd = true
                        android.util.Log.i("LanternPlayback", "switch at end of stream before teardown completes")
                        changeVideo(1, fromEndOfStream = true)
                    }
                }
                val result = if (useStandby) CommandResult.Accepted
                    else loadSource(created, bridge, item.live, demoResource, initialPosition, playWhenReady)
                val sourceId = sources.sourceId
                var firstFrameAt: Long? = null
                var sourceConfirmed = false
                fun confirmSource(value: PlaybackSnapshot) {
                    val frameAt = firstFrameAt ?: return
                    if (sourceId == null || sourceConfirmed || !playbackForeground ||
                        (browsing && (value.durationMs ?: 0L) <= RECOMMENDED_MIN_DURATION_MS)
                    ) return
                    sourceConfirmed = true
                    sourceFailures = 0
                    sources = sources.copy(source = sources.source?.copy(failedAttempts = 0))
                    activeSources = sources
                    episodePrefetcher.rememberPlayedSource(item.id, sources, mediaUrl)
                    android.util.Log.i(
                        "EpisodeSource",
                        "item=${item.id} source=$sourceId result=first_frame elapsedMs=${frameAt - startedAt} durationMs=${value.durationMs}",
                    )
                }
                if (sourceId != null && result is CommandResult.Accepted) {
                    val mediaGeneration = created.state.value.generation
                    onPlaybackFrame = {
                        val value = created.state.value
                        if (generation == playbackGeneration &&
                            value.generation == mediaGeneration && value.phase == PlaybackPhase.PLAYING
                        ) {
                            onPlaybackFrame = null
                            firstFrameAt = SystemClock.elapsedRealtime()
                            confirmSource(value)
                        }
                    }
                }
                restored = !useStandby && initialPosition > 0L
                if (restored) android.util.Log.i("LanternPlayback", "resume initial positionMs=$initialPosition")
                android.util.Log.i("LanternPlayback", "switch command elapsedMs=${SystemClock.elapsedRealtime() - startedAt} standby=$useStandby accepted=${result !is CommandResult.Rejected}")
                val rejection = (result as? CommandResult.Rejected)?.failure
                val canRetryStartup = !retriedStartup && bridge != null && !item.live
                if (rejection != null && !searchingForPicture &&
                    !(canRetryStartup && rejection.code == PlaybackErrorCode.PIPELINE_FAILED) &&
                    rejection.code != PlaybackErrorCode.SOURCE_IO &&
                    (sourceId == null || !isMediaFailure(rejection.code))
                ) {
                    unavailableMessage = "无法打开视频：${rejection.code}"
                    break
                }
                val attemptStartedAt = SystemClock.elapsedRealtime()
                var attemptPlayed = false
                var audioStartedAt: Long? = null
                var missingVideo = false
                var shortPreview = false
                val failure = if (rejection != null) created.state.value else created.state.first { value ->
                    when (value.phase) {
                        PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING, PlaybackPhase.PAUSED,
                        PlaybackPhase.ENDED, PlaybackPhase.FAILED -> closeReplacedProxies()
                        else -> Unit
                    }
                    snapshot = value
                    if (browsing && sourceId != null && (value.durationMs ?: 0L) in 1L..RECOMMENDED_MIN_DURATION_MS) {
                        shortPreview = true
                        return@first true
                    }
                    confirmSource(value)
                    val media = value.mediaInfo
                    val hasPicture = (item.video == null && item.series == null) || (media?.videoStreamCount ?: 0) > 0
                    val audioOnly = !hasPicture && (media?.audioStreamCount ?: 0) > 0
                    if (audioOnly && value.phase == PlaybackPhase.ENDED) {
                        missingVideo = true
                        return@first true
                    }
                    if (audioOnly && value.phase == PlaybackPhase.PLAYING) {
                        val now = SystemClock.elapsedRealtime()
                        val started = audioStartedAt ?: now.also { audioStartedAt = it }
                        if (now - started >= 750L) {
                            missingVideo = true
                            return@first true
                        }
                    }
                    if (hasPicture && value.phase == PlaybackPhase.PLAYING && (restored || restoreMs <= 1000)) {
                        if (restoreMs <= 1000 || value.positionMs >= restoreMs - 2000) {
                            lastPosition = value.positionMs
                            restoreMs = 0
                        }
                    }
                    if (hasPicture && value.phase == PlaybackPhase.PLAYING && !attemptPlayed) {
                        attemptPlayed = true
                        android.util.Log.i("LanternPlayback",
                            "quality requested=${requestedQuality ?: "auto"} active=${playingQuality ?: videoResolution()} available=${sources.qualities.joinToString(",")}")
                        if (sourceOverride != null && requestedQuality != null && playingQuality != requestedQuality) {
                            Toast.makeText(activity, getString(R.string.player_menu_quality_fallback, requestedQuality!!),
                                Toast.LENGTH_SHORT).show()
                        }
                        android.util.Log.i("LanternPlayback", "playing elapsedMs=${SystemClock.elapsedRealtime() - startedAt} warmed=$wasWarmed standby=$useStandby")
                        onEpisodePlaying(item.id)
                        searchingForPicture = false
                        if (!sameSeries) hidePlaybackNotice.run()
                        if (!item.live) mediaRoutes.recordStart(mediaUrl, SystemClock.elapsedRealtime() - attemptStartedAt)
                        if (item.video?.seriesId != null && sourceId == null) {
                            episodePrefetcher.rememberPlayedSource(item.id, sources, mediaUrl)
                        }
                    }
                    if (hasPicture && (value.phase == PlaybackPhase.PLAYING ||
                            !playWhenReady && value.phase == PlaybackPhase.PAUSED) && binding.videoCover.isVisible
                    ) {
                        binding.videoCover.visibility = View.GONE
                    }
                    if (hasPicture && value.phase == PlaybackPhase.PLAYING) {
                        episodePrefetcher.schedule(items, itemIndex)
                        if (itemIndex == items.lastIndex) prepareSeriesContinuation()
                    }
                    if (!item.live && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED) && !speedApplied) {
                        speedApplied = true
                        val speed = playbackPreferences.speed.toDouble()
                        if (value.speed != speed) created.setSpeed(speed)
                    }
                    val playing = value.phase == PlaybackPhase.PLAYING
                    binding.playIndicator.setImageResource(if (playing) R.drawable.ic_player_pause else R.drawable.ic_player_play)
                    binding.playIndicator.contentDescription = getString(if (playing) R.string.player_pause else R.string.player_play)
                    if (value.phase == PlaybackPhase.PLAYING && onBrowse != null && !playbackForeground) {
                        created.pause()
                    }
                    if (value.phase == PlaybackPhase.ENDED && !handledEnd && !item.live) {
                        handledEnd = true
                        saveProgress()
                        if (queuedEpisodeIndex == null && (onBrowse == null || playbackForeground) &&
                            playbackPreferences.autoNext && (browsing || itemIndex < items.lastIndex)
                        ) {
                            changeVideo(1)
                            return@first false
                        }
                        if (queuedEpisodeIndex == null && itemIndex == items.lastIndex) continueAfterFinalEpisode()
                        if (!browsing) setControls(true)
                    }
                    updateKeepScreenOn()
                    if (hasPicture && !restored && value.seekable && value.durationMs != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        restored = true
                        if (restoreMs > 1000 && restoreMs < value.durationMs!! - 3000) created.seekTo(restoreMs, SeekMode.ACCURATE)
                        else restoreMs = 0
                    }
                    if (value.phase == PlaybackPhase.PLAYING) {
                        if (restoreMs <= 1000 && SystemClock.elapsedRealtime() - lastProgressSave >= 5_000) { lastProgressSave = SystemClock.elapsedRealtime(); saveProgress() }
                        updateDanmaku(value.positionMs)
                    }
                    if (value.phase == PlaybackPhase.FAILED) { pendingSeekTarget = null; queuedSeekTarget = null; cancelRemoteSeek(); handler.removeCallbacks(commitQueuedSeek) }
                    val target = pendingSeekTarget
                    if (target != null && value.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED)) {
                        val elapsed = android.os.SystemClock.elapsedRealtime() - pendingSeekStartedMs
                        if (kotlin.math.abs(value.positionMs - target) <= 2000 ||
                            (value.phase == PlaybackPhase.PLAYING && value.positionMs > target && value.positionMs - target <= elapsed + 2000)) {
                            android.util.Log.i("LanternPlayback", "seek completed positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            if (queuedSeekTarget != null && remoteSeek == null) handler.post(commitQueuedSeek)
                        } else if (elapsed > 10_000) {
                            android.util.Log.w("LanternPlayback", "seek timed out positionMs=${value.positionMs} targetMs=$target")
                            pendingSeekTarget = null
                            queuedSeekTarget = null
                        }
                    }
                    binding.status.text = when (value.phase) {
                        PlaybackPhase.PLAYING -> if (!hasPicture) "正在加载画面" else if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "正在播放"
                        PlaybackPhase.PAUSED -> if (remoteSeek != null) "松开确认跳转" else if (pendingSeekTarget != null || queuedSeekTarget != null) "正在跳转" else "已暂停"
                        PlaybackPhase.FAILED -> if (sameSeries) "" else "播放失败：${value.failure?.code ?: "未知错误"}，按确认重试"
                        PlaybackPhase.ENDED -> if (inSeries && itemIndex == items.lastIndex) getString(R.string.series_end) else "播放结束"
                        else -> ""
                    }
                    renderPosition()
                    scheduleControlsHide()
                    placePicture()
                    if (panel == "menu") playerMenu.updateResolution(menuVideoResolution(), availableQualities(), menuSelectedQuality())
                    value.phase == PlaybackPhase.FAILED
                }
                val code = rejection?.code ?: failure.failure?.code
                if (code == PlaybackErrorCode.PIPELINE_FAILED) skipUnavailable = false
                if (missingVideo) {
                    searchingForPicture = true
                    if (!sameSeries) {
                        binding.noVideoStream.setText(R.string.player_no_video_stream)
                        binding.noVideoStream.isVisible = true
                    }
                    setControls(false)
                    created.pause()
                }
                onPlaybackFrame = null
                if (!item.live && (isMediaFailure(code) || missingVideo || shortPreview)) {
                    mediaRoutes.recordFailure(mediaUrl)
                    episodePrefetcher.forget(item.id)
                }
                android.util.Log.w("LanternPlayback", "playback failed code=$code missingVideo=$missingVideo positionMs=$lastPosition retry=$retries")
                if (!attemptPlayed && canRetryStartup && code == PlaybackErrorCode.PIPELINE_FAILED) {
                    retriedStartup = true
                    episodePrefetcher.cancel()
                    val release = retirePlayer(created)
                    if (withTimeoutOrNull(4_000) { release.join(); true } != true) {
                        unavailableMessage = "播放器仍在释放，请稍后重试"
                        skipUnavailable = false
                        break
                    }
                    proxy?.close()
                    proxy = null
                    closeReplacedProxies()
                    speedApplied = false
                    restoreMs = lastPosition
                    restored = false
                    android.util.Log.i("LanternPlayback", "retry same episode after pipeline startup failure")
                    continue
                }
                if (!outputFallback && code == PlaybackErrorCode.OUTPUT_FAILED) {
                    pipeline.disable()
                    // Reopen the same media after a renderer failure, not the next URL.
                    episodePrefetcher.cancel()
                    val release = retirePlayer(created)
                    if (withTimeoutOrNull(4_000) { release.join(); true } != true) {
                        unavailableMessage = "播放器仍在释放，请稍后重试"
                        skipUnavailable = false
                        break
                    }
                    proxy?.close(); proxy = null
                    outputFallback = true
                    android.util.Log.i("LanternPlayback", "reopen source after output failure sourceAttempt=$retries")
                    speedApplied = false
                    restoreMs = lastPosition
                    restored = false
                    binding.videoCover.isVisible = !sameSeries
                    binding.status.text = "正在重新加载"
                    setControls(false)
                    continue
                }
                if (shortPreview && sourceId == null) {
                    retries = sources.urls.lastIndex
                }
                val sourceFailure = isMediaFailure(code) || missingVideo || shortPreview
                val failedSource = sources.source?.takeIf { sourceFailure }
                var refreshed = false
                if (failedSource != null) {
                    sourceFailures++
                    android.util.Log.w("EpisodeSource", "item=${item.id} source=$sourceId result=media_failed consecutive=$sourceFailures/$MAX_EPISODE_SOURCE_FAILURES code=$code")
                    val switchSource = sourceFailures >= MAX_EPISODE_SOURCE_FAILURES
                    val refreshCachedSource = !attemptPlayed && code == PlaybackErrorCode.SOURCE_IO &&
                        preloadedSources != null && !refreshedSources
                    if (switchSource || refreshCachedSource || retries >= sources.urls.lastIndex) {
                        refreshedSources = true
                        val next = resolveSources(item, previousSource = failedSource.copy(failedAttempts = sourceFailures))
                            .preferQuality(quality)
                        if (next.urls.isEmpty()) {
                            unavailableMessage = if (searchingForPicture) getString(R.string.player_no_video_stream)
                                else "该分集暂不可播放"
                            break
                        }
                        val sameUrls = next.sourceId == sourceId && next.urls == sources.urls
                        sources = next
                        sourceFailures = next.source?.failedAttempts ?: 0
                        refreshed = !sameUrls
                        outputFallback = false
                    }
                }
                if (failedSource == null && searchingForPicture && retries >= sources.urls.lastIndex) {
                    unavailableMessage = getString(R.string.player_no_video_stream)
                    break
                }
                if (!searchingForPicture && (!sourceFailure || sourceId == null && (code != PlaybackErrorCode.SOURCE_IO || retries >= 2))) {
                    unavailableMessage = binding.status.text.toString()
                    break
                }
                retries = if (refreshed) 0 else retries + 1
                speedApplied = false
                proxy?.close(); proxy = null
                val release = retirePlayer(created)
                if (withTimeoutOrNull(4_000) { release.join(); true } != true) {
                    unavailableMessage = "播放器仍在释放，请稍后重试"
                    skipUnavailable = false
                    break
                }
                restoreMs = lastPosition
                restored = false
                if (searchingForPicture) {
                    binding.status.text = "正在切换播放地址"
                } else {
                    binding.status.text = "连接中断，正在切换播放地址"
                    if (!sameSeries) setControls(true)
                    if (item.live || attemptPlayed || retries >= sources.urls.size) delay(retries * 1000L)
                }
                lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                unavailableMessage = e.message ?: "播放失败"
            }
            finally {
                if (generation == playbackGeneration) {
                    onPlaybackFrame = null
                    closeReplacedProxies()
                }
                if (!preparedBridgeUsed) preparedBridge?.close()
            }
            unavailableMessage?.let { message ->
                yield()
                if (generation == playbackGeneration && queuedEpisodeIndex == null) {
                    handleUnavailable(message, skipUnavailable && sourceOverride == null, sameSeries)
                }
            }
        }
    }

    private fun handleUnavailable(message: String, skipUnavailable: Boolean, sameSeries: Boolean) {
        snapshot = snapshot.copy(phase = PlaybackPhase.FAILED)
        updateKeepScreenOn()
        if (playbackForeground) {
            if (sameSeries) {
                binding.status.text = ""
                setControls(false)
                binding.noVideoStream.setText(R.string.player_episode_load_failed)
                binding.noVideoStream.isVisible = true
                handler.removeCallbacks(hidePlaybackNotice)
                handler.postDelayed(hidePlaybackNotice, 3_000L)
            }
            if (browsing && onBrowse != null) {
                onBrowse.invoke(1, true)
                return
            }
            if (skipUnavailable && itemIndex < items.lastIndex) {
                changeVideo(1)
                return
            }
        }
        if (!sameSeries) {
            binding.status.text = message
            if (playbackForeground) setControls(true)
        }
    }

    private fun prepareSeriesContinuation(): Deferred<SeriesPlaybackQueue?>? {
        val detail = playbackData.seriesDetail ?: return null
        if (browsing || !playbackForeground || !playbackPreferences.autoNext) return null
        preparedContinuation?.let { return it }
        val excludedIds = playedSeriesIds.toSet()
        return lifecycleScope.async {
            try {
                withContext(Dispatchers.IO) {
                    playbackData.readContinuation(detail, excludedIds) { item ->
                        withContext(Dispatchers.Main.immediate) { episodePrefetcher.prefetchSources(item) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("LanternPlayback", "series continuation unavailable for ${detail.summary.id}", error)
                null
            }
        }.also { preparedContinuation = it }
    }

    private fun continueAfterFinalEpisode() {
        val pending = prepareSeriesContinuation() ?: return
        val generation = playbackGeneration
        continuationSwitch = lifecycleScope.launch {
            val next = withTimeoutOrNull(15_000L) { pending.await() } ?: return@launch
            yield()
            if (generation != playbackGeneration || !playbackForeground || !playbackPreferences.autoNext ||
                queuedEpisodeIndex != null || snapshot.phase != PlaybackPhase.ENDED
            ) return@launch
            continuationSwitch = null
            if (panel.isNotEmpty()) closePanel()
            android.util.Log.i("LanternPlayback",
                "series continuation from=${playbackData.seriesDetail?.summary?.id} to=${next.detail.summary.id} type=${next.detail.summary.type}")
            onSeriesContinued(next)
            playQueue(next.items, next.index, detail = next.detail, fromBeginning = true)
        }
    }

    private fun cancelSeriesContinuation() {
        continuationSwitch?.cancel()
        continuationSwitch = null
        preparedContinuation?.cancel()
        preparedContinuation = null
    }

    private suspend fun prepareStandby(item: CardItem, candidate: PlaybackWarmup) {
        val current = player ?: return
        if (browsing || !pipeline.canPrepare) return
        val resume = item.video?.let { playbackData.resumeProgress(it) }
        if (resume != null && resume.positionMs > 1_000L && resume.positionMs < resume.durationMs - 3_000L) return
        val state = current.state.first {
            val remainingMs = (it.durationMs ?: 0L) - it.positionMs
            it.phase == PlaybackPhase.PLAYING && it.bufferedPercent == 100 &&
                remainingMs > 0L && remainingMs <= pipeline.prepareWindowMs * it.speed
        }
        if (player !== current || !playbackForeground || !playbackPreferences.autoNext ||
            queuedEpisodeIndex != null || !candidate.isRecent() ||
            !candidate.matchesPreference(playbackData.preferredEpisodeSourceId)
        ) return
        val speed = playbackPreferences.speed.toDouble()
        if (state.speed != speed) return
        android.util.Log.i("LanternPlayback", "standby prepare remainingMs=${state.durationMs!! - state.positionMs} speed=$speed")
        pipeline.prepare(candidate, current, speed)
    }

    private fun isMediaFailure(code: PlaybackErrorCode?) = when (code) {
        PlaybackErrorCode.SOURCE_IO, PlaybackErrorCode.UNSUPPORTED_MEDIA, PlaybackErrorCode.DECODE_FAILED,
        PlaybackErrorCode.SOURCE_CHANGED, PlaybackErrorCode.SOURCE_SEEK_UNSUPPORTED -> true
        else -> false
    }

    private suspend fun resolveSources(
        item: CardItem, previousSource: ResolvedEpisodeSource? = null,
        prefetch: Boolean = false,
    ): ResolvedSources {
        val provided = if (previousSource == null) {
            (listOf(item.url) + item.video?.playUrls.orEmpty()).filter(String::isNotBlank).distinct()
        } else {
            emptyList()
        }
        val resolved = if (provided.isEmpty()) {
            item.video?.let { playbackData.resolveEpisode(it, previousSource, prefetch) }
        } else {
            null
        }
        val urls = resolved?.urls ?: provided
        return ResolvedSources(if (item.live) urls else mediaRoutes.order(urls), source = resolved)
    }

    private suspend fun loadSource(
        player: AndroidPlayer, bridge: MediaProxy?, live: Boolean, demoResource: Int?, startPositionMs: Long,
        playWhenReady: Boolean,
    ): CommandResult {
        val options = PlaybackOptions(playWhenReady = playWhenReady, startPositionMs = startPositionMs)
        if (bridge != null) {
            return if (live) player.loadNetwork(bridge.url, options)
                else player.loadNetwork(bridge.url, options, SHORT_VIDEO_BUFFER_TARGET_MS)
        }
        val resource = requireNotNull(demoResource)
        val sample = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val file = File(activity.cacheDir, "${resources.getResourceEntryName(resource)}-v1.mp4")
            if (!file.isFile) {
                val temporary = File.createTempFile("demo-clip-", ".mp4", activity.cacheDir)
                try {
                    resources.openRawResource(resource).use { input ->
                        temporary.outputStream().use { output -> input.copyTo(output) }
                    }
                    check(temporary.renameTo(file) || file.isFile) { "无法准备演示视频" }
                } finally {
                    temporary.delete()
                }
            }
            file
        }
        return ParcelFileDescriptor.open(sample, ParcelFileDescriptor.MODE_READ_ONLY).use { player.load(it, options) }
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (!binding.root.hasFocus()) return false
        if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
            scheduleControlsHide(restart = true)
        }
        if (panel.isNotEmpty()) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_SETTINGS) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) closePanel()
                return true
            }
            if (panel == "menu") return playerMenu.handleKey(event)
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN &&
                binding.panelList.hasFocus()) maybeLoadMoreComments(binding.panelList.selectedPosition)
            return false
        }
        val controlsVisible = binding.bottomControls.visibility == View.VISIBLE
        val actionsFocused = controlActions().any { it.hasFocus() }
        val playFocused = binding.playIndicator.hasFocus()
        if (controlsVisible && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    if (playFocused) onFocusAboveControls() else binding.playIndicator.requestFocus()
                }
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && !actionsFocused) {
                    (lastFocusedAction?.takeIf { it.isShown } ?: controlActions().first { it.isShown }).requestFocus()
                }
            }
            return true
        }
        if (actionsFocused && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            return false
        }
        val supported = event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        if (!supported) return false
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            handleSeekKey(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> openPlayerMenu(settings = event.keyCode == KeyEvent.KEYCODE_SETTINGS)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> changeVideoFromRemote(-1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> changeVideoFromRemote(1)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                showPlaybackControls()
                togglePlayback()
            }
            else -> {
                showPlaybackControls()
                if (controlsVisible) togglePlayback()
            }
        }
        return true
    }

    fun handleTouch() {
        if (binding.bottomControls.isVisible) scheduleControlsHide(restart = true)
    }

    private fun handleSeekKey(event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (remoteSeek != null || event.repeatCount != 0) return
                showPlaybackControls()
                val duration = snapshot.durationMs?.takeIf { it > 0 }
                if (!snapshot.seekable || duration == null || snapshot.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) {
                    binding.status.text = "当前视频暂不支持快进或快退"
                    return
                }
                cancelControlsHide()
                handler.removeCallbacks(commitQueuedSeek)
                val origin = queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
                remoteSeek = RemoteSeek(event.keyCode, SystemClock.uptimeMillis(), origin, duration)
                previewSeekTarget = RemoteSeekMath.target(origin, duration, event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT, 0)
                binding.status.text = "松开确认跳转"
                renderPosition()
                handler.postDelayed(updateSeekPreview, holdDelayMs)
            }
            KeyEvent.ACTION_UP -> {
                val gesture = remoteSeek ?: return
                if (gesture.keyCode != event.keyCode) return
                handler.removeCallbacks(updateSeekPreview)
                remoteSeek = null
                if (!event.isCanceled) queuedSeekTarget = previewSeekTarget
                previewSeekTarget = null
                renderPosition()
                if (queuedSeekTarget != null) { binding.status.text = "正在跳转"; handler.postDelayed(commitQueuedSeek, 200) }
                else setControls(true)
            }
        }
    }
    private fun submitQueuedSeek() {
        if (pendingSeekTarget != null || remoteSeek != null) return
        val target = queuedSeekTarget ?: return
        queuedSeekTarget = null
        val result = player?.seekTo(target, SeekMode.ACCURATE)
        android.util.Log.i("LanternPlayback", "seek submitted: positionMs=${snapshot.positionMs} targetMs=$target accepted=${result is CommandResult.Accepted}")
        if (result is CommandResult.Accepted) {
            pendingSeekTarget = target
            pendingSeekStartedMs = SystemClock.elapsedRealtime()
            binding.status.text = "正在跳转"
        } else binding.status.text = "当前视频暂不支持快进或快退"
        renderPosition()
    }
    private fun cancelRemoteSeek() {
        handler.removeCallbacks(updateSeekPreview)
        remoteSeek = null
        previewSeekTarget = null
    }
    private fun renderPosition() {
        val duration = snapshot.durationMs
        val displayed = previewSeekTarget ?: queuedSeekTarget ?: pendingSeekTarget ?: snapshot.positionMs
        binding.progress.progress = duration?.takeIf { it > 0 }?.let { ((displayed.toDouble() / it) * 1000).toInt().coerceIn(0, 1000) } ?: 0
        binding.time.text = "${formatTime(displayed)} / ${duration?.let(::formatTime) ?: "--:--"}"
    }
    private fun clearQueuedEpisodeChange() {
        handler.removeCallbacks(playQueuedEpisode)
        queuedEpisodeIndex = null
        lastEpisodeKeyAt = -1_000L
    }

    private fun changeVideoFromRemote(delta: Int) {
        val now = SystemClock.uptimeMillis()
        val queueChange = inSeries && (queuedEpisodeIndex != null || now - lastEpisodeKeyAt < 350L)
        if (queueChange) {
            val current = queuedEpisodeIndex ?: itemIndex
            queuedEpisodeIndex = (current + delta).takeIf { it in items.indices } ?: current
            handler.removeCallbacks(playQueuedEpisode)
            handler.postDelayed(playQueuedEpisode, 300L)
        } else {
            changeVideo(delta)
        }
        lastEpisodeKeyAt = now
    }

    private fun changeVideo(delta: Int, fromEndOfStream: Boolean = false) {
        clearQueuedEpisodeChange()
        if (browsing && onBrowse != null) {
            onBrowse.invoke(delta, false)
            return
        }
        val target = itemIndex + delta
        if (target !in items.indices) {
            setControls(true)
            binding.status.text = when {
                inSeries && delta < 0 -> getString(R.string.series_first_episode)
                inSeries -> getString(R.string.series_end)
                delta < 0 -> "已经是第一个视频"
                else -> "已经是最后一个视频"
            }
            return
        }
        episodePrefetcher.preferDirection(delta)
        itemIndex = target
        playbackData.index = itemIndex
        startItem(fromEndOfStream = fromEndOfStream)
    }
    private fun setControls(visible: Boolean) {
        if (!visible && binding.bottomControls.hasFocus()) binding.root.requestFocus()
        binding.bottomControls.isVisible = visible
        onControlsVisibility(visible)
        scheduleControlsHide(restart = true)
    }

    fun dismissControls() {
        if (panel.isNotEmpty()) closePanel()
        setControls(false)
    }

    fun focusControls() = if (binding.bottomControls.isVisible) binding.playIndicator.requestFocus() else binding.root.requestFocus()

    private fun canAutoHideControls(): Boolean =
        playbackForeground && binding.bottomControls.isVisible && panel.isEmpty() && !keepControlsVisible() &&
            (snapshot.phase == PlaybackPhase.PLAYING || snapshot.phase == PlaybackPhase.PAUSED) &&
            remoteSeek == null && queuedSeekTarget == null && pendingSeekTarget == null

    private fun scheduleControlsHide(restart: Boolean = false) {
        if (restart) cancelControlsHide()
        if (hideScheduled || !canAutoHideControls()) return
        hideScheduled = true
        handler.postDelayed(hideControls, 5_000L)
    }

    private fun cancelControlsHide() {
        handler.removeCallbacks(hideControls)
        hideScheduled = false
    }
    private fun configurePlaybackTouch() {
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        val swipeDistance = maxOf(touchSlop * 3f, resources.designPoints(48f).toFloat())
        var downX = 0f
        var downY = 0f
        var tracking = false
        var canSwipe = false
        var moved = false
        binding.root.setOnClickListener {
            if (panel.isEmpty()) {
                if (binding.bottomControls.visibility == View.VISIBLE) setControls(false)
                else showPlaybackControls()
            }
        }
        binding.root.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    tracking = panel.isEmpty()
                    canSwipe = binding.bottomControls.visibility != View.VISIBLE
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    moved = moved || kotlin.math.abs(event.x - downX) > touchSlop ||
                        kotlin.math.abs(event.y - downY) > touchSlop
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
                MotionEvent.ACTION_UP -> {
                    if (tracking && panel.isEmpty()) {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = event.y - downY
                        if (canSwipe && binding.bottomControls.visibility != View.VISIBLE &&
                            kotlin.math.abs(dy) >= swipeDistance && kotlin.math.abs(dy) > dx
                        ) {
                            changeVideo(if (dy < 0) 1 else -1)
                        } else if (!moved && dx <= touchSlop && kotlin.math.abs(dy) <= touchSlop) {
                            view.performClick()
                        }
                    }
                    tracking = false
                }
            }
            true
        }
    }
    private fun showPlaybackControls() {
        if (activeItem == null && onBrowse == null) return
        setControls(true)
        binding.playIndicator.requestFocus()
    }
    private fun togglePlayback() {
        when (snapshot.phase) {
            PlaybackPhase.FAILED, PlaybackPhase.ENDED -> startItem()
            PlaybackPhase.PLAYING -> player?.pause()
            else -> player?.play()
        }
    }
    private fun openPlayerMenu(settings: Boolean) {
        val item = activeItem ?: return
        clearQueuedEpisodeChange()
        cancelRemoteSeek()
        showPanel("menu")
        val danmakuAvailable = item.video?.let(playbackData::supportsEpisodeSocial) == true
        playerMenu.show(
            playbackData.seriesDetail, item, settings, menuVideoResolution(), timerMinutes, danmakuAvailable,
            availableQualities(), menuSelectedQuality(),
        )
    }

    private fun availableQualities() = if (activeItem?.live == false) activeSources?.qualities.orEmpty() else emptyList()

    private fun menuVideoResolution() = if (videoResolution() > 0) playingQuality ?: videoResolution() else 0

    private fun menuSelectedQuality() = playingQuality.takeIf { requestedQuality != null }

    private fun selectQuality(quality: Int?) {
        val sources = activeSources ?: return
        if (!playbackForeground || availableQualities().size < 2 ||
            quality != null && quality !in sources.qualities
        ) return
        val previous = requestedQuality
        if (quality == previous && (quality == null || quality == playingQuality)) return
        requestedQuality = quality
        closePanel()
        if (quality != null && quality == playingQuality) return
        suspendedPosition = snapshot.positionMs.takeIf { it > 0 } ?: restoreMs
        suspendedPaused = snapshot.phase == PlaybackPhase.PAUSED
        startItem(sourceOverride = sources)
    }

    private fun selectEpisode(episode: SeriesEpisode) {
        if (browsing && onSelectEpisode != null) {
            closePanel()
            onSelectEpisode.invoke(episode)
            return
        }
        val target = items.indexOfFirst { it.id == episode.video.id }
        if (target < 0) return
        closePanel()
        if (target != itemIndex) changeVideo(target - itemIndex)
    }

    private fun setPlaybackSpeed(target: Float, onConfirmed: () -> Unit) {
        val currentPlayer = player
        val generation = currentPlayer?.state?.value?.generation
        if (currentPlayer == null || currentPlayer.setSpeed(target.toDouble()) is CommandResult.Rejected) {
            Toast.makeText(activity, R.string.player_menu_speed_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        speedChangeJob?.cancel()
        speedChangeJob = lifecycleScope.launch {
            val confirmed = kotlinx.coroutines.withTimeoutOrNull(4_000) {
                currentPlayer.state.first { it.generation == generation && kotlin.math.abs(it.speed - target) < 0.01 }
            }
            if (player !== currentPlayer || currentPlayer.state.value.generation != generation) return@launch
            if (confirmed != null) {
                playbackPreferences.speed = target
                onConfirmed()
            } else {
                Toast.makeText(activity, R.string.player_menu_speed_unconfirmed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setStopTimer(minutes: Int) {
        handler.removeCallbacks(stopOnTimer)
        timerMinutes = minutes
        timerEndsAt = 0L
        if (minutes > 0) {
            val duration = minutes * 60_000L
            timerEndsAt = SystemClock.elapsedRealtime() + duration
            handler.postDelayed(stopOnTimer, duration)
        }
    }

    private fun restartEpisode() {
        val currentPlayer = player
        if (currentPlayer == null || currentPlayer.seekTo(0, SeekMode.ACCURATE) is CommandResult.Rejected) {
            Toast.makeText(activity, R.string.player_menu_restart_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        handler.removeCallbacks(commitQueuedSeek)
        queuedSeekTarget = null
        pendingSeekTarget = 0
        pendingSeekStartedMs = SystemClock.elapsedRealtime()
        clearDanmaku()
        lastDanmakuPosition = -1
        currentPlayer.play()
        closePanel()
    }

    private fun videoResolution(): Int {
        val media = snapshot.mediaInfo ?: return 0
        return minOf(media.videoWidth ?: 0, media.videoHeight ?: 0)
    }

    private fun setDanmaku(enabled: Boolean) {
        danmakuEnabled = enabled
        playbackPreferences.danmakuEnabled = enabled
        binding.actionDanmakuLabel.text = if (enabled) "弹幕：开" else "弹幕：关"
        if (enabled) {
            activeItem?.let(::loadDanmaku)
        } else {
            danmakuJob?.cancel()
            danmakuMessages = emptyList()
            clearDanmaku()
        }
    }

    private fun applyDanmakuAppearance() {
        val textSize = listOf(16f, 18f, 20f)[playbackPreferences.danmakuSize]
        val opacity = listOf(0.4f, 0.7f, 1f)[playbackPreferences.danmakuOpacity]
        danmakuRows.forEachIndexed { index, row ->
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize)
            row.alpha = opacity
            if (index >= playbackPreferences.danmakuRows) clearDanmakuRow(row)
        }
    }

    private fun clearDanmaku() {
        danmakuRows.forEach(::clearDanmakuRow)
    }

    private fun clearDanmakuRow(row: TextView) {
        row.animate().withEndAction(null).cancel()
        row.visibility = View.GONE
    }

    private fun showPanel(name: String) {
        if (panel.isEmpty()) {
            panelReturnFocus = activity.currentFocus
            controlsBeforeMenu = binding.bottomControls.isVisible
        }
        if (panel == "comments" && name != panel) clearCommentsPanel()
        panel = name
        cancelControlsHide()
        if (name == "menu") {
            setControls(false)
            binding.panel.isVisible = false
        } else {
            playerMenu.hide()
            binding.panel.isVisible = true
            binding.panelList.isVisible = true
        }
    }

    private fun focusPanelRow(position: Int) {
        val adapter = binding.panelList.adapter
        binding.panelList.setSelectedPosition(position, ViewHolderTask { holder ->
            if (panel.isNotEmpty() && binding.panelList.adapter === adapter) holder.itemView.requestFocus()
        })
    }

    private fun closePanel() {
        val wasComments = panel == "comments"
        val wasMenu = panel == "menu"
        panel = ""
        if (wasComments) clearCommentsPanel()
        binding.panel.isVisible = false
        playerMenu.hide()
        setControls(!wasMenu || controlsBeforeMenu)
        if (panelReturnFocus?.takeIf { it.isShown }?.requestFocus() != true) binding.root.requestFocus()
        panelReturnFocus = null
    }

    private fun clearCommentsPanel() {
        playbackData.closeComments()
        commentAdapter.submitList(null)
        binding.commentLoading.isVisible = false
        binding.commentEmpty.isVisible = false
        binding.commentRetry.isVisible = false
    }

    private fun maybeLoadMoreComments(position: Int) {
        if (panel != "comments" || position < 0) return
        val state = playbackData.comments.value
        if (!state.failed && state.items.isNotEmpty() && position >= state.items.lastIndex - 3) {
            playbackData.loadComments()
        }
    }

    private fun renderComments(state: PlaybackCommentsState) {
        if (panel != "comments" || state.videoId != activeItem?.video?.id) return
        val hasItems = state.items.isNotEmpty()
        val total = state.total.takeIf { it > 0 } ?: activeItem?.video?.commentCount ?: 0L
        binding.panelTitle.text = if (total > 0) getString(R.string.player_comments_count, total) else getString(R.string.player_comments)
        val focusFirst = hasItems && (commentAdapter.currentList.isEmpty() || binding.commentRetry.hasFocus())
        if (!state.failed && binding.commentRetry.hasFocus()) binding.panel.requestFocus()
        binding.panelList.isVisible = hasItems
        binding.commentLoading.updateLayoutParams<FrameLayout.LayoutParams> {
            gravity = if (hasItems) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        }
        binding.commentLoading.isVisible = state.loading
        binding.commentEmpty.isVisible = !hasItems && !state.loading && !state.failed
        binding.commentRetry.isVisible = state.failed
        if (state.failed && !hasItems) binding.commentRetry.requestFocus()
        commentAdapter.submitList(state.items) {
            if (panel == "comments" && focusFirst && binding.panelList.adapter === commentAdapter) focusPanelRow(0)
        }
    }
    private fun handleAction(index: Int, item: CardItem) {
        val video = item.video ?: return
        when (index) {
            0 -> {
                showPanel("comments")
                binding.panelList.adapter = commentAdapter
                binding.panel.requestFocus()
                playbackData.openComments(video.id)
                renderComments(playbackData.comments.value)
            }
            1 -> {
                if (video.authorSecUid.isBlank()) { android.widget.Toast.makeText(activity, "作者信息不可用", android.widget.Toast.LENGTH_SHORT).show(); return }
                closePanel()
                activity.startActivity(Intent(activity, AuthorActivity::class.java).putExtra("author_sec_uid", video.authorSecUid))
            }
            8 -> setDanmaku(!danmakuEnabled)
        }
    }
    private fun loadDanmaku(item: CardItem) {
        val video = item.video ?: return
        if (!playbackData.supportsEpisodeSocial(video)) return
        danmakuJob?.cancel()
        danmakuJob = lifecycleScope.launch {
            try {
                val messages = playbackData.danmaku(video.id, video.durationMs)
                if (activeItem?.id == item.id && danmakuEnabled) {
                    danmakuMessages = messages; lastDanmakuPosition = snapshot.positionMs - 1
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (activeItem?.id == item.id) {
                    setDanmaku(false)
                    android.widget.Toast.makeText(activity, "弹幕加载失败", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    private fun updateDanmaku(position: Long) {
        if (!danmakuEnabled || danmakuMessages.isEmpty()) return
        val previous = lastDanmakuPosition
        lastDanmakuPosition = position
        if (previous < 0 || position < previous || position - previous > 3000) return
        val availableRows = danmakuRows.take(playbackPreferences.danmakuRows).filter { !it.isVisible }
        val messages = danmakuMessages.asSequence().filter { it.offsetMs in (previous + 1)..position }
        val duration = listOf(14_000L, 11_000L, 8_000L)[playbackPreferences.danmakuSpeed]
        val generation = playbackGeneration
        availableRows.asSequence().zip(messages).forEach { (row, message) ->
            row.text = message.text
            row.translationX = binding.danmaku.width.toFloat()
            row.isVisible = true
            row.doOnLayout {
                if (row.isVisible && generation == playbackGeneration) {
                    row.animate().translationX(-row.width.toFloat()).setDuration(duration)
                        .withEndAction { row.isVisible = false }.start()
                }
            }
        }
    }
    private fun saveProgress(completed: Boolean = snapshot.phase == PlaybackPhase.ENDED) {
        val video = activeItem?.video ?: return
        if ((snapshot.mediaInfo?.videoStreamCount ?: 0) == 0) return
        val duration = snapshot.durationMs ?: video.durationMs
        val position = if (completed) duration else snapshot.positionMs
        if (duration <= 0 || position <= 0) return
        lifecycleScope.launch { playbackData.saveProgress(video, position, duration) }
    }
    private fun placePicture() {
        val ratio = snapshot.mediaInfo?.displayAspectRatio?.toFloat()?.takeIf { it.isFinite() && it > 0 } ?: return
        val w = binding.videoFrame.width; val h = binding.videoFrame.height
        if (w <= 0 || h <= 0) return
        val width: Int; val height: Int
        if (w.toFloat() / h > ratio) { height = h; width = (h * ratio).toInt() } else { width = w; height = (w / ratio).toInt() }
        val fillX = w.toFloat() / width.coerceAtLeast(1)
        val fillY = h.toFloat() / height.coerceAtLeast(1)
        val crop = maxOf(fillX, fillY)
        val mode = playbackPreferences.pictureMode
        val scaleX = when (mode) {
            PictureMode.FIT -> 1f
            PictureMode.CROP -> crop
            PictureMode.STRETCH -> fillX
        }
        val scaleY = when (mode) {
            PictureMode.FIT -> 1f
            PictureMode.CROP -> crop
            PictureMode.STRETCH -> fillY
        }
        pipeline.layoutVideo(width, height, scaleX, scaleY)
    }
    private fun onActiveOutputLost() {
        saveProgress()
        episodePrefetcher.cancel()
        releaseSession()
        if (playbackForeground && needsStart) startItem()
    }
    private fun updateKeepScreenOn() {
        val keep = playbackForeground && snapshot.phase in setOf(PlaybackPhase.PREPARING, PlaybackPhase.PLAYING, PlaybackPhase.BUFFERING)
        if (keep) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    fun start() {
        playbackForeground = true
        if (needsStart) startItem()
        updateKeepScreenOn()
        scheduleControlsHide()
    }

    fun stop() {
        playbackForeground = false
        cancelSeriesContinuation()
        clearQueuedEpisodeChange()
        handler.removeCallbacks(hidePlaybackNotice)
        hidePlaybackNotice.run()
        episodePrefetcher.stop()
        updateKeepScreenOn()
        saveProgress()
        cancelControlsHide()
        handler.removeCallbacks(commitQueuedSeek)
        cancelRemoteSeek()
        queuedSeekTarget = null
        player?.pause()
    }

    fun stopAndReleaseSession() {
        stop()
        releaseSession()
    }

    fun release() {
        stopAndReleaseSession()
        speedChangeJob?.cancel()
        pipeline.close()
        handler.removeCallbacksAndMessages(null)
    }
}

private class CommentAdapter : ListAdapter<ShortComment, CommentAdapter.Holder>(object : DiffUtil.ItemCallback<ShortComment>() {
    override fun areItemsTheSame(oldItem: ShortComment, newItem: ShortComment) = oldItem.id == newItem.id
    override fun areContentsTheSame(oldItem: ShortComment, newItem: ShortComment) = oldItem == newItem
}) {
    class Holder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false))
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val comment = getItem(position)
        with(holder.binding) {
            author.text = comment.nickname
            content.text = comment.text
            likes.text = root.context.getString(R.string.player_comment_likes, comment.likeCount)
            avatarInitial.text = comment.nickname.take(1)
            CardImageLoader.loadAvatar(avatar, comment.avatarUrl)
        }
    }

    override fun onViewRecycled(holder: Holder) {
        CardImageLoader.clear(holder.binding.avatar)
        super.onViewRecycled(holder)
    }
}

private fun formatTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}
