package com.example.slimapp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.slimapp.data.ChannelItem
import com.example.slimapp.data.LiveRepository
import com.example.slimapp.data.SourceParser
import com.example.slimapp.net.NetworkUtils
import com.example.slimapp.player.LivePlayerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_PICK_LOCAL_SOURCE = 10086

        // 0: 原始比例, 1: 16:9, 2: 4:3, 3: 21:9, 4: 铺满屏幕
        const val RATIO_ORIGINAL = 0
        const val RATIO_16_9 = 1
        const val RATIO_4_3 = 2
        const val RATIO_21_9 = 3
        const val RATIO_FILL = 4
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var repository: LiveRepository
    private lateinit var playerManager: LivePlayerManager

    private lateinit var rootContainer: FrameLayout
    private lateinit var playerFrame: AspectRatioFrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var drawerOverlay: LinearLayout
    private lateinit var groupListView: ListView
    private lateinit var channelListView: ListView
    private lateinit var infoBanner: LinearLayout
    private lateinit var tvChannelTitle: TextView
    private lateinit var tvStreamMeta: TextView
    private lateinit var tvClockAndSpeed: TextView
    private lateinit var tvCenterHint: TextView
    private lateinit var tvGestureHint: TextView

    private var groups: List<String> = emptyList()
    private var selectedGroupIndex: Int = 0
    private var displayedChannels: List<ChannelItem> = emptyList()
    private var currentChannel: ChannelItem? = null
    private var currentLineIndex: Int = 0

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter

    private var lastBackPressTime: Long = 0L
    private var isStarted: Boolean = false
    private var isNetworkAvailable: Boolean = true
    private var pendingReconnectOnNetwork: Boolean = false
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null
    private var activeDialog: AlertDialog? = null

    private val digitBuffer = StringBuilder()

    private val hideInfoRunnable = Runnable {
        infoBanner.visibility = View.GONE
    }

    private val hideCenterHintRunnable = Runnable {
        tvCenterHint.visibility = View.GONE
    }

    private val hideGestureHintRunnable = Runnable {
        tvGestureHint.visibility = View.GONE
    }

    private val commitDigitChannelRunnable = Runnable {
        commitDigitChannelSelection()
    }

    private val statusTickerRunnable = object : Runnable {
        override fun run() {
            if (infoBanner.visibility == View.VISIBLE) {
                updateClockAndSpeedText()
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = LiveRepository(applicationContext)
        buildUi()
        initPlayer()
        registerNetworkMonitor()
        loadInitialChannels()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIncomingIntent(it) }
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        enterImmersiveFullscreen()
        val ch = currentChannel
        if (ch != null && isNetworkAvailable) {
            playChannel(ch, currentLineIndex, showOverlay = false)
        } else if (ch != null) {
            pendingReconnectOnNetwork = true
            showCenterHint("等待网络连接恢复...", autoHide = false)
        }
    }

    override fun onStop() {
        super.onStop()
        isStarted = false
        setKeepScreenOn(false)
        mainHandler.removeCallbacks(statusTickerRunnable)
        playerManager.stopAndRelease()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkMonitor()
        playerManager.stopAndRelease()
        activeDialog?.dismiss()
        uiScope.cancel()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveFullscreen()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_LOCAL_SOURCE && resultCode == RESULT_OK) {
            val pickedUri: Uri = data?.data ?: return
            importFromLocalUri(pickedUri)
        }
    }

    private fun buildUi() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        playerFrame = AspectRatioFrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setShutterBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        playerFrame.addView(playerView)
        rootContainer.addView(playerFrame)

        applyAspectRatio(getSavedAspectRatio(), showToast = false)
        setupTouchGestures()

        tvCenterHint = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        rootContainer.addView(tvCenterHint)

        tvGestureHint = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(18), dp(10), dp(18), dp(10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(36)
            }
        }
        rootContainer.addView(tvGestureHint)

        infoBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC10141C.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(14))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = dp(28)
                bottomMargin = dp(28)
            }
        }
        tvChannelTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 22f
            paint.isFakeBoldText = true
        }
        tvStreamMeta = TextView(this).apply {
            setTextColor(0xFF8CE0FF.toInt())
            textSize = 15f
            setPadding(0, dp(4), 0, 0)
        }
        tvClockAndSpeed = TextView(this).apply {
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 14f
            setPadding(0, dp(4), 0, 0)
        }
        infoBanner.addView(tvChannelTitle)
        infoBanner.addView(tvStreamMeta)
        infoBanner.addView(tvClockAndSpeed)
        rootContainer.addView(infoBanner)

        drawerOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE60B0F17.toInt())
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(460),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(0xFF151C28.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val btnPickFile = createActionButton("本地源") { openLocalSourcePicker() }
        val btnAspect = createActionButton("画面比例") { cycleAspectRatio() }
        val btnMore = createActionButton("更多") { showSettingsMenu() }

        topBar.addView(btnPickFile, LinearLayout.LayoutParams(0, dp(40), 1.1f).apply { rightMargin = dp(6) })
        topBar.addView(btnAspect, LinearLayout.LayoutParams(0, dp(40), 1.1f).apply { rightMargin = dp(6) })
        topBar.addView(btnMore, LinearLayout.LayoutParams(0, dp(40), 0.9f))
        drawerOverlay.addView(topBar)

        val columnsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        groupListView = ListView(this).apply {
            dividerHeight = 0
            setBackgroundColor(0xFF101622.toInt())
            layoutParams = LinearLayout.LayoutParams(dp(165), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        channelListView = ListView(this).apply {
            dividerHeight = 0
            setBackgroundColor(0xFF161E2E.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        groupAdapter = GroupAdapter()
        channelAdapter = ChannelAdapter()
        groupListView.adapter = groupAdapter
        channelListView.adapter = channelAdapter

        groupListView.setOnItemClickListener { _, _, position, _ ->
            selectGroup(position)
        }
        groupListView.setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectGroup(position)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        })

        channelListView.setOnItemClickListener { _, _, position, _ ->
            val item = displayedChannels.getOrNull(position) ?: return@setOnItemClickListener
            playChannel(item, 0, showOverlay = true)
            hideDrawer()
        }
        channelListView.setOnItemLongClickListener { _, _, position, _ ->
            val item = displayedChannels.getOrNull(position) ?: return@setOnItemLongClickListener true
            toggleFavoriteChannel(item)
            true
        }

        columnsContainer.addView(groupListView)
        columnsContainer.addView(channelListView)
        drawerOverlay.addView(columnsContainer)

        val footerHint = TextView(this).apply {
            text = "触屏：左亮度 / 中上下换台 / 右音量   遥控：数字选台 / OK选台 / 左右切线"
            setTextColor(0xFF99A6BA.toInt())
            textSize = 12f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(0xFF0E131D.toInt())
        }
        drawerOverlay.addView(footerHint)

        rootContainer.addView(drawerOverlay)
        setContentView(rootContainer)
    }

    private fun createActionButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = false
            setBackgroundColor(0xFF253248.toInt())
            setOnFocusChangeListener { v, hasFocus ->
                v.setBackgroundColor(if (hasFocus) 0xFF1E88E5.toInt() else 0xFF253248.toInt())
            }
            setOnClickListener { onClick() }
        }
    }

    private fun setupTouchGestures() {
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (drawerOverlay.visibility == View.VISIBLE) {
                    if (e.x > drawerOverlay.width) {
                        hideDrawer()
                    }
                } else {
                    showDrawer()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (drawerOverlay.visibility != View.VISIBLE) {
                    showSettingsMenu()
                }
            }
        })

        // 0: 未锁定手势区, 1: 左侧亮度, 2: 中间上下换台, 3: 右侧音量
        var gestureZone = 0
        var startY = 0f
        var startX = 0f
        var initialBrightness = 0.5f
        var initialVolume = 0
        var channelSwitchedInDrag = false

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        playerView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            if (drawerOverlay.visibility == View.VISIBLE) {
                return@setOnTouchListener true
            }

            val width = rootContainer.width.coerceAtLeast(1)
            val height = rootContainer.height.coerceAtLeast(1)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    gestureZone = 0
                    channelSwitchedInDrag = false
                    val lp = window.attributes
                    initialBrightness = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                    initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = startY - event.y
                    val dx = event.x - startX
                    if (gestureZone == 0 && abs(dy) > dp(24) && abs(dy) > abs(dx)) {
                        val leftBoundary = width * 0.28f
                        val rightBoundary = width * 0.72f
                        gestureZone = when {
                            startX < leftBoundary -> 1
                            startX > rightBoundary -> 3
                            else -> 2
                        }
                    }

                    when (gestureZone) {
                        1 -> {
                            val deltaRatio = dy / (height * 0.65f)
                            val newBrightness = (initialBrightness + deltaRatio).coerceIn(0.02f, 1.0f)
                            val lp = window.attributes
                            lp.screenBrightness = newBrightness
                            window.attributes = lp
                            showGestureHint("亮度：${(newBrightness * 100).toInt()}%")
                        }
                        2 -> {
                            if (!channelSwitchedInDrag && abs(dy) > dp(45)) {
                                channelSwitchedInDrag = true
                                if (dy > 0) switchChannelByOffset(1) else switchChannelByOffset(-1)
                            }
                        }
                        3 -> {
                            val deltaRatio = dy / (height * 0.65f)
                            val newVol = (initialVolume + (deltaRatio * maxVolume).toInt()).coerceIn(0, maxVolume)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
                            val pct = (newVol * 100f / maxVolume).toInt()
                            showGestureHint("音量：$pct%")
                        }
                    }
                }
            }
            true
        }
    }

    private fun getSavedAspectRatio(): Int {
        val saved = repository.getAspectRatioMode()
        return if (saved in RATIO_ORIGINAL..RATIO_FILL) saved else RATIO_ORIGINAL
    }

    private fun cycleAspectRatio() {
        val next = (getSavedAspectRatio() + 1) % 5
        repository.saveAspectRatioMode(next)
        applyAspectRatio(next, showToast = true)
    }

    private fun applyAspectRatio(mode: Int, showToast: Boolean) {
        when (mode) {
            RATIO_16_9 -> {
                playerFrame.setAspectRatio(16f / 9f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            RATIO_4_3 -> {
                playerFrame.setAspectRatio(4f / 3f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            RATIO_21_9 -> {
                playerFrame.setAspectRatio(21f / 9f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            RATIO_FILL -> {
                playerFrame.setAspectRatio(0f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            else -> {
                playerFrame.setAspectRatio(0f)
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }
        if (showToast) {
            Toast.makeText(this, "画面比例：${getAspectRatioLabel(mode)}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun getAspectRatioLabel(mode: Int = getSavedAspectRatio()): String = when (mode) {
        RATIO_16_9 -> "16:9"
        RATIO_4_3 -> "4:3"
        RATIO_21_9 -> "21:9"
        RATIO_FILL -> "铺满屏幕"
        else -> "原始比例"
    }

    private fun getDecodeModeLabel(mode: Int = repository.getDecodeMode()): String = when (mode) {
        LiveRepository.DECODE_PREFER_SW -> "优先软解"
        else -> "自动"
    }

    private fun toggleDecodeMode() {
        val next = if (repository.getDecodeMode() == LiveRepository.DECODE_PREFER_SW) {
            LiveRepository.DECODE_AUTO
        } else {
            LiveRepository.DECODE_PREFER_SW
        }
        repository.saveDecodeMode(next)
        val label = getDecodeModeLabel(next)
        Toast.makeText(this, "解码模式：$label", Toast.LENGTH_SHORT).show()
        if (currentChannel != null && isNetworkAvailable) {
            playerManager.recreateForDecodeModeChange()
        }
    }

    private fun initPlayer() {
        playerManager = LivePlayerManager(
            context = applicationContext,
            playerView = playerView,
            userAgentProvider = { repository.getUserAgent() },
            decodeModeProvider = { repository.getDecodeMode() },
            listener = object : LivePlayerManager.Listener {
                override fun onPlayingStarted(channel: ChannelItem, lineIndex: Int) {
                    currentChannel = channel
                    currentLineIndex = lineIndex
                    repository.saveLastChannelId(channel.id)
                    setKeepScreenOn(true)
                    hideCenterHint()
                    updateInfoBanner(channel, lineIndex)
                }

                override fun onBuffering(channel: ChannelItem, lineIndex: Int) {
                    showCenterHint("正在缓冲 ${channel.name}（线路 ${lineIndex + 1}/${channel.urls.size}）...", autoHide = false)
                }

                override fun onLineSwitched(channel: ChannelItem, newLineIndex: Int, reason: String) {
                    currentLineIndex = newLineIndex
                    updateInfoBanner(channel, newLineIndex)
                    showCenterHint("自动切换至线路 ${newLineIndex + 1}/${channel.urls.size}", autoHide = true)
                }

                override fun onAllLinesFailed(channel: ChannelItem) {
                    setKeepScreenOn(false)
                    showCenterHint(
                        "${channel.name} 所有线路（共${channel.urls.size}条）均无法播放\n可上下划切换频道或打开菜单选本地源",
                        autoHide = false
                    )
                }
            }
        )
    }

    private fun loadInitialChannels() {
        val channels = repository.getAllChannels()
        if (channels.isEmpty()) {
            if (!repository.isBuiltinInitialized()) {
                loadBuiltinSource(isAutoInit = true)
                return
            }
            showDrawer()
            showCenterHint("暂无直播源，请点击“本地源”导入或从设置中恢复内置源", autoHide = false)
            return
        }
        rebuildCatalog()
        val lastId = repository.getLastChannelId()
        val target = channels.firstOrNull { it.id == lastId } ?: channels.first()
        syncDrawerSelectionToChannel(target)
        playChannel(target, 0, showOverlay = true)
    }

    private fun loadBuiltinSource(isAutoInit: Boolean) {
        if (!isAutoInit) {
            showCenterHint("正在恢复内置直播源...", autoHide = false)
        }
        uiScope.launch {
            val rawText = withContext(Dispatchers.IO) {
                runCatching {
                    assets.open("default_source.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrNull()
            }
            val parsed = if (!rawText.isNullOrBlank()) {
                withContext(Dispatchers.Default) { SourceParser.parse(rawText) }
            } else {
                emptyList()
            }
            if (isDestroyed || isFinishing) return@launch

            if (parsed.isEmpty()) {
                hideCenterHint()
                if (!isAutoInit) {
                    Toast.makeText(this@MainActivity, "内置直播源为空或未配置，请选择本地源", Toast.LENGTH_LONG).show()
                }
                if (repository.getAllChannels().isEmpty()) {
                    showDrawer()
                    showCenterHint("暂无直播源，请点击“本地源”选择本地 .txt 文件", autoHide = false)
                }
                return@launch
            }

            withContext(Dispatchers.IO) {
                repository.replaceChannelsPreservingFavorites(parsed, "内置源", subscriptionUrl = null)
                repository.markBuiltinInitialized()
            }
            if (isDestroyed || isFinishing) return@launch

            rebuildCatalog()
            hideCenterHint()
            if (!isAutoInit) {
                Toast.makeText(this@MainActivity, "已恢复内置直播源：共 ${parsed.size} 个频道", Toast.LENGTH_SHORT).show()
            }

            val all = repository.getAllChannels()
            val lastId = repository.getLastChannelId()
            val target = all.firstOrNull { it.id == lastId } ?: all.firstOrNull()
            if (target != null) {
                syncDrawerSelectionToChannel(target)
                currentChannel = target
                currentLineIndex = 0
                if (isStarted) {
                    playChannel(target, 0, showOverlay = true)
                }
            }
        }
    }

    private fun rebuildCatalog() {
        groups = repository.getGroups()
        if (selectedGroupIndex >= groups.size) {
            selectedGroupIndex = 0
        }
        displayedChannels = if (groups.isNotEmpty()) {
            repository.getChannelsByGroup(groups[selectedGroupIndex])
        } else {
            emptyList()
        }
        groupAdapter.notifyDataSetChanged()
        channelAdapter.notifyDataSetChanged()
    }

    private fun selectGroup(index: Int) {
        if (index !in groups.indices) return
        selectedGroupIndex = index
        displayedChannels = repository.getChannelsByGroup(groups[index])
        groupAdapter.notifyDataSetChanged()
        channelAdapter.notifyDataSetChanged()
    }

    private fun syncDrawerSelectionToChannel(channel: ChannelItem) {
        val gIdx = groups.indexOf(channel.group).takeIf { it >= 0 } ?: 0
        selectGroup(gIdx)
        val cIdx = displayedChannels.indexOfFirst { it.id == channel.id }
        if (cIdx >= 0) {
            channelListView.setSelection(cIdx)
        }
    }

    private fun playChannel(channel: ChannelItem, lineIndex: Int, showOverlay: Boolean) {
        currentChannel = channel
        currentLineIndex = lineIndex.coerceIn(0, (channel.urls.size - 1).coerceAtLeast(0))
        if (!isNetworkAvailable) {
            pendingReconnectOnNetwork = true
            playerManager.stopAndRelease()
            setKeepScreenOn(false)
            showCenterHint("当前无网络连接，恢复后自动重连 ${channel.name}", autoHide = false)
            return
        }
        pendingReconnectOnNetwork = false
        playerManager.play(channel, currentLineIndex)
        if (showOverlay) {
            showInfoBanner(channel, currentLineIndex)
        }
        channelAdapter.notifyDataSetChanged()
    }

    private fun switchChannelByOffset(offset: Int) {
        val all = repository.getAllChannels()
        if (all.isEmpty()) return
        val curIdx = all.indexOfFirst { it.id == currentChannel?.id }
        val nextIdx = if (curIdx < 0) {
            0
        } else {
            (curIdx + offset + all.size) % all.size
        }
        val next = all[nextIdx]
        syncDrawerSelectionToChannel(next)
        playChannel(next, 0, showOverlay = true)
    }

    private fun switchStreamLine(offset: Int) {
        val ch = currentChannel ?: return
        if (ch.urls.size <= 1) {
            showInfoBanner(ch, 0)
            return
        }
        val nextLine = (currentLineIndex + offset + ch.urls.size) % ch.urls.size
        playChannel(ch, nextLine, showOverlay = true)
    }

    private fun switchToPreviousChannel() {
        val prevId = repository.getPreviousChannelId()
        if (prevId <= 0L || prevId == currentChannel?.id) {
            Toast.makeText(this, "暂无可回看的上一台", Toast.LENGTH_SHORT).show()
            return
        }
        val prevChannel = repository.getAllChannels().firstOrNull { it.id == prevId }
        if (prevChannel == null) {
            Toast.makeText(this, "上一台频道已不存在", Toast.LENGTH_SHORT).show()
            return
        }
        syncDrawerSelectionToChannel(prevChannel)
        playChannel(prevChannel, 0, showOverlay = true)
        showCenterHint("回看上一台：${prevChannel.name}", autoHide = true)
    }

    private fun handleDigitKey(digit: Int) {
        if (digitBuffer.length >= 4) {
            digitBuffer.clear()
        }
        digitBuffer.append(digit)
        showCenterHint("选台编号：${digitBuffer}（按OK立即跳转）", autoHide = false)
        mainHandler.removeCallbacks(commitDigitChannelRunnable)
        mainHandler.postDelayed(commitDigitChannelRunnable, 1500L)
    }

    private fun commitDigitChannelSelection() {
        mainHandler.removeCallbacks(commitDigitChannelRunnable)
        val raw = digitBuffer.toString()
        digitBuffer.clear()
        val channelNumber = raw.toIntOrNull() ?: return
        if (channelNumber <= 0) {
            hideCenterHint()
            return
        }
        val all = repository.getAllChannels()
        if (all.isEmpty()) {
            hideCenterHint()
            return
        }
        val target = all.getOrNull(channelNumber - 1)
        if (target == null) {
            showCenterHint("未找到第 $channelNumber 号频道（共 ${all.size} 个）", autoHide = true)
            return
        }
        hideDrawer()
        syncDrawerSelectionToChannel(target)
        playChannel(target, 0, showOverlay = true)
    }

    private fun extractDigitFromKeyCode(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 0
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> 1
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> 2
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> 3
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> 4
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> 5
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> 6
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> 7
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> 8
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> 9
        else -> null
    }

    private fun toggleFavoriteChannel(channel: ChannelItem) {
        val nowFav = repository.toggleFavorite(channel.id)
        rebuildCatalog()
        Toast.makeText(this, if (nowFav) "已收藏：${channel.name}" else "已取消收藏：${channel.name}", Toast.LENGTH_SHORT).show()
    }

    private fun showDrawer() {
        rebuildCatalog()
        currentChannel?.let { syncDrawerSelectionToChannel(it) }
        drawerOverlay.visibility = View.VISIBLE
        channelListView.requestFocus()
    }

    private fun hideDrawer() {
        drawerOverlay.visibility = View.GONE
    }

    private fun showInfoBanner(channel: ChannelItem, lineIndex: Int) {
        updateInfoBanner(channel, lineIndex)
        infoBanner.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideInfoRunnable)
        mainHandler.postDelayed(hideInfoRunnable, 3000L)
        mainHandler.removeCallbacks(statusTickerRunnable)
        mainHandler.post(statusTickerRunnable)
    }

    private fun updateInfoBanner(channel: ChannelItem, lineIndex: Int) {
        val all = repository.getAllChannels()
        val indexInAll = all.indexOfFirst { it.id == channel.id }
        val numPrefix = if (indexInAll >= 0) "#${indexInAll + 1} " else ""
        tvChannelTitle.text = "$numPrefix${if (channel.isFavorite) "★ " else ""}${channel.name}"
        tvStreamMeta.text = "${channel.group}  |  线路 ${lineIndex + 1}/${channel.urls.size}  |  ${getAspectRatioLabel()}  |  ${getDecodeModeLabel()}"
        updateClockAndSpeedText()
    }

    private fun updateClockAndSpeedText() {
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val speedStr = playerManager.getFormattedSpeed()
        tvClockAndSpeed.text = "$timeStr  |  $speedStr"
    }

    private fun showCenterHint(msg: String, autoHide: Boolean) {
        tvCenterHint.text = msg
        tvCenterHint.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideCenterHintRunnable)
        if (autoHide) {
            mainHandler.postDelayed(hideCenterHintRunnable, 2500L)
        }
    }

    private fun hideCenterHint() {
        mainHandler.removeCallbacks(hideCenterHintRunnable)
        tvCenterHint.visibility = View.GONE
    }

    private fun showGestureHint(msg: String) {
        tvGestureHint.text = msg
        tvGestureHint.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideGestureHintRunnable)
        mainHandler.postDelayed(hideGestureHintRunnable, 1200L)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val drawerVisible = drawerOverlay.visibility == View.VISIBLE

            extractDigitFromKeyCode(event.keyCode)?.let { digit ->
                handleDigitKey(digit)
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_LAST_CHANNEL -> {
                    switchToPreviousChannel()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    showSettingsMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (digitBuffer.isNotEmpty()) {
                        commitDigitChannelSelection()
                        return true
                    }
                    if (event.isLongPress) {
                        if (drawerVisible && channelListView.hasFocus()) {
                            val pos = channelListView.selectedItemPosition
                            displayedChannels.getOrNull(pos)?.let { toggleFavoriteChannel(it) }
                        } else {
                            showSettingsMenu()
                        }
                        return true
                    }
                    if (!drawerVisible) {
                        showDrawer()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (!drawerVisible) {
                        switchChannelByOffset(1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!drawerVisible) {
                        switchChannelByOffset(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!drawerVisible) {
                        switchStreamLine(-1)
                        return true
                    } else if (channelListView.hasFocus()) {
                        groupListView.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!drawerVisible) {
                        switchStreamLine(1)
                        return true
                    } else if (groupListView.hasFocus()) {
                        channelListView.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (digitBuffer.isNotEmpty()) {
                        digitBuffer.clear()
                        mainHandler.removeCallbacks(commitDigitChannelRunnable)
                        hideCenterHint()
                        return true
                    }
                    if (drawerVisible) {
                        hideDrawer()
                        return true
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBackPressTime < 2000L) {
                        finish()
                    } else {
                        lastBackPressTime = now
                        Toast.makeText(this, "再按一次返回键退出应用", Toast.LENGTH_SHORT).show()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun showSettingsMenu() {
        activeDialog?.dismiss()
        val items = arrayOf(
            "回看上一台",
            "解码模式（当前：${getDecodeModeLabel()}）",
            "选择手机本地直播源（.txt）",
            "恢复内置源",
            "切换画面比例（当前：${getAspectRatioLabel()}）",
            "清空本地直播源"
        )
        activeDialog = AlertDialog.Builder(this)
            .setTitle("设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> switchToPreviousChannel()
                    1 -> toggleDecodeMode()
                    2 -> openLocalSourcePicker()
                    3 -> loadBuiltinSource(isAutoInit = false)
                    4 -> cycleAspectRatio()
                    5 -> {
                        repository.clearAllSources()
                        repository.markBuiltinInitialized()
                        playerManager.stopAndRelease()
                        currentChannel = null
                        rebuildCatalog()
                        showDrawer()
                        showCenterHint("已清空本地直播源，可在设置中恢复内置源", autoHide = true)
                    }
                }
            }
            .setOnDismissListener { enterImmersiveFullscreen() }
            .show()
    }

    private fun openLocalSourcePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "application/octet-stream", "*/*"))
        }
        val launched = runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_PICK_LOCAL_SOURCE)
        }.isSuccess
        if (!launched) {
            Toast.makeText(this, "当前设备未找到可用的文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importFromLocalUri(uri: Uri) {
        showCenterHint("正在读取本地直播源...", autoHide = false)
        uiScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (!text.isNullOrBlank()) {
                importFromRawText(text)
            } else {
                hideCenterHint()
                Toast.makeText(this@MainActivity, "无法读取该文件或文件内容为空", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importFromRawText(rawText: String) {
        val parsed = SourceParser.parse(rawText)
        if (parsed.isEmpty()) {
            hideCenterHint()
            Toast.makeText(this, "未解析到有效频道，已保留原有列表", Toast.LENGTH_LONG).show()
            return
        }
        repository.replaceChannelsPreservingFavorites(parsed, "本地文件", subscriptionUrl = null)
        repository.markBuiltinInitialized()
        rebuildCatalog()
        hideCenterHint()
        Toast.makeText(this, "导入成功：共 ${parsed.size} 个频道", Toast.LENGTH_SHORT).show()

        val all = repository.getAllChannels()
        val keepPlaying = all.firstOrNull { it.name == currentChannel?.name } ?: all.first()
        syncDrawerSelectionToChannel(keepPlaying)
        playChannel(keepPlaying, 0, showOverlay = true)
    }

    private fun handleIncomingIntent(intent: Intent) {
        val dataUri: Uri = intent.data ?: return
        if (dataUri.scheme == "http" || dataUri.scheme == "https") {
            return
        }
        importFromLocalUri(dataUri)
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        isNetworkAvailable = NetworkUtils.isOnline(applicationContext)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    val wasOffline = !isNetworkAvailable
                    isNetworkAvailable = true
                    if (wasOffline || pendingReconnectOnNetwork) {
                        pendingReconnectOnNetwork = false
                        currentChannel?.let {
                            playChannel(it, currentLineIndex, showOverlay = true)
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                mainHandler.post {
                    isNetworkAvailable = NetworkUtils.isOnline(applicationContext)
                    if (!isNetworkAvailable) {
                        pendingReconnectOnNetwork = true
                        setKeepScreenOn(false)
                        showCenterHint("网络连接已断开，恢复后自动重连...", autoHide = false)
                    }
                }
            }
        }
        connectivityCallback = callback
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.registerNetworkCallback(request, callback)
            }
        }
    }

    private fun unregisterNetworkMonitor() {
        val cb = connectivityCallback ?: return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { cm.unregisterNetworkCallback(cb) }
        connectivityCallback = null
    }

    private fun setKeepScreenOn(enable: Boolean) {
        if (enable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inner class GroupAdapter : BaseAdapter() {
        override fun getCount(): Int = groups.size
        override fun getItem(position: Int): Any = groups[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                textSize = 15f
                setPadding(dp(14), dp(13), dp(10), dp(13))
            }
            val selected = position == selectedGroupIndex
            tv.text = groups[position]
            tv.setTextColor(if (selected) 0xFF4FC3F7.toInt() else Color.WHITE)
            tv.paint.isFakeBoldText = selected
            tv.setBackgroundColor(if (selected) 0xFF1E2A3E.toInt() else Color.TRANSPARENT)
            return tv
        }
    }

    private inner class ChannelAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedChannels.size
        override fun getItem(position: Int): Any = displayedChannels[position]
        override fun getItemId(position: Int): Long = displayedChannels[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                textSize = 15f
                setPadding(dp(14), dp(12), dp(12), dp(12))
            }
            val item = displayedChannels[position]
            val playing = item.id == currentChannel?.id
            val star = if (item.isFavorite) "★ " else ""
            val lineBadge = if (item.urls.size > 1) " [${item.urls.size}源]" else ""
            tv.text = "#${position + 1} $star${item.name}$lineBadge"
            tv.setTextColor(if (playing) 0xFFFFD54F.toInt() else Color.WHITE)
            tv.paint.isFakeBoldText = playing
            tv.setBackgroundColor(if (playing) 0xFF22334D.toInt() else Color.TRANSPARENT)
            return tv
        }
    }
}
