package com.example.slimapp.player

import android.content.Context
import android.net.TrafficStats
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.example.slimapp.data.ChannelItem
import com.example.slimapp.net.HttpClientFactory
import java.util.Locale

@OptIn(UnstableApi::class)
class LivePlayerManager(
    private val context: Context,
    private val playerView: PlayerView,
    private val userAgentProvider: () -> String,
    private val listener: Listener
) {

    interface Listener {
        fun onPlayingStarted(channel: ChannelItem, lineIndex: Int)
        fun onBuffering(channel: ChannelItem, lineIndex: Int)
        fun onLineSwitched(channel: ChannelItem, newLineIndex: Int, reason: String)
        fun onAllLinesFailed(channel: ChannelItem)
    }

    private var player: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())

    private var activeChannel: ChannelItem? = null
    private var activeLineIndex: Int = 0
    private var triedCountInRound: Int = 0

    private var lastRxBytes: Long = 0L
    private var lastRxTimeMs: Long = 0L

    private val stallTimeoutRunnable = Runnable {
        switchToNextLineOrFail("连接或缓冲超时（4秒无响应）")
    }

    fun play(channel: ChannelItem, startLineIndex: Int = 0) {
        if (channel.urls.isEmpty()) {
            listener.onAllLinesFailed(channel)
            return
        }
        activeChannel = channel
        activeLineIndex = startLineIndex.coerceIn(0, channel.urls.lastIndex)
        triedCountInRound = 0
        startCurrentLine()
    }

    private fun startCurrentLine() {
        val ch = activeChannel ?: return
        val url = ch.urls.getOrNull(activeLineIndex) ?: return

        ensurePlayer()
        listener.onBuffering(ch, activeLineIndex)
        scheduleStallWatchdog()

        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun ensurePlayer() {
        if (player != null) return

        val okHttpClient = HttpClientFactory.createClient(userAgentProvider)
        val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500, 10000, 1000, 1500)
            .build()

        val exo = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val ch = activeChannel ?: return
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        listener.onBuffering(ch, activeLineIndex)
                        scheduleStallWatchdog()
                    }
                    Player.STATE_READY -> {
                        if (exo.playWhenReady) {
                            cancelStallWatchdog()
                            triedCountInRound = 0
                            listener.onPlayingStarted(ch, activeLineIndex)
                        }
                    }
                    Player.STATE_ENDED -> {
                        switchToNextLineOrFail("直播流已结束")
                    }
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                switchToNextLineOrFail(error.errorCodeName)
            }
        })

        player = exo
        playerView.player = exo
    }

    private fun switchToNextLineOrFail(reason: String) {
        cancelStallWatchdog()
        val ch = activeChannel ?: return
        triedCountInRound++
        if (triedCountInRound >= ch.urls.size) {
            player?.stop()
            listener.onAllLinesFailed(ch)
            return
        }
        activeLineIndex = (activeLineIndex + 1) % ch.urls.size
        listener.onLineSwitched(ch, activeLineIndex, reason)
        startCurrentLine()
    }

    private fun scheduleStallWatchdog() {
        handler.removeCallbacks(stallTimeoutRunnable)
        handler.postDelayed(stallTimeoutRunnable, 4000L)
    }

    private fun cancelStallWatchdog() {
        handler.removeCallbacks(stallTimeoutRunnable)
    }

    fun stopAndRelease() {
        cancelStallWatchdog()
        playerView.player = null
        player?.release()
        player = null
    }

    fun getFormattedSpeed(): String {
        val uid = Process.myUid()
        val nowBytes = TrafficStats.getUidRxBytes(uid)
        val nowMs = SystemClock.elapsedRealtime()
        if (nowBytes == TrafficStats.UNSUPPORTED.toLong() || lastRxTimeMs == 0L || nowMs <= lastRxTimeMs) {
            lastRxBytes = nowBytes
            lastRxTimeMs = nowMs
            return "0 KB/s"
        }
        val deltaBytes = (nowBytes - lastRxBytes).coerceAtLeast(0L)
        val deltaSec = (nowMs - lastRxTimeMs) / 1000.0
        lastRxBytes = nowBytes
        lastRxTimeMs = nowMs
        val bytesPerSec = deltaBytes / deltaSec
        return if (bytesPerSec >= 1024 * 1024) {
            String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        }
    }
}
