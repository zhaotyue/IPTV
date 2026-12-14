package com.example.slimapp.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.PlayerView
import com.example.slimapp.data.ChannelItem
import com.example.slimapp.data.LiveRepository
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class LivePlayerManager(
    private val context: Context,
    private val playerView: PlayerView,
    private val userAgentProvider: () -> String,
    private val decodeModeProvider: () -> Int,
    private val listener: Listener
) {

    interface Listener {
        fun onPlayingStarted(channel: ChannelItem, lineIndex: Int)
        fun onBuffering(channel: ChannelItem, lineIndex: Int)
        fun onLineSwitched(channel: ChannelItem, newLineIndex: Int, reason: String)
        fun onAllLinesFailed(channel: ChannelItem)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val bandwidthMeter = DefaultBandwidthMeter.Builder(context).build()

    private var player: ExoPlayer? = null
    private var currentDecodeMode: Int? = null
    private var activeChannel: ChannelItem? = null
    private var activeLineIndex: Int = 0
    private var failedLineCount: Int = 0
    private var hasReportedPlaying: Boolean = false

    private val lineTimeoutRunnable = Runnable {
        handleLineFailure("连接或缓冲超时")
    }

    fun play(channel: ChannelItem, lineIndex: Int) {
        if (channel.urls.isEmpty()) {
            listener.onAllLinesFailed(channel)
            return
        }
        activeChannel = channel
        activeLineIndex = lineIndex.coerceIn(0, channel.urls.lastIndex)
        failedLineCount = 0
        hasReportedPlaying = false
        startCurrentLine()
    }

    fun recreateForDecodeModeChange() {
        val ch = activeChannel ?: return
        val line = activeLineIndex
        releasePlayerInstance()
        play(ch, line)
    }

    fun stopAndRelease() {
        mainHandler.removeCallbacks(lineTimeoutRunnable)
        activeChannel = null
        hasReportedPlaying = false
        releasePlayerInstance()
    }

    fun getFormattedSpeed(): String {
        val bps = bandwidthMeter.bitrateEstimate
        if (bps <= 0L) return "0 KB/s"
        val bytesPerSec = bps / 8.0
        return if (bytesPerSec >= 1024.0 * 1024.0) {
            String.format("%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
        } else {
            String.format("%.0f KB/s", bytesPerSec / 1024.0)
        }
    }

    private fun startCurrentLine() {
        val channel = activeChannel ?: return
        val url = channel.urls.getOrNull(activeLineIndex) ?: return

        mainHandler.removeCallbacks(lineTimeoutRunnable)
        val exo = ensurePlayer()
        hasReportedPlaying = false

        val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(userAgentProvider())
        val mediaSourceFactory = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(dataSourceFactory)

        exo.setMediaSource(mediaSourceFactory.createMediaSource(MediaItem.fromUri(Uri.parse(url))))
        exo.prepare()
        exo.playWhenReady = true
        listener.onBuffering(channel, activeLineIndex)
        mainHandler.postDelayed(lineTimeoutRunnable, 12_000L)
    }

    private fun ensurePlayer(): ExoPlayer {
        val targetMode = decodeModeProvider()
        val existing = player
        if (existing != null && currentDecodeMode == targetMode) {
            playerView.player = existing
            return existing
        }

        releasePlayerInstance()

        val renderersFactory = DefaultRenderersFactory(context).apply {
            setEnableDecoderFallback(true)
            if (targetMode == LiveRepository.DECODE_PREFER_SW) {
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            } else {
                setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_500, 15_000, 1_000, 2_000)
            .build()

        val created = ExoPlayer.Builder(context, renderersFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .build()

        created.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val ch = activeChannel ?: return
                when (playbackState) {
                    Player.STATE_READY -> {
                        mainHandler.removeCallbacks(lineTimeoutRunnable)
                        if (created.playWhenReady && !hasReportedPlaying) {
                            hasReportedPlaying = true
                            listener.onPlayingStarted(ch, activeLineIndex)
                        }
                    }
                    Player.STATE_BUFFERING -> {
                        if (!hasReportedPlaying) {
                            listener.onBuffering(ch, activeLineIndex)
                        }
                    }
                    Player.STATE_ENDED -> {
                        handleLineFailure("播放流已结束")
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handleLineFailure(error.errorCodeName)
            }
        })

        playerView.player = created
        player = created
        currentDecodeMode = targetMode
        return created
    }

    private fun handleLineFailure(reason: String) {
        mainHandler.removeCallbacks(lineTimeoutRunnable)
        val channel = activeChannel ?: return
        failedLineCount += 1
        if (failedLineCount >= channel.urls.size) {
            player?.stop()
            listener.onAllLinesFailed(channel)
            return
        }
        activeLineIndex = (activeLineIndex + 1) % channel.urls.size
        listener.onLineSwitched(channel, activeLineIndex, reason)
        startCurrentLine()
    }

    private fun releasePlayerInstance() {
        mainHandler.removeCallbacks(lineTimeoutRunnable)
        player?.let {
            it.stop()
            it.release()
        }
        player = null
        currentDecodeMode = null
        playerView.player = null
    }
}
