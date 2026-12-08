package com.earthpanda.hongguotv

import android.graphics.SurfaceTexture
import android.media.MediaCodecList
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Manages fixed TextureView outputs and one optional paused pipeline. Main thread only. */
internal class DualPlaybackPipeline(
    private val frame: FrameLayout,
    primaryView: TextureView,
    private val scope: CoroutineScope,
    private val onActiveOutputLost: () -> Unit,
    private val onActiveFrame: () -> Unit = {},
    private val config: Config = Config(),
) {
    data class Config(
        val enabled: Boolean = BuildConfig.DUAL_PIPELINE_ENABLED ||
            BuildConfig.DUAL_PIPELINE_DEFAULT_ON_A3 && Build.MODEL.equals("DBBOX-A3", ignoreCase = true),
        val prepareTimeoutMs: Long = BuildConfig.DUAL_PIPELINE_PREPARE_MS.toLong(),
        val readyLifetimeMs: Long = BuildConfig.DUAL_PIPELINE_HOLD_MS.toLong(),
        val bufferTargetMs: Int = BuildConfig.DUAL_PIPELINE_BUFFER_MS,
    )

    private companion object {
        val releaseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val retiring = mutableMapOf<AndroidPlayer, CompletableDeferred<Unit>>()
        var additionalPlayerInUse = false
    }

    private inner class Output(val view: TextureView) : TextureView.SurfaceTextureListener {
        val surface = MutableStateFlow<Surface?>(null)
        var player: AndroidPlayer? = null
        var switchedAtMs: Long? = null
        private var lastFrameTimestampNs = 0L
        private var firstFrameAtMs: Long? = null

        fun trackSwitch() {
            switchedAtMs = SystemClock.elapsedRealtime()
            lastFrameTimestampNs = view.surfaceTexture?.timestamp ?: 0L
            firstFrameAtMs = null
        }

        init {
            view.surfaceTextureListener = this
            if (view.isAvailable) view.surfaceTexture?.let { surface.value = Surface(it) }
        }

        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            surface.value = Surface(texture)
        }

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            val destroyed = surface.value
            surface.value = null
            val owner = player
            if (standby?.output === this) discard()
            if (this === active && owner != null && owner !in retiring) onActiveOutputLost()
            if (owner == null) {
                destroyed?.release()
                return true
            }

            val released = retire(owner)
            releaseScope.launch {
                released.join()
                destroyed?.release()
                texture.release()
            }
            return false
        }

        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
            if (this !== active) return
            val switchedAt = switchedAtMs
            if (switchedAt != null && texture.timestamp != lastFrameTimestampNs) {
                lastFrameTimestampNs = texture.timestamp
                val now = SystemClock.elapsedRealtime()
                val firstFrameAt = firstFrameAtMs
                if (firstFrameAt == null) {
                    firstFrameAtMs = now
                    Log.i("DualPlayback", "first texture update after switch elapsedMs=${now - switchedAt}")
                } else {
                    switchedAtMs = null
                    Log.i("DualPlayback", "second texture update after switch intervalMs=${now - firstFrameAt}")
                }
            }
            onActiveFrame()
        }
    }

    private data class Standby(
        val candidate: PlaybackWarmup,
        val player: AndroidPlayer,
        val output: Output,
        var ready: Boolean = false,
    )

    private val primary = Output(primaryView)
    private var secondary: Output? = null
    private var active = primary
    private var standby: Standby? = null
    private var expiry: Job? = null
    private var disabled = false
    private var checkedDecoder: String? = null
    private var decoderSupported = false

    private val outputs get() = listOfNotNull(primary, secondary)
    val canPrepare get() = config.enabled && !disabled && !additionalPlayerInUse &&
        standby == null && primary.view.isHardwareAccelerated
    val prepareWindowMs get() = minOf(config.prepareTimeoutMs, config.readyLifetimeMs)

    suspend fun awaitActiveOutput(): Boolean = withTimeoutOrNull(4_000) {
        while (retiring.isNotEmpty()) retiring.values.first().await()
        active.surface.filterNotNull().first().isValid
    } == true

    fun bind(player: AndroidPlayer): Boolean = bind(active, player)

    private fun bind(output: Output, player: AndroidPlayer): Boolean {
        val target = output.surface.value?.takeIf { it.isValid } ?: return false
        if (player.setSurface(target) is CommandResult.Rejected) return false
        output.player = player
        return true
    }

    fun retire(player: AndroidPlayer): Job = retire(player, releasesAdditionalSlot = false)

    private fun retire(player: AndroidPlayer, releasesAdditionalSlot: Boolean): Job {
        retiring[player]?.let { return it }
        val output = outputs.firstOrNull { it.player === player }
        val done = CompletableDeferred<Unit>()
        retiring[player] = done
        player.close()
        releaseScope.launch {
            player.awaitReleased()
            if (output?.player === player) output.player = null
            retiring.remove(player)
            if (releasesAdditionalSlot) additionalPlayerInUse = false
            Log.i("DualPlayback", "player released additionalSlot=$releasesAdditionalSlot")
            done.complete(Unit)
        }
        return done
    }

    suspend fun prepare(candidate: PlaybackWarmup, current: AndroidPlayer, speed: Double): Boolean {
        if (!canPrepare) return false
        val decoder = current.state.value.takeIf { it.phase == PlaybackPhase.PLAYING }
            ?.let(::hardwareVideoDecoder) ?: return false
        if (!supportsConcurrentDecoder(decoder)) return false
        val spare = if (active === primary) secondary ?: addSecondaryOutput() else primary
        val prepared = withTimeoutOrNull(config.prepareTimeoutMs) {
            spare.surface.filterNotNull().first()
            if (additionalPlayerInUse || spare.player != null ||
                active.player !== current || current.state.value.phase != PlaybackPhase.PLAYING
            ) return@withTimeoutOrNull false

            val player = try {
                AndroidPlayer.create(frame.context.applicationContext)
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                Log.w("DualPlayback", "standby player creation failed", error)
                return@withTimeoutOrNull false
            }
            additionalPlayerInUse = true
            val next = Standby(candidate, player, spare)
            standby = next
            try {
                if (!bind(spare, player) ||
                    player.loadNetwork(
                        candidate.bridge.url, PlaybackOptions(playWhenReady = false), config.bufferTargetMs,
                        useSystemClock = Build.MODEL.equals("DBBOX-A3", ignoreCase = true),
                    ) is CommandResult.Rejected
                ) return@withTimeoutOrNull false

                fun PlaybackSnapshot.canStart() = phase == PlaybackPhase.PAUSED &&
                    bufferedPercent == 100 && (mediaInfo?.videoStreamCount ?: 0) > 0 &&
                    hardwareVideoDecoder(this) != null

                val state = player.state.first {
                    it.phase == PlaybackPhase.FAILED || it.phase == PlaybackPhase.RELEASING ||
                        it.canStart()
                }
                if (!state.canStart() || hardwareVideoDecoder(state) != decoder) return@withTimeoutOrNull false
                if (state.speed != speed) {
                    if (player.setSpeed(speed) is CommandResult.Rejected) return@withTimeoutOrNull false
                    player.state.first {
                        it.phase == PlaybackPhase.FAILED || it.phase == PlaybackPhase.RELEASING ||
                            it.canStart() && it.speed == speed
                    }
                }
                next.ready = standby === next && player.state.value.let { it.canStart() && it.speed == speed }
                if (next.ready) {
                    expiry = scope.launch {
                        delay(config.readyLifetimeMs)
                        if (standby === next) discard()
                    }
                }
                next.ready
            } finally {
                if (!next.ready && standby === next) discard()
            }
        }
        if (prepared == false) disable()
        Log.i("DualPlayback", "standby ready=${prepared == true} speed=$speed")
        return prepared == true
    }

    fun canPromote(candidate: PlaybackWarmup?, current: AndroidPlayer?, speed: Double): Boolean {
        val next = standby ?: return false
        val state = next.player.state.value
        return candidate === next.candidate && current != null && current === active.player && next.ready &&
            next.output.surface.value?.isValid == true && state.phase == PlaybackPhase.PAUSED &&
            state.bufferedPercent == 100 && state.speed == speed
    }

    fun promote(candidate: PlaybackWarmup?, current: AndroidPlayer?, speed: Double): AndroidPlayer? {
        val next = standby ?: return null
        if (current == null || !canPromote(candidate, current, speed)) {
            discard()
            return null
        }

        if ((current.state.value.phase != PlaybackPhase.ENDED && current.pause() is CommandResult.Rejected) ||
            next.player.play() is CommandResult.Rejected
        ) {
            disable()
            return null
        }

        expiry?.cancel()
        expiry = null
        standby = null
        active.switchedAtMs = null
        active.view.alpha = 0f
        active = next.output
        active.trackSwitch()
        active.view.alpha = 1f
        retire(current, releasesAdditionalSlot = true)
        Log.i("DualPlayback", "standby promoted speed=$speed")
        return next.player
    }

    fun discard() {
        expiry?.cancel()
        expiry = null
        val old = standby ?: return
        standby = null
        retire(old.player, releasesAdditionalSlot = true)
    }

    fun disable() {
        disabled = true
        discard()
        val spare = if (active === primary) secondary else primary
        if (spare != null) frame.removeView(spare.view)
    }

    fun close() {
        discard()
        for (output in outputs) {
            output.player?.let(::retire)
            frame.removeView(output.view)
        }
    }

    fun layoutVideo(width: Int, height: Int, scaleX: Float, scaleY: Float) {
        for (output in outputs) {
            val view = output.view
            val layout = view.layoutParams
            if (layout.width != width || layout.height != height) {
                layout.width = width
                layout.height = height
                view.layoutParams = layout
            }
            view.scaleX = scaleX
            view.scaleY = scaleY
        }
    }

    private fun addSecondaryOutput(): Output {
        val view = TextureView(frame.context).apply {
            alpha = 0f
            importantForAccessibility = TextureView.IMPORTANT_FOR_ACCESSIBILITY_NO
            scaleX = primary.view.scaleX
            scaleY = primary.view.scaleY
        }
        return Output(view).also {
            secondary = it
            frame.addView(view, FrameLayout.LayoutParams(primary.view.layoutParams as FrameLayout.LayoutParams))
        }
    }

    private fun hardwareVideoDecoder(snapshot: PlaybackSnapshot): String? =
        snapshot.decoders.firstOrNull { it.hardware && it.video }?.factory?.normalizedCodecName()

    private fun supportsConcurrentDecoder(decoder: String): Boolean {
        if (checkedDecoder == decoder) return decoderSupported
        checkedDecoder = decoder
        decoderSupported = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                !codec.isEncoder && decoder.endsWith(codec.name.normalizedCodecName()) &&
                    codec.supportedTypes.any { type ->
                        type.startsWith("video/") && codec.getCapabilitiesForType(type).maxSupportedInstances >= 2
                    }
            }
        }.getOrDefault(false)
        Log.i("DualPlayback", "concurrent decoder=$decoder supported=$decoderSupported")
        return decoderSupported
    }

    private fun String.normalizedCodecName() = lowercase().filter(Char::isLetterOrDigit)
}
