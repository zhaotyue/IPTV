package com.example.slimapp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import android.text.InputType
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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.slimapp.data.ChannelItem
import com.example.slimapp.data.LiveRepository
import com.example.slimapp.data.SourceParser
import com.example.slimapp.net.HttpClientFactory
import com.example.slimapp.net.LanPushServer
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

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var repository: LiveRepository
    private lateinit var playerManager: LivePlayerManager
    private var lanServer: LanPushServer? = null

    private lateinit var rootContainer: FrameLayout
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
    private var isNetworkAvailable: Boolean = true
    private var pendingReconnectOnNetwork: Boolean = false
    private var connectivityCallback: ConnectivityManager.NetworkCallback? = null

    private var activeDialog: AlertDialog? = null

    private val hideInfoRunnable = Runnable {
        infoBanner.visibility = View.GONE
    }

    private val hideCenterHintRunnable = Runnable {
        tvCenterHint.visibility = View.GONE
    }

    private val hideGestureHintRunnable = Runnable {
        tvGestureHint.visibility = View.GONE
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
        setKeepScreenOn(false)
        mainHandler.removeCallbacks(statusTickerRunnable)
        playerManager.stopAndRelease()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkMonitor()
        lanServer?.stopServer()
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

    private fun buildUi() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setShutterBackgroundColor(Color.BLACK)
            resizeMode = if (repository.getAspectRatioMode() == LiveRepository.ASPECT_FILL) {
                AspectRatioFrameLayout.RESIZE_MODE_FILL
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer.addView(playerView)

        setupTouchGestures()

        // 中央状态提示（缓冲/线路全失败/等待网络）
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

        // 手势亮度/音量提示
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

        // 切台信息浮层（3秒自动隐藏）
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

        // 左侧双列选台抽屉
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

        val btnRefresh = createActionButton("刷新源") {
            refreshRemoteSource()
        }
        val btnManage = createActionButton("导入/管理源") {
            showSettingsMenu()
        }
        val btnAspect = createActionButton("画面比例") {
            toggleAspectRatio()
        }

        topBar.addView(btnRefresh, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) })
        topBar.addView(btnManage, LinearLayout.LayoutParams(0, dp(40), 1.2f).apply { rightMargin = dp(6) })
        topBar.addView(btnAspect, LinearLayout.LayoutParams(0, dp(40), 1f))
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
            text = "遥控器：OK选台 / 菜单键更多设置 / 长按频道收藏"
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

        var startY = 0f
        var startX = 0f
        var isAdjusting = false
        var isLeftSide = true
        var initialBrightness = 0.5f
        var initialVolume = 0
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        playerView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    isAdjusting = false
                    isLeftSide = startX < (rootContainer.width / 2f)
                    val lp = window.attributes
                    initialBrightness = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                    initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = startY - event.y
                    val dx = event.x - startX
                    if (!isAdjusting && abs(dy) > dp(24) && abs(dy) > abs(dx)) {
                        isAdjusting = true
                    }
                    if (isAdjusting && rootContainer.height > 0) {
                        val deltaRatio = dy / (rootContainer.height * 0.65f)
                        if (isLeftSide) {
                            val newBrightness = (initialBrightness + deltaRatio).coerceIn(0.02f, 1.0f)
                            val lp = window.attributes
                            lp.screenBrightness = newBrightness
                            window.attributes = lp
                            showGestureHint("亮度：${(newBrightness * 100).toInt()}%")
                        } else {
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

    private fun initPlayer() {
        playerManager = LivePlayerManager(
            context = applicationContext,
            playerView = playerView,
            userAgentProvider = { repository.getUserAgent() },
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
                        "${channel.name} 所有线路（共${channel.urls.size}条）均无法播放\n按左/右键重试，或按上下键切换频道",
                        autoHide = false
                    )
                }
            }
        )
    }

    private fun loadInitialChannels() {
        val channels = repository.getAllChannels()
        if (channels.isEmpty()) {
            showDrawer()
            showCenterHint("暂无直播源，请点击“导入/管理源”添加", autoHide = false)
            return
        }
        rebuildCatalog()
        val lastId = repository.getLastChannelId()
        val target = channels.firstOrNull { it.id == lastId } ?: channels.first()
        syncDrawerSelectionToChannel(target)
        playChannel(target, 0, showOverlay = true)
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
            showCenterHint("当前无网络连接，恢复后自动播放 ${channel.name}", autoHide = false)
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

    private fun toggleFavoriteChannel(channel: ChannelItem) {
        val nowFav = repository.toggleFavorite(channel.id)
        rebuildCatalog()
        Toast.makeText(this, if (nowFav) "已收藏：${channel.name}" else "已取消收藏：${channel.name}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleAspectRatio() {
        val nextMode = if (repository.getAspectRatioMode() == LiveRepository.ASPECT_FILL) {
            LiveRepository.ASPECT_FIT
        } else {
            LiveRepository.ASPECT_FILL
        }
        repository.saveAspectRatioMode(nextMode)
        playerView.resizeMode = if (nextMode == LiveRepository.ASPECT_FILL) {
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        Toast.makeText(
            this,
            if (nextMode == LiveRepository.ASPECT_FILL) "画面比例：16:9 铺满" else "画面比例：原始比例",
            Toast.LENGTH_SHORT
        ).show()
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
        tvChannelTitle.text = "${if (channel.isFavorite) "★ " else ""}${channel.name}"
        tvStreamMeta.text = "${channel.group}  |  线路 ${lineIndex + 1}/${channel.urls.size}"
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
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    showSettingsMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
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
                        switchChannelByOffset(-1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!drawerVisible) {
                        switchChannelByOffset(1)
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
        val aspectText = if (repository.getAspectRatioMode() == LiveRepository.ASPECT_FILL) {
            "切换画面比例（当前：16:9 铺满）"
        } else {
            "切换画面比例（当前：原始比例）"
        }
        val items = arrayOf(
            "局域网手机扫码传源（推荐）",
            "手动输入订阅链接",
            "手动刷新当前订阅源",
            aspectText,
            "设置自定义 User-Agent",
            "清空本地直播源"
        )
        activeDialog = AlertDialog.Builder(this)
            .setTitle("直播设置与源管理")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showLanPushDialog()
                    1 -> showUrlInputDialog()
                    2 -> refreshRemoteSource()
                    3 -> toggleAspectRatio()
                    4 -> showUserAgentDialog()
                    5 -> {
                        repository.clearAllSources()
                        playerManager.stopAndRelease()
                        currentChannel = null
                        rebuildCatalog()
                        showCenterHint("已清空本地直播源", autoHide = true)
                    }
                }
            }
            .setOnDismissListener { enterImmersiveFullscreen() }
            .show()
    }

    private fun showLanPushDialog() {
        activeDialog?.dismiss()
        if (lanServer == null) {
            lanServer = LanPushServer(
                onPushUrl = { url ->
                    runOnUiThread {
                        importFromUrl(url)
                    }
                },
                onPushContent = { rawText, sourceLabel ->
                    runOnUiThread {
                        importFromRawText(rawText, sourceLabel, subscriptionUrl = null)
                    }
                }
            )
        }
        val port = lanServer!!.startServer()
        val ip = NetworkUtils.getLocalIpAddress(applicationContext)
        val serverUrl = "http://$ip:$port"
        val qrBitmap: Bitmap? = NetworkUtils.generateQrBitmap(serverUrl, dp(200))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
        }
        if (qrBitmap != null) {
            val iv = ImageView(this).apply {
                setImageBitmap(qrBitmap)
                layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
            }
            container.addView(iv)
        }
        val tvAddr = TextView(this).apply {
            text = "手机与电视同一 Wi-Fi 下扫码或浏览器访问：\n$serverUrl\n支持粘贴订阅链接、文本或上传 .txt 文件"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        container.addView(tvAddr)

        activeDialog = AlertDialog.Builder(this)
            .setTitle("局域网推送直播源")
            .setView(container)
            .setPositiveButton("完成") { d, _ -> d.dismiss() }
            .setOnDismissListener { enterImmersiveFullscreen() }
            .show()
    }

    private fun showUrlInputDialog() {
        activeDialog?.dismiss()
        val editText = EditText(this).apply {
            hint = "https://example.com/live.txt"
            setText(repository.getSubscriptionUrl())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        activeDialog = AlertDialog.Builder(this)
            .setTitle("输入 DIYP / TXT 订阅地址")
            .setView(editText)
            .setPositiveButton("拉取并保存") { _, _ ->
                val url = editText.text?.toString()?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    importFromUrl(url)
                }
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener { enterImmersiveFullscreen() }
            .show()
    }

    private fun showUserAgentDialog() {
        activeDialog?.dismiss()
        val editText = EditText(this).apply {
            setText(repository.getUserAgent())
            hint = LiveRepository.DEFAULT_USER_AGENT
            setSingleLine(true)
        }
        activeDialog = AlertDialog.Builder(this)
            .setTitle("自定义播放器 User-Agent")
            .setView(editText)
            .setPositiveButton("保存") { _, _ ->
                val ua = editText.text?.toString()?.trim().orEmpty()
                repository.saveUserAgent(ua.ifEmpty { LiveRepository.DEFAULT_USER_AGENT })
                Toast.makeText(this, "User-Agent 已更新", Toast.LENGTH_SHORT).show()
                currentChannel?.let { playChannel(it, currentLineIndex, showOverlay = true) }
            }
            .setNeutralButton("恢复默认") { _, _ ->
                repository.saveUserAgent(LiveRepository.DEFAULT_USER_AGENT)
                Toast.makeText(this, "已恢复默认 User-Agent", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .setOnDismissListener { enterImmersiveFullscreen() }
            .show()
    }

    private fun refreshRemoteSource() {
        val url = repository.getSubscriptionUrl()
        if (url.isBlank()) {
            Toast.makeText(this, "尚未配置远程订阅地址，请先导入订阅链接", Toast.LENGTH_SHORT).show()
            return
        }
        importFromUrl(url)
    }

    private fun importFromUrl(url: String) {
        showCenterHint("正在拉取直播源...", autoHide = false)
        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                HttpClientFactory.fetchText(url, repository.getUserAgent())
            }
            result.onSuccess { content ->
                importFromRawText(content, "远程订阅", subscriptionUrl = url)
            }.onFailure { err ->
                hideCenterHint()
                Toast.makeText(this@MainActivity, "拉取失败（已保留旧源）：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importFromRawText(rawText: String, sourceLabel: String, subscriptionUrl: String?) {
        val parsed = SourceParser.parse(rawText)
        if (parsed.isEmpty()) {
            hideCenterHint()
            Toast.makeText(this, "未解析到有效频道，已保留原有列表", Toast.LENGTH_LONG).show()
            return
        }
        repository.replaceChannelsPreservingFavorites(parsed, sourceLabel, subscriptionUrl)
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
            importFromUrl(dataUri.toString())
            return
        }
        uiScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(dataUri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (!text.isNullOrBlank()) {
                importFromRawText(text, "本地文件", subscriptionUrl = null)
            }
        }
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
                        showCenterHint("网络连接已断开，等待恢复...", autoHide = false)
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
            tv.text = "$star${item.name}$lineBadge"
            tv.setTextColor(if (playing) 0xFFFFD54F.toInt() else Color.WHITE)
            tv.paint.isFakeBoldText = playing
            tv.setBackgroundColor(if (playing) 0xFF22334D.toInt() else Color.TRANSPARENT)
            return tv
        }
    }
}
