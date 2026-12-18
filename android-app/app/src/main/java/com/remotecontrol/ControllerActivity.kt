package com.remotecontrol

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.remotecontrol.databinding.ActivityControllerBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

/**
 * 控制端界面：全屏显示被控设备画面，支持触摸手势和外接鼠标键盘。
 * 连接电脑时自动切换为鼠标键盘模式，连接手机时为触摸模式。
 */
class ControllerActivity : AppCompatActivity(), ControllerWebSocket.Listener {

    companion object {
        private const val TAG = "ControllerActivity"
        const val EXTRA_SERVER_URL = "extra_server_url"
        private const val LONG_PRESS_MS = 600L
        private const val TAP_SLOP_DP = 12f
        private const val PREF_WIDTH = "pc_quality_width"
        private const val PREF_FPS = "pc_quality_fps"
        private const val PREF_GAME_MODE = "pc_game_mode"
        private const val PREF_BITRATE = "pc_bitrate"
        private const val PREF_SENS = "game_mouse_sens"
        private const val PREF_TIP_DISMISSED = "gesture_tip_dismissed"
        private const val PREF_FPS_MIGRATED = "fps_migrated_v2"
        private const val PREF_CONTROLLER_ID = "controller_id"
        private const val PREF_LINKS = "link_devices"
        private const val PREF_VIRTUAL_KEYS = "pc_virtual_keys"

        // 右侧边栏面板
        private const val PANEL_NONE = 0
        private const val PANEL_OPERATE = 1
        private const val PANEL_DISPLAY = 2
        private const val PANEL_KEYBOARD = 3
        private const val PANEL_SHORTCUTS = 4

        /** 外接键盘的按键映射，与电脑端 agent.js 的 VK_MAP 保持一致 */
        private val PHYSICAL_KEY_MAP = mapOf(
            KeyEvent.KEYCODE_ENTER to "Enter",
            KeyEvent.KEYCODE_NUMPAD_ENTER to "Enter",
            KeyEvent.KEYCODE_TAB to "Tab",
            KeyEvent.KEYCODE_ESCAPE to "Escape",
            KeyEvent.KEYCODE_DEL to "Backspace",
            KeyEvent.KEYCODE_FORWARD_DEL to "Delete",
            KeyEvent.KEYCODE_DPAD_LEFT to "ArrowLeft",
            KeyEvent.KEYCODE_DPAD_UP to "ArrowUp",
            KeyEvent.KEYCODE_DPAD_RIGHT to "ArrowRight",
            KeyEvent.KEYCODE_DPAD_DOWN to "ArrowDown",
            KeyEvent.KEYCODE_MOVE_HOME to "Home",
            KeyEvent.KEYCODE_MOVE_END to "End",
            KeyEvent.KEYCODE_PAGE_UP to "PageUp",
            KeyEvent.KEYCODE_PAGE_DOWN to "PageDown",
            KeyEvent.KEYCODE_CTRL_LEFT to "Control",
            KeyEvent.KEYCODE_CTRL_RIGHT to "Control",
            KeyEvent.KEYCODE_SHIFT_LEFT to "Shift",
            KeyEvent.KEYCODE_SHIFT_RIGHT to "Shift",
            KeyEvent.KEYCODE_ALT_LEFT to "Alt",
            KeyEvent.KEYCODE_ALT_RIGHT to "Alt",
            KeyEvent.KEYCODE_META_LEFT to "Meta",
            KeyEvent.KEYCODE_META_RIGHT to "Meta",
            KeyEvent.KEYCODE_CAPS_LOCK to "CapsLock",
            KeyEvent.KEYCODE_F1 to "F1",
            KeyEvent.KEYCODE_F2 to "F2",
            KeyEvent.KEYCODE_F3 to "F3",
            KeyEvent.KEYCODE_F4 to "F4",
            KeyEvent.KEYCODE_F5 to "F5",
            KeyEvent.KEYCODE_F6 to "F6",
            KeyEvent.KEYCODE_F7 to "F7",
            KeyEvent.KEYCODE_F8 to "F8",
            KeyEvent.KEYCODE_F9 to "F9",
            KeyEvent.KEYCODE_F10 to "F10",
            KeyEvent.KEYCODE_F11 to "F11",
            KeyEvent.KEYCODE_F12 to "F12"
        )
    }

    private lateinit var binding: ActivityControllerBinding

    override fun attachBaseContext(newBase: Context) {
        // 以 1280dp 长边为设计基准，按平板分辨率等比缩放整套界面（面板宽、字号、间距一起变）
        val dm = newBase.resources.displayMetrics
        val maxDim = maxOf(dm.widthPixels, dm.heightPixels)
        val scale = (maxDim / dm.density / 1280f).coerceIn(0.72f, 2.0f)
        val cfg = Configuration(newBase.resources.configuration)
        cfg.densityDpi = (dm.density * scale * 160f).toInt()
        super.attachBaseContext(newBase.createConfigurationContext(cfg))
    }

    private val socket = ControllerWebSocket(this)
    private val prefs by lazy { getSharedPreferences("remote_control", MODE_PRIVATE) }

    // 画面解码
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val frameLock = Any()
    private var pendingFrame: ByteArray? = null
    private val decoding = AtomicBoolean(false)
    private var frameGeneration = 0L
    private var currentBitmap: Bitmap? = null

    // H.264 解码状态
    private val decoderLock = Any()
    @Volatile
    private var h264Decoder: H264Decoder? = null
    @Volatile
    private var textureSurface: Surface? = null
    @Volatile
    private var surfaceReady = false
    @Volatile
    private var videoWidth = 0
    @Volatile
    private var videoHeight = 0
    @Volatile
    private var isH264Mode = false
    // 逐帧确认：每显示一帧就上报累计已显示帧数，被控端收到后才发下一帧
    @Volatile
    private var videoAckFrames = 0

    // 状态
    private var serverUrl = ""
    private var isPcMode = false
    private var isPaired = false
    // 右侧边栏：当前展开的面板（PANEL_NONE / PANEL_OPERATE / PANEL_DISPLAY / PANEL_KEYBOARD / PANEL_SHORTCUTS）
    private var sidePanel = PANEL_NONE
    // 游戏模式下是否显示底部虚拟按键
    private var showVirtualKeys = true
    private var wakeLock: PowerManager.WakeLock? = null
    private var imeForceScheduled = false

    // 永久链接
    private var linkPending = false
    private var controllerId = ""
    private var currentDeviceId = ""
    private var currentLink: LinkDevice? = null
    private val links = mutableListOf<LinkDevice>()

    private data class LinkDevice(
        val deviceId: String,
        val deviceName: String,
        val token: String,
        val serverUrl: String
    )

    // 画质设置
    private var qualityWidth = 1920
    private var qualityFps = 30
    private var bitrateKbps = 6000

    // 游戏模式鼠标灵敏度（0.5x ~ 3.0x）
    private var mouseSens = 1.5f

    // 界面状态
    private var pillExpanded = true
    private var tipDismissed = false

    // 游戏模式：相对鼠标 + 虚拟按键（按住持续按下，松开抬起）
    private var gameMode = false
    private val heldGameKeys = mutableSetOf<Int>()
    private val heldGameMouse = mutableSetOf<String>()
    private val gameButtonViews = mutableListOf<View>()
    private var relAccumX = 0f
    private var relAccumY = 0f
    private var lastRelX = 0f
    private var lastRelY = 0f
    private var lastRelSent = 0L
    // 外接鼠标指针捕获（游戏模式下读取相对位移，不受平板屏幕边缘限制）
    private var pointerCaptureActive = false
    private var capturedButtonState = 0
    private var lastCaptureRequest = 0L

    // 触摸状态
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var longPressed = false
    private var lastMoveSent = 0L
    private var wheelAcc = 0f
    private var lastTwoFingerY = 0f
    private var multiTouch = false
    // 点画面收起侧边栏的那一下触摸不再触发点击/滑动
    private var suppressTouch = false

    // 鼠标位置（画面坐标）
    private var cursorX = 0f
    private var cursorY = 0f

    private var ctrlHeld = false
    private var altHeld = false

    // 左键是否处于按下中（鼠标按住，或手指拖动中）
    private var dragging = false

    // FPS 统计
    private var frameCount = 0
    private val fpsRunnable = object : Runnable {
        override fun run() {
            binding.tvPillFps.text = "FPS $frameCount"
            frameCount = 0
            binding.tvPillFps.postDelayed(this, 1000)
        }
    }

    private val longPressRunnable = Runnable {
        if (!moved && isPcMode) {
            longPressed = true
            if (gameMode) {
                // 游戏模式用相对鼠标，不带绝对坐标
                send(JSONObject().put("type", "mouse_click").put("button", "right"))
            } else {
                sendMouseClick(downX, downY, "right")
            }
            binding.root.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityControllerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: ""
        binding.tvServerHint.text = serverUrl

        qualityWidth = prefs.getInt(PREF_WIDTH, 1920)
        qualityFps = prefs.getInt(PREF_FPS, 30).coerceIn(1, 60)
        // 旧版本为省带宽给过很低的默认帧率（5~10），升级后一次性恢复到推荐值 30
        if (!prefs.getBoolean(PREF_FPS_MIGRATED, false)) {
            if (qualityFps <= 10) {
                qualityFps = 30
                prefs.edit().putInt(PREF_FPS, qualityFps).apply()
            }
            prefs.edit().putBoolean(PREF_FPS_MIGRATED, true).apply()
        }
        gameMode = prefs.getBoolean(PREF_GAME_MODE, false)
        bitrateKbps = prefs.getInt(PREF_BITRATE, 6000).let {
            if (it == 3000 || it == 6000 || it == 10000 || it == 15000) it else 6000
        }
        mouseSens = prefs.getFloat(PREF_SENS, 1.5f).coerceIn(0.5f, 3.0f)
        tipDismissed = prefs.getBoolean(PREF_TIP_DISMISSED, false)
        showVirtualKeys = prefs.getBoolean(PREF_VIRTUAL_KEYS, true)

        socket.listener = this

        controllerId = ensureControllerId()
        loadLinks()
        renderMyDevices()

        binding.btnConnect.setOnClickListener { startConnect() }
        binding.btnCancel.setOnClickListener { finish() }
        binding.statusPill.setOnClickListener {
            pillExpanded = !pillExpanded
            refreshPill()
        }
        binding.btnTipClose.setOnClickListener { dismissGestureTips() }
        binding.btnGameTipClose.setOnClickListener { dismissGestureTips() }

        setupGestures()
        setupGameControls()
        setupToolButtons()
        setupSidebar()
        setupShortcuts()
        setupKeyboard()
        setupSettingsPanel()
        setupConnectOtp()
        setupImeInsets()
        // 隐藏输入框只用来给输入法提供落点，不要让它弹出软键盘
        binding.etHiddenInput.showSoftInputOnFocus = false

        binding.tvScreen.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                textureSurface = Surface(st)
                surfaceReady = true
                ensureH264Decoder()
                updateTextureTransform()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                updateTextureTransform()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surfaceReady = false
                releaseH264Decoder()
                textureSurface?.release()
                textureSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        binding.tvScreen.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateTextureTransform()
        }
    }

    override fun onDestroy() {
        synchronized(frameLock) {
            frameGeneration++
            pendingFrame = null
        }
        releaseH264Decoder()
        releaseHeldKeys()
        releaseWakeLock()
        ControllerKeepAliveService.stop(this)
        socket.listener = null
        socket.disconnect()
        decodeExecutor.shutdownNow()
        binding.tvPillFps.removeCallbacks(fpsRunnable)
        binding.ivScreen.removeCallbacks(longPressRunnable)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // 沉浸全屏（从后台/键盘回来后系统栏可能重新出现）
        hideSystemBars()
        // 挂后台回来时连接可能已经被系统断掉了，立刻补一次重连
        socket.ensureConnected()
        // 回到前台后重新把键盘交给隐藏输入框
        focusRemoteKeyboard()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onPause() {
        super.onPause()
        // 切后台/锁屏时松开仍按住的按键，避免远端人物一直走
        if (isPaired) releaseHeldKeys()
    }

    // ==================== 连接 ====================

    private fun startConnect() {
        if (serverUrl.isBlank()) {
            toast("服务器地址为空，请返回首页填写")
            return
        }
        val code = binding.etCode.text.toString().trim()
        if (code.length < 4) {
            binding.tvConnectStatus.text = "请输入配对码"
            return
        }

        currentDeviceId = ""
        currentLink = null
        binding.btnConnect.isEnabled = false
        binding.tvConnectStatus.text = "正在连接服务器……"
        socket.connect(serverUrl, code, controllerId, controllerName())
    }

    override fun onRegistered() {
        runOnUiThread { binding.tvConnectStatus.text = "已连接服务器，正在配对……" }
    }

    override fun onStatus(message: String) {
        runOnUiThread {
            if (!isPaired) binding.tvConnectStatus.text = message
            // 重连过程中把服务器的提示同步到顶部提示条
            if (message.isNotEmpty() && binding.tvReconnect.visibility == View.VISIBLE) {
                binding.tvReconnect.text = message
            }
        }
    }

    override fun onPaired(deviceInfo: JSONObject) {
        runOnUiThread {
            // 重连可能发生在永久链接申请途中，新会话不能继承旧的冻结状态
            linkPending = false
            binding.linkPendingPanel.visibility = View.GONE
            releaseHeldKeys()
            synchronized(frameLock) {
                frameGeneration++
                pendingFrame = null
            }
            isPaired = true
            // 控制期间拿住 CPU，熄屏或挂后台时不会被系统冻死导致断连
            acquireWakeLock()
            binding.tvReconnect.visibility = View.GONE
            currentDeviceId = deviceInfo.optString("deviceId", currentLink?.deviceId ?: "")
            if (currentLink == null && currentDeviceId.isNotEmpty()) {
                currentLink = links.firstOrNull { it.deviceId == currentDeviceId }
            }
            isPcMode = deviceInfo.optString("platform") == "windows"
            val name = deviceInfo.optString("model").ifEmpty {
                if (isPcMode) "Windows 电脑" else "Android 设备"
            }
            binding.tvPillDevice.text = name
            // 前台服务保持连接：切到别的应用时系统不会冻结本进程，远程连接不会自己断
            ControllerKeepAliveService.start(this, serverUrl, name)

            binding.connectPanel.visibility = View.GONE
            // 默认按 H.264 显示（TextureView）；如果收到 JPEG 帧会自动切回 ImageView
            isH264Mode = true
            videoWidth = 0
            videoHeight = 0
            videoAckFrames = 0
            releaseH264Decoder()
            binding.tvScreen.visibility = View.VISIBLE
            binding.ivScreen.visibility = View.GONE
            sidePanel = PANEL_NONE
            binding.etKeyboard.setText("")
            applyModeToToolBar()
            refreshUi()

            // 重连会再次走 onPaired，先移除旧任务，避免 FPS 定时器越叠越多
            binding.tvPillFps.removeCallbacks(fpsRunnable)
            frameCount = 0
            binding.tvPillFps.text = "FPS --"
            binding.tvPillFps.post(fpsRunnable)
            updatePillInfo()
            // 让隐藏输入框接管外接键盘，输入法才能在不打开面板时组词
            focusRemoteKeyboard()
            // 把用户选好的画质下发给被控端
            sendQualitySettings()
            // 电脑模式先把光标摆在画面中心，让用户知道指针在哪
            if (isPcMode) {
                binding.screenContainer.post {
                    updateCursorDot(binding.screenContainer.width / 2f, binding.screenContainer.height / 2f)
                }
            }
        }
    }

    override fun onFrame(jpeg: ByteArray) {
        // Annex-B H.264 帧以 00 00 开头，JPEG 帧以 FF D8 开头
        if (jpeg.size > 4 && jpeg[0].toInt() == 0 && jpeg[1].toInt() == 0) {
            handleH264Frame(jpeg)
            return
        }
        // 收到 JPEG 帧说明对端是旧版被控端，切回 ImageView 显示
        if (isH264Mode) {
            isH264Mode = false
            runOnUiThread {
                binding.tvScreen.visibility = View.GONE
                binding.ivScreen.visibility = View.VISIBLE
                releaseH264Decoder()
            }
        }
        synchronized(frameLock) {
            pendingFrame = jpeg
            if (decoding.get()) return
            decoding.set(true)
        }

        decodeExecutor.execute {
            while (true) {
                val frame = synchronized(frameLock) {
                    val f = pendingFrame
                    pendingFrame = null
                    if (f == null) {
                        decoding.set(false)
                        null
                    } else {
                        Pair(f, frameGeneration)
                    }
                } ?: break
                val data = frame.first
                val generation = frame.second

                val bmp = try {
                    BitmapFactory.decodeByteArray(data, 0, data.size)
                } catch (e: Exception) {
                    Log.w(TAG, "解码失败: ${e.message}")
                    null
                }
                if (bmp != null) {
                    runOnUiThread {
                        // 退出或重连后，旧会话已经解码完成的帧也不能再画回来
                        if (generation != frameGeneration || !isPaired) {
                            bmp.recycle()
                            return@runOnUiThread
                        }
                        binding.ivScreen.setImageBitmap(bmp)
                        currentBitmap = bmp
                        frameCount++
                    }
                }
            }
        }
    }

    // ==================== H.264 画面（MediaCodec → TextureView） ====================

    private fun handleH264Frame(data: ByteArray) {
        if (!isH264Mode) {
            isH264Mode = true
            runOnUiThread {
                binding.tvScreen.visibility = View.VISIBLE
                binding.ivScreen.visibility = View.GONE
            }
        }
        // 在 WS 读取线程上直接确保解码器就绪，避免白白丢掉新流的第一个关键帧
        ensureH264Decoder()
        val decoder = h264Decoder
        if (decoder == null) return // Surface 还没就绪，等后续帧
        decoder.feed(data)
    }

    override fun onVideoConfig(width: Int, height: Int) {
        // 被控端（重新）启动编码：帧计数从头开始，解码器也从关键帧重新开始
        videoAckFrames = 0
        videoWidth = width
        videoHeight = height
        releaseH264Decoder()
        ensureH264Decoder()
        runOnUiThread {
            if (!isH264Mode) {
                isH264Mode = true
                binding.tvScreen.visibility = View.VISIBLE
                binding.ivScreen.visibility = View.GONE
            }
            binding.tvScreen.post { updateTextureTransform() }
            updatePillInfo()
        }
    }

    private fun ensureH264Decoder() {
        if (!surfaceReady) return
        val w = videoWidth
        val h = videoHeight
        if (w <= 0 || h <= 0) return
        val s = textureSurface ?: return
        var created = false
        synchronized(decoderLock) {
            if (h264Decoder == null) {
                h264Decoder = H264Decoder(s, w, h) {
                    runOnUiThread { frameCount++ }
                    // 已显示一帧：告诉被控端可以发下一帧了
                    videoAckFrames++
                    socket.send(JSONObject().put("type", "video_ack").put("frames", videoAckFrames))
                }
                created = true
            }
        }
        if (created) binding.tvScreen.post { updateTextureTransform() }
    }

    private fun releaseH264Decoder() {
        synchronized(decoderLock) {
            try { h264Decoder?.release() } catch (e: Exception) { /* 忽略 */ }
            h264Decoder = null
        }
    }

    /** 让 TextureView 按视频宽高比 fitCenter 显示（和 ImageView 的 fitCenter 一致） */
    private fun updateTextureTransform() {
        val tv = binding.tvScreen
        val vw = tv.width.toFloat()
        val vh = tv.height.toFloat()
        val w = videoWidth
        val h = videoHeight
        if (vw <= 0f || vh <= 0f || w <= 0 || h <= 0) return
        val videoRatio = w.toFloat() / h.toFloat()
        val viewRatio = vw / vh
        val matrix = Matrix()
        if (viewRatio > videoRatio) {
            val sx = videoRatio / viewRatio
            matrix.setScale(sx, 1f, vw / 2f, vh / 2f)
        } else {
            val sy = viewRatio / videoRatio
            matrix.setScale(1f, sy, vw / 2f, vh / 2f)
        }
        tv.setTransform(matrix)
    }

    override fun onScreenLockChanged(locked: Boolean) {
        runOnUiThread {
            binding.lockTip.visibility = if (locked && isPaired) View.VISIBLE else View.GONE
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
            isPaired = false
            releaseWakeLock()
            ControllerKeepAliveService.stop(this)
            binding.tvConnectStatus.text = reason
            binding.btnConnect.isEnabled = true
            linkPending = false
            binding.linkPendingPanel.visibility = View.GONE
            binding.tvReconnect.visibility = View.GONE
            currentDeviceId = ""
            currentLink = null
            resetToConnectPanel()
            toast(reason)
        }
    }

    /** 网络中断：留着画面和当前会话，后台自动重连，不把用户踢回首页 */
    override fun onReconnecting(attempt: Int, reason: String) {
        runOnUiThread {
            binding.tvReconnect.visibility = View.VISIBLE
            binding.tvReconnect.text = "网络中断，正在重连…（第 $attempt 次）"
            if (!isPaired) binding.tvConnectStatus.text = "正在重连服务器……"
        }
    }

    override fun onReconnected() {
        runOnUiThread {
            binding.tvReconnect.visibility = View.GONE
        }
    }

    /** 被控设备掉线：有永久链接就按 deviceId 追过去，即使对方换了配对码也能接回 */
    override fun onDeviceLost(message: String) {
        runOnUiThread {
            isPaired = false
            releaseHeldKeys()
            val link = currentLink ?: links.firstOrNull { it.deviceId == currentDeviceId }
            resetToConnectPanel()
            binding.tvReconnect.visibility = View.GONE
            if (link != null) {
                binding.tvConnectStatus.text = "$message\n正在通过永久链接重连……"
                startLinkConnect(link)
            } else {
                binding.tvConnectStatus.text = message
                binding.btnConnect.isEnabled = false
            }
        }
    }

    private fun resetToConnectPanel() {
        releaseHeldKeys()
        synchronized(frameLock) {
            frameGeneration++
            pendingFrame = null
        }
        binding.connectPanel.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        binding.tvScreen.visibility = View.GONE
        isH264Mode = false
        videoWidth = 0
        videoHeight = 0
        videoAckFrames = 0
        releaseH264Decoder()
        sidePanel = PANEL_NONE
        dragging = false
        binding.etKeyboard.setText("")
        binding.cursorDot.visibility = View.GONE
        binding.lockTip.visibility = View.GONE
        binding.statusPill.visibility = View.GONE
        binding.gestureTip.visibility = View.GONE
        binding.gameGestureTip.visibility = View.GONE
        binding.ivScreen.setImageDrawable(null)
        currentBitmap?.recycle()
        currentBitmap = null
        binding.tvPillFps.removeCallbacks(fpsRunnable)
        refreshUi()
    }

    /** 统一控制右侧图标栏、侧边面板、游戏按键、状态条、手势提示的显示关系 */
    private fun refreshUi() {
        val panel = sidePanel
        val anyPanel = isPaired && panel != PANEL_NONE
        val showOperate = isPaired && panel == PANEL_OPERATE
        val showDisplay = isPaired && panel == PANEL_DISPLAY
        val showShortcutsPanel = isPaired && panel == PANEL_SHORTCUTS
        val showKeyboardPanel = isPaired && panel == PANEL_KEYBOARD
        val showGameControls = isPaired && isPcMode && gameMode && showVirtualKeys && !anyPanel
        val showPill = isPaired
        val showGestureTip = isPaired && isPcMode && !gameMode && !tipDismissed && !anyPanel
        val showGameTip = isPaired && isPcMode && gameMode && !tipDismissed && showGameControls

        // 侧边栏默认收起成右下角一个小按钮；点开后才显示右侧竖排图标栏 + 面板
        binding.rail.visibility = if (showPill && anyPanel) View.VISIBLE else View.GONE
        binding.railHandle.visibility = if (showPill && !anyPanel) View.VISIBLE else View.GONE
        binding.operationPanel.visibility = if (showOperate) View.VISIBLE else View.GONE
        binding.displayPanel.visibility = if (showDisplay) View.VISIBLE else View.GONE
        binding.shortcutsPanel.visibility = if (showShortcutsPanel) View.VISIBLE else View.GONE
        binding.keyboardPanel.visibility = if (showKeyboardPanel) View.VISIBLE else View.GONE
        binding.gameControlsScroll.visibility = if (showGameControls) View.VISIBLE else View.GONE
        binding.statusPill.visibility = if (showPill) View.VISIBLE else View.GONE
        binding.gestureTip.visibility = if (showGestureTip) View.VISIBLE else View.GONE
        binding.gameGestureTip.visibility = if (showGameTip) View.VISIBLE else View.GONE
        binding.capBadge.visibility = if (showGameControls && pointerCaptureActive) View.VISIBLE else View.GONE
        // 游戏按键隐藏（打开侧边面板、断开等）时释放指针捕获，鼠标恢复正常操作
        if (!showGameControls) releaseGamePointerCapture()

        // 右侧图标栏选中态 + 蓝色短横线
        binding.railOperate.isSelected = panel == PANEL_OPERATE
        binding.railIndOperate.visibility = if (panel == PANEL_OPERATE) View.VISIBLE else View.INVISIBLE
        binding.railKeyboard.isSelected = panel == PANEL_KEYBOARD
        binding.railIndKeyboard.visibility = if (panel == PANEL_KEYBOARD) View.VISIBLE else View.INVISIBLE
        binding.railShortcuts.isSelected = panel == PANEL_SHORTCUTS
        binding.railIndShortcuts.visibility = if (panel == PANEL_SHORTCUTS) View.VISIBLE else View.INVISIBLE
        binding.railDisplay.isSelected = panel == PANEL_DISPLAY
        binding.railIndDisplay.visibility = if (panel == PANEL_DISPLAY) View.VISIBLE else View.INVISIBLE

        // 操作面板里的状态同步
        binding.btnTileGame.isSelected = gameMode
        binding.segTouch.isSelected = !gameMode
        binding.segPointer.isSelected = gameMode

        // 没有打开键盘面板时，让隐藏输入框保持焦点
        if (!showKeyboardPanel) focusRemoteKeyboard()
    }

    private fun dismissGestureTips() {
        tipDismissed = true
        prefs.edit().putBoolean(PREF_TIP_DISMISSED, true).apply()
        refreshUi()
    }

    /** 按当前清晰度和码率档位估算实际码率（与 agent.js 的缩放公式一致） */
    private fun estKbps(): Int {
        val quality = when {
            qualityWidth <= 1280 -> 55
            qualityWidth <= 1600 -> 62
            qualityWidth <= 1920 -> 70
            qualityWidth <= 2560 -> 76
            else -> 82
        }
        val factor = 0.5 + (quality - 40) / 100.0
        return Math.max(150, Math.round(bitrateKbps * factor).toInt())
    }

    private fun mbpsText(): String {
        val kbps = estKbps()
        return if (kbps >= 1000) String.format("%.1f Mbps", kbps / 1000.0) else "$kbps kbps"
    }

    /** 刷新状态胶囊/工具栏里的分辨率、码率文字 */
    private fun updatePillInfo() {
        val w = if (videoWidth > 0) videoWidth else qualityWidth
        val h = if (videoHeight > 0) videoHeight else (qualityWidth * 9 / 16)
        val res = "${w}×${h}"
        val rate = mbpsText()
        binding.tvPillRes.text = res
        binding.tvPillRate.text = rate
        refreshPill()
    }

    private fun refreshPill() {
        val v = if (pillExpanded) View.VISIBLE else View.GONE
        binding.pillSep1.visibility = v
        binding.tvPillRes.visibility = v
        binding.pillSep2.visibility = v
        binding.tvPillFps.visibility = v
        binding.tvPillRate.visibility = v
    }

    // ==================== 画面与手势 ====================

    /** 把屏幕触摸点换算成画面帧坐标，超出画面范围时返回 null */
    private fun toFrameCoords(x: Float, y: Float): Pair<Float, Float>? {
        val frameW: Int
        val frameH: Int
        if (isH264Mode) {
            frameW = videoWidth
            frameH = videoHeight
        } else {
            val bmp = currentBitmap ?: return null
            frameW = bmp.width
            frameH = bmp.height
        }
        if (frameW <= 0 || frameH <= 0) return null
        val vw = binding.screenContainer.width.toFloat()
        val vh = binding.screenContainer.height.toFloat()
        if (vw <= 0f || vh <= 0f) return null

        val scale = min(vw / frameW, vh / frameH)
        val drawW = frameW * scale
        val drawH = frameH * scale
        val left = (vw - drawW) / 2f
        val top = (vh - drawH) / 2f

        if (x < left || x > left + drawW || y < top || y > top + drawH) return null
        return Pair((x - left) / scale, (y - top) / scale)
    }

    /** 在画面上标出鼠标位置：系统截屏抓不到真实光标，只能自己画一个 */
    private fun updateCursorDot(viewX: Float, viewY: Float) {
        val dot = binding.cursorDot
        val density = resources.displayMetrics.density
        dot.visibility = View.VISIBLE
        dot.x = viewX - 2 * density
        dot.y = viewY - 1 * density
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val listener = View.OnTouchListener { _, event ->
            if (!isPaired) return@OnTouchListener false
            if (isPcMode) {
                if (gameMode) handleGameTouch(event) else handlePcTouch(event)
            } else {
                handlePhoneTouch(event)
            }
            true
        }
        binding.ivScreen.setOnTouchListener(listener)
        binding.tvScreen.setOnTouchListener(listener)
    }

    // ==================== 游戏模式 ====================

    private fun setupGameControls() {
        val keyButtons = mapOf(
            binding.btnGameW to 0x57,
            binding.btnGameA to 0x41,
            binding.btnGameS to 0x53,
            binding.btnGameD to 0x44,
            binding.btnGameShift to 0x10,
            binding.btnGameSpace to 0x20,
            binding.btnGameCtrl to 0x11,
            binding.btnGameQ to 0x51,
            binding.btnGameE to 0x45,
            binding.btnGameR to 0x52,
            binding.btnGameF to 0x46,
            binding.btnGame1 to 0x31,
            binding.btnGame2 to 0x32,
            binding.btnGame3 to 0x33,
            binding.btnGame4 to 0x34,
            binding.btnGameEsc to 0x1B,
            binding.btnGameTab to 0x09
        )
        keyButtons.forEach { (view, vk) ->
            gameButtonViews.add(view)
            view.setOnTouchListener { v, event -> handleGameKeyTouch(v, vk, event) }
        }
        listOf(binding.btnGameLmb, binding.btnGameRmb).forEach { gameButtonViews.add(it) }
        binding.btnGameLmb.setOnTouchListener { v, event -> handleGameMouseTouch(v, "left", event) }
        binding.btnGameRmb.setOnTouchListener { v, event -> handleGameMouseTouch(v, "right", event) }

        // 外接鼠标在游戏模式下的指针捕获事件（相对位移 + 按键 + 滚轮）
        val captureListener = View.OnCapturedPointerListener { _, event ->
            pointerCaptureActive = true
            binding.capBadge.visibility = View.VISIBLE
            handleCapturedPointer(event)
            true
        }
        binding.ivScreen.setOnCapturedPointerListener(captureListener)
        binding.tvScreen.setOnCapturedPointerListener(captureListener)
    }

    /** 请求指针捕获：成功后外接鼠标的位移直接以相对值到达，不再受平板屏幕边界限制（失败自动走悬停回退） */
    private fun requestGamePointerCapture() {
        if (!gameMode || pointerCaptureActive) return
        val now = System.currentTimeMillis()
        if (now - lastCaptureRequest < 500) return
        lastCaptureRequest = now
        val view = if (isH264Mode) binding.tvScreen else binding.ivScreen
        try {
            view.requestPointerCapture()
        } catch (e: Exception) {
            // 设备不支持时保持原有悬停相对移动
        }
    }

    private fun releaseCapturedButtons() {
        if (capturedButtonState == 0) return
        if ((capturedButtonState and MotionEvent.BUTTON_PRIMARY) != 0) {
            send(JSONObject().put("type", "mouse_up").put("button", "left"))
        }
        if ((capturedButtonState and MotionEvent.BUTTON_SECONDARY) != 0) {
            send(JSONObject().put("type", "mouse_up").put("button", "right"))
        }
        if ((capturedButtonState and MotionEvent.BUTTON_TERTIARY) != 0) {
            send(JSONObject().put("type", "mouse_up").put("button", "middle"))
        }
        capturedButtonState = 0
    }

    private fun releaseGamePointerCapture() {
        releaseCapturedButtons()
        if (!pointerCaptureActive) return
        pointerCaptureActive = false
        lastCaptureRequest = 0L
        try { binding.capBadge.visibility = View.GONE } catch (e: Exception) { /* 忽略 */ }
        try { binding.ivScreen.releasePointerCapture() } catch (e: Exception) { /* 忽略 */ }
        try { binding.tvScreen.releasePointerCapture() } catch (e: Exception) { /* 忽略 */ }
    }

    /** 指针捕获状态下的鼠标事件：x/y 为相对位移 */
    private fun handleCapturedPointer(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x * mouseSens
                val dy = event.y * mouseSens
                if (dx != 0f || dy != 0f) {
                    relAccumX += dx
                    relAccumY += dy
                    val now = System.currentTimeMillis()
                    if (now - lastRelSent >= 16) {
                        lastRelSent = now
                        flushRelMove()
                    }
                }
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendWheel((v * 120f).toInt())
            }
        }
        // 鼠标按键：比较 buttonState 变化，按下发 down、抬起发 up
        val state = event.buttonState
        if (state != capturedButtonState) {
            val changed = state xor capturedButtonState
            if ((changed and MotionEvent.BUTTON_PRIMARY) != 0) {
                val down = (state and MotionEvent.BUTTON_PRIMARY) != 0
                send(JSONObject().put("type", if (down) "mouse_down" else "mouse_up").put("button", "left"))
            }
            if ((changed and MotionEvent.BUTTON_SECONDARY) != 0) {
                val down = (state and MotionEvent.BUTTON_SECONDARY) != 0
                send(JSONObject().put("type", if (down) "mouse_down" else "mouse_up").put("button", "right"))
            }
            if ((changed and MotionEvent.BUTTON_TERTIARY) != 0) {
                val down = (state and MotionEvent.BUTTON_TERTIARY) != 0
                send(JSONObject().put("type", if (down) "mouse_down" else "mouse_up").put("button", "middle"))
            }
            capturedButtonState = state
        }
    }

    /** 虚拟按键：按下发 key down 并保持按下状态，松开/取消发 key up（游戏里就是持续移动→停止） */
    private fun handleGameKeyTouch(view: View, vk: Int, event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.isSelected = true
                sendGameKey(vk, true)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.isSelected = false
                sendGameKey(vk, false)
                true
            }
            else -> true
        }
    }

    private fun handleGameMouseTouch(view: View, button: String, event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.isSelected = true
                heldGameMouse.add(button)
                send(JSONObject().put("type", "mouse_down").put("button", button))
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.isSelected = false
                heldGameMouse.remove(button)
                send(JSONObject().put("type", "mouse_up").put("button", button))
                true
            }
            else -> true
        }
    }

    private fun sendGameKey(vk: Int, down: Boolean) {
        if (down) heldGameKeys.add(vk) else heldGameKeys.remove(vk)
        send(JSONObject().put("type", "key").put("vk", vk)
            .put("action", if (down) "down" else "up"))
    }

    /**
     * 游戏模式触摸：按下瞬间就发左键按下（零延迟点击/开火），拖动=相对鼠标移动，松开=左键抬起；
     * 双指=滚轮（同时撤掉左键）；右键用屏幕下方的"右键"虚拟键
     */
    private fun handleGameTouch(event: MotionEvent) {
        if (suppressTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                suppressTouch = false
            }
            return
        }
        val isMouse = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (sidePanel != PANEL_NONE) {
                    suppressTouch = true
                    closeSidePanel()
                    return
                }
                downX = event.x
                downY = event.y
                lastRelX = event.x
                lastRelY = event.y
                lastRelSent = 0L
                relAccumX = 0f
                relAccumY = 0f
                multiTouch = false
                wheelAcc = 0f
                if (isMouse) requestGamePointerCapture()
                if (isMouse && event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) {
                    send(JSONObject().put("type", "mouse_click").put("button", "right"))
                    dragging = false
                    return
                }
                // 按下瞬间就发左键按下：不再等手指抬起，点击/开火没有额外延迟
                dragging = true
                send(JSONObject().put("type", "mouse_down").put("button", "left"))
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 双指滚轮：撤掉第一根手指发出的左键，避免误触
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up").put("button", "left"))
                }
                multiTouch = true
                if (event.pointerCount >= 2) {
                    lastTwoFingerY = (event.getY(0) + event.getY(1)) / 2f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val centerY = (event.getY(0) + event.getY(1)) / 2f
                    wheelAcc += lastTwoFingerY - centerY
                    lastTwoFingerY = centerY
                    val step = resources.displayMetrics.density * 30f
                    while (abs(wheelAcc) >= step) {
                        sendWheel(if (wheelAcc > 0) 120 else -120)
                        wheelAcc -= if (wheelAcc > 0) step else -step
                    }
                    return
                }
                if (multiTouch) return
                val dx = (event.x - lastRelX) * mouseSens
                val dy = (event.y - lastRelY) * mouseSens
                lastRelX = event.x
                lastRelY = event.y
                if (dx != 0f || dy != 0f) {
                    relAccumX += dx
                    relAccumY += dy
                    val now = System.currentTimeMillis()
                    if (now - lastRelSent >= 16) {
                        lastRelSent = now
                        flushRelMove()
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                flushRelMove()
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up").put("button", "left"))
                }
                multiTouch = false
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 多指操作剩余手指抬起时不做额外动作
            }

            MotionEvent.ACTION_CANCEL -> {
                relAccumX = 0f
                relAccumY = 0f
                multiTouch = false
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up").put("button", "left"))
                }
            }
        }
    }

    private fun flushRelMove() {
        val sx = relAccumX.toInt()
        val sy = relAccumY.toInt()
        if (sx != 0 || sy != 0) {
            relAccumX -= sx
            relAccumY -= sy
            send(JSONObject().put("type", "mouse_move_rel").put("dx", sx).put("dy", sy))
        }
    }

    private fun handlePcTouch(event: MotionEvent) {
        if (suppressTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                suppressTouch = false
            }
            return
        }
        // 外接鼠标按住就是按下左键；手指触摸则根据有没有拖动自动判断点击还是拖拽
        val isMouse = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 侧边面板展开时，点画面这一下只用来收起面板
                if (sidePanel != PANEL_NONE) {
                    suppressTouch = true
                    closeSidePanel()
                    return
                }

                val p = toFrameCoords(event.x, event.y) ?: return
                downX = p.first
                downY = p.second
                downTime = System.currentTimeMillis()
                moved = false
                longPressed = false
                dragging = false
                multiTouch = false
                wheelAcc = 0f

                // 外接鼠标右键
                if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) {
                    sendMouseClick(p.first, p.second, "right")
                    longPressed = true
                    return
                }

                updateCursorDot(event.x, event.y)

                if (isMouse) {
                    // 鼠标：按下即按住左键，松手才释放，天然就是拖拽
                    dragging = true
                    cursorX = p.first
                    cursorY = p.second
                    send(JSONObject().put("type", "mouse_down")
                        .put("x", p.first).put("y", p.second).put("button", "left"))
                } else {
                    // 手指：先把指针挪过去，是否真的按下取决于后面有没有拖动
                    sendMouseMove(p.first, p.second)
                    binding.ivScreen.postDelayed(longPressRunnable, LONG_PRESS_MS)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                moved = true
                multiTouch = true
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", cursorX).put("y", cursorY).put("button", "left"))
                }
                if (event.pointerCount >= 2) {
                    lastTwoFingerY = (event.getY(0) + event.getY(1)) / 2f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    val centerY = (event.getY(0) + event.getY(1)) / 2f
                    wheelAcc += lastTwoFingerY - centerY
                    lastTwoFingerY = centerY
                    val step = resources.displayMetrics.density * 30f
                    while (abs(wheelAcc) >= step) {
                        sendWheel(if (wheelAcc > 0) 120 else -120)
                        wheelAcc -= if (wheelAcc > 0) step else -step
                    }
                    return
                }

                if (longPressed) return
                val p = toFrameCoords(event.x, event.y) ?: return

                if (!moved) {
                    val slop = TAP_SLOP_DP * resources.displayMetrics.density
                    if (abs(p.first - downX) > slop || abs(p.second - downY) > slop) {
                        moved = true
                        binding.ivScreen.removeCallbacks(longPressRunnable)
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastMoveSent >= 16) {
                    lastMoveSent = now
                    updateCursorDot(event.x, event.y)
                    // 手指开始拖动时补一个按下，这样后面的移动就是拖拽而不是单纯移指针
                    if (!isMouse && moved && !dragging) {
                        dragging = true
                        send(JSONObject().put("type", "mouse_down")
                            .put("x", downX).put("y", downY).put("button", "left"))
                    }
                    sendMouseMove(p.first, p.second)
                }
            }

            MotionEvent.ACTION_UP -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)

                if (longPressed) {
                    longPressed = false
                    multiTouch = false
                    return
                }

                val p = toFrameCoords(event.x, event.y)
                // 即使手指已经移出画面，也必须把左键抬起，否则远端会一直拖拽
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", p?.first ?: cursorX)
                        .put("y", p?.second ?: cursorY)
                        .put("button", "left"))
                } else if (!multiTouch && p != null) {
                    // 全程没拖动、也没双指操作，才算一次点击
                    sendMouseClick(p.first, p.second, "left")
                }
                multiTouch = false
            }

            MotionEvent.ACTION_POINTER_UP -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", cursorX).put("y", cursorY).put("button", "left"))
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                if (dragging) {
                    dragging = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", cursorX).put("y", cursorY).put("button", "left"))
                }
                multiTouch = false
                longPressed = false
            }
        }
    }

    private fun handlePhoneTouch(event: MotionEvent) {
        if (suppressTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                suppressTouch = false
            }
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (sidePanel != PANEL_NONE) {
                    suppressTouch = true
                    closeSidePanel()
                    return
                }
                val p = toFrameCoords(event.x, event.y) ?: return
                downX = p.first
                downY = p.second
                downTime = System.currentTimeMillis()
                moved = false
                lastMoveSent = System.currentTimeMillis()
            }
            MotionEvent.ACTION_MOVE -> {
                val now = System.currentTimeMillis()
                if (now - lastMoveSent < 16) return
                lastMoveSent = now
                val p = toFrameCoords(event.x, event.y) ?: return
                send(JSONObject().put("type", "swipe_move").put("x", p.first).put("y", p.second))
            }
            MotionEvent.ACTION_UP -> {
                val p = toFrameCoords(event.x, event.y) ?: return
                val dx = p.first - downX
                val dy = p.second - downY
                if (dx * dx + dy * dy < 400f) {
                    send(JSONObject().put("type", "tap").put("x", p.first).put("y", p.second))
                } else {
                    send(JSONObject()
                        .put("type", "swipe")
                        .put("x1", downX).put("y1", downY)
                        .put("x2", p.first).put("y2", p.second)
                        .put("duration", System.currentTimeMillis() - downTime))
                }
            }
            else -> Unit
        }
    }

    // ==================== 外接鼠标 ====================

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isPaired || !isPcMode) return super.onGenericMotionEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE -> {
                if (gameMode) {
                    // 优先申请指针捕获（成功后可无限转动视角）；未捕获时退回用悬停位置差算相对位移
                    requestGamePointerCapture()
                    val dx = ((event.x - lastRelX) * mouseSens).coerceIn(-150f, 150f)
                    val dy = ((event.y - lastRelY) * mouseSens).coerceIn(-150f, 150f)
                    lastRelX = event.x
                    lastRelY = event.y
                    if (dx != 0f || dy != 0f) {
                        relAccumX += dx
                        relAccumY += dy
                        val now = System.currentTimeMillis()
                        if (now - lastRelSent >= 16) {
                            lastRelSent = now
                            flushRelMove()
                        }
                    }
                    return true
                }
                val p = toFrameCoords(event.x, event.y) ?: return true
                updateCursorDot(event.x, event.y)
                val now = System.currentTimeMillis()
                if (now - lastMoveSent >= 16) {
                    lastMoveSent = now
                    sendMouseMove(p.first, p.second)
                }
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sendWheel(if (v > 0) 120 else -120)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    // ==================== 外接键盘 ====================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!isPaired) return super.dispatchKeyEvent(event)

        // 游戏模式（且没打开键盘面板打字时）：物理键盘按键直接按真实 VK 发送，
        // 按住=持续按下、松开=抬起；普通模式仍走输入法打字。
        if (gameMode && binding.keyboardPanel.visibility != View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
            val vk = gameVkFromKeyCode(event.keyCode)
            if (vk != null) {
                sendGameKey(vk, event.action == KeyEvent.ACTION_DOWN)
                return true
            }
        }

        // 输入法必须有获得焦点的编辑框才能组词：面板里的输入框或常驻隐藏输入框。
        // 拿到焦点后，中文由输入法组词上屏，再由 commitText 转发到电脑。
        val editor = when {
            binding.keyboardPanel.visibility == View.VISIBLE && binding.etKeyboard.hasFocus() ->
                binding.etKeyboard
            binding.etHiddenInput.hasFocus() -> binding.etHiddenInput
            else -> null
        }
        if (editor != null) {
            // Shift 留给输入法切换中英文，不能直接转发到电脑
            val aloneShift = event.keyCode == KeyEvent.KEYCODE_SHIFT_LEFT
                || event.keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT
            // 拼音还在组词时，回车/退格/方向键要留给输入法选词
            if (!editor.isComposing() && !aloneShift && forwardMappedKey(event)) return true
            return super.dispatchKeyEvent(event)
        }

        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
        if (forwardMappedKey(event)) return true

        // 普通可打印字符：外接物理键盘直接发到远程
        if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val text = keyToText(event)
            if (text != null) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    sendText(text)
                }
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    /** 游戏模式下把 Android 键码映射成 Windows 虚拟键码（VK） */
    private fun gameVkFromKeyCode(keyCode: Int): Int? {
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return 0x41 + (keyCode - KeyEvent.KEYCODE_A)
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            return 0x30 + (keyCode - KeyEvent.KEYCODE_0)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> 0x20
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
            KeyEvent.KEYCODE_DEL -> 0x08
            KeyEvent.KEYCODE_TAB -> 0x09
            KeyEvent.KEYCODE_ESCAPE -> 0x1B
            KeyEvent.KEYCODE_DPAD_UP -> 0x26
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> 0x10
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> 0x11
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> 0x12
            else -> null
        }
    }

    /** 转发功能键和 Ctrl/Alt 组合键，已处理返回 true */
    private fun forwardMappedKey(event: KeyEvent): Boolean {
        val mapped = PHYSICAL_KEY_MAP[event.keyCode]
        if (mapped != null) {
            sendKeyEvent(mapped, event.action == KeyEvent.ACTION_DOWN)
            return true
        }

        // Ctrl / Alt 组合键：按虚拟键码发送，才能组成 Ctrl+C 这类快捷键
        if ((event.isCtrlPressed || event.isAltPressed) &&
            event.keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
        ) {
            val vk = 'A'.code + (event.keyCode - KeyEvent.KEYCODE_A)
            send(JSONObject().put("type", "key").put("vk", vk)
                .put("action", if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"))
            return true
        }
        return false
    }

    /**
     * 取出按键对应的文字：先让系统给（能正确处理 Shift、符号和输入法），
     * 有些外接键盘没有字符映射表，getUnicodeChar 会返回 0，这时按物理键位兜底。
     */
    private fun keyToText(event: KeyEvent): String? {
        val chars = event.characters
        if (!chars.isNullOrEmpty()) return chars
        val code = event.unicodeChar
        if (code != 0) return String(Character.toChars(code))
        return fallbackChar(event.keyCode, event.isShiftPressed)
    }

    private fun fallbackChar(keyCode: Int, shift: Boolean): String? {
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            val c = 'a'.code + (keyCode - KeyEvent.KEYCODE_A)
            return String(Character.toChars(if (shift) c - 32 else c))
        }
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            val digit = keyCode - KeyEvent.KEYCODE_0
            return if (shift) ")!@#$%^&*(".substring(digit, digit + 1) else digit.toString()
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> " "
            KeyEvent.KEYCODE_PERIOD -> if (shift) ">" else "."
            KeyEvent.KEYCODE_COMMA -> if (shift) "<" else ","
            KeyEvent.KEYCODE_SLASH -> if (shift) "?" else "/"
            KeyEvent.KEYCODE_SEMICOLON -> if (shift) ":" else ";"
            KeyEvent.KEYCODE_APOSTROPHE -> if (shift) "\"" else "'"
            KeyEvent.KEYCODE_LEFT_BRACKET -> if (shift) "{" else "["
            KeyEvent.KEYCODE_RIGHT_BRACKET -> if (shift) "}" else "]"
            KeyEvent.KEYCODE_BACKSLASH -> if (shift) "|" else "\\"
            KeyEvent.KEYCODE_GRAVE -> if (shift) "~" else "`"
            KeyEvent.KEYCODE_MINUS -> if (shift) "_" else "-"
            KeyEvent.KEYCODE_EQUALS -> if (shift) "+" else "="
            else -> null
        }
    }

    private fun sendKeyEvent(key: String, down: Boolean) {
        send(JSONObject().put("type", "key").put("key", key)
            .put("action", if (down) "down" else "up"))
    }

    // ==================== 指令发送 ====================

    /** 永久链接申请期间暂停发送操作指令，等对方确认 */
    private fun send(cmd: JSONObject) {
        if (linkPending) return
        socket.send(cmd)
    }

    private fun sendMouseMove(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        send(JSONObject().put("type", "mouse_move").put("x", x).put("y", y))
    }

    private fun sendMouseClick(x: Float, y: Float, button: String) {
        // 万一左键还处在按下状态，先补一个抬起，避免这次点击被当成拖拽
        if (dragging) {
            dragging = false
            send(JSONObject().put("type", "mouse_up")
                .put("x", cursorX).put("y", cursorY).put("button", "left"))
        }
        cursorX = x
        cursorY = y
        send(JSONObject().put("type", "mouse_click").put("x", x).put("y", y).put("button", button))
    }

    private fun sendWheel(delta: Int) {
        send(JSONObject().put("type", "wheel").put("delta", delta))
    }

    private fun sendKey(key: String) {
        sendKeyEvent(key, true)
        sendKeyEvent(key, false)
    }

    private fun sendText(text: String) {
        send(JSONObject().put("type", "type").put("text", text))
    }

    private fun qualityLevel(): Int = when {
        qualityWidth <= 1280 -> 55
        qualityWidth <= 1600 -> 62
        qualityWidth <= 1920 -> 70
        qualityWidth <= 2560 -> 76
        else -> 82
    }

    /** 把当前画质设置发给被控端 */
    private fun sendQualitySettings() {
        send(JSONObject()
            .put("type", "settings")
            .put("maxWidth", qualityWidth)
            .put("quality", qualityLevel())
            .put("fps", qualityFps)
            .put("bitrate", bitrateKbps))
    }

    // ==================== 画面与输入设置面板 ====================

    private fun setupSettingsPanel() {
        val widthViews = mapOf(
            1280 to binding.opt1280,
            1600 to binding.opt1600,
            1920 to binding.opt1920,
            2560 to binding.opt2560,
            3840 to binding.opt3840
        )
        widthViews.forEach { (width, view) ->
            view.setOnClickListener {
                qualityWidth = width
                prefs.edit().putInt(PREF_WIDTH, width).apply()
                refreshQualityUi()
                if (isPaired) sendQualitySettings()
            }
        }

        // 帧率 1~60（30 推荐，60 对设备解码要求更高）
        binding.seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                qualityFps = progress + 1
                binding.tvFpsValue.text = "$qualityFps 帧/秒"
                if (fromUser) {
                    prefs.edit().putInt(PREF_FPS, qualityFps).apply()
                    updatePillInfo()
                    if (isPaired) sendQualitySettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.edit().putInt(PREF_FPS, qualityFps).apply()
            }
        })

        // 码率上限档位
        val bitrateViews = mapOf(
            3000 to binding.optBr3000,
            6000 to binding.optBr6000,
            10000 to binding.optBr10000,
            15000 to binding.optBr15000
        )
        bitrateViews.forEach { (kbps, view) ->
            view.setOnClickListener {
                bitrateKbps = kbps
                prefs.edit().putInt(PREF_BITRATE, kbps).apply()
                refreshQualityUi()
                if (isPaired) sendQualitySettings()
            }
        }

        // 鼠标灵敏度 0.5x ~ 3.0x（步进 0.1）：操作面板和显示面板各有一个滑块，保持同步
        bindSensSeek(binding.seekSens)
        bindSensSeek(binding.seekSensDisplay)

        binding.optGame.setOnCheckedChangeListener { _, checked ->
            if (gameMode == checked) return@setOnCheckedChangeListener
            setGameMode(checked)
        }

        binding.segTouch.setOnClickListener { setGameMode(false) }
        binding.segPointer.setOnClickListener { setGameMode(true) }

        binding.switchVirtualKeys.setOnCheckedChangeListener { _, checked ->
            if (showVirtualKeys == checked) return@setOnCheckedChangeListener
            showVirtualKeys = checked
            prefs.edit().putBoolean(PREF_VIRTUAL_KEYS, showVirtualKeys).apply()
            refreshUi()
        }

        refreshQualityUi()
        refreshGameModeUi()
    }

    private fun bindSensSeek(view: SeekBar) {
        view.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                mouseSens = 0.5f + progress * 0.1f
                prefs.edit().putFloat(PREF_SENS, mouseSens).apply()
                refreshSensUi(seekBar)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun refreshSensUi(except: SeekBar? = null) {
        val progress = Math.round((mouseSens - 0.5f) * 10f).coerceIn(0, 25)
        if (except !== binding.seekSens) binding.seekSens.progress = progress
        if (except !== binding.seekSensDisplay) binding.seekSensDisplay.progress = progress
        val text = String.format("%.1fx", mouseSens)
        binding.tvSensValue.text = text
        binding.tvSensValueDisplay.text = text
    }

    private fun setGameMode(enabled: Boolean) {
        if (gameMode == enabled) return
        gameMode = enabled
        prefs.edit().putBoolean(PREF_GAME_MODE, gameMode).apply()
        if (gameMode) {
            // 开启游戏模式后收起侧边栏，直接看到虚拟按键和画面
            sidePanel = PANEL_NONE
            toast("游戏模式已开启：按下=左键、拖动=视角、底部虚拟按键")
        } else {
            toast("游戏模式已关闭")
        }
        refreshGameModeUi()
    }

    private fun refreshGameModeUi() {
        binding.optGame.isChecked = gameMode
        binding.switchVirtualKeys.isChecked = showVirtualKeys
        binding.btnTileGame.isSelected = gameMode
        binding.segTouch.isSelected = !gameMode
        binding.segPointer.isSelected = gameMode
        refreshUi()
    }

    private fun refreshQualityUi() {
        binding.opt1280.isSelected = qualityWidth == 1280
        binding.opt1600.isSelected = qualityWidth == 1600
        binding.opt1920.isSelected = qualityWidth == 1920
        binding.opt2560.isSelected = qualityWidth == 2560
        binding.opt3840.isSelected = qualityWidth == 3840
        binding.tvQualityValue.text = when (qualityWidth) {
            1280 -> "流畅 1280"
            1600 -> "标清 1600"
            1920 -> "高清 1920"
            2560 -> "超清 2560"
            else -> "原画 3840"
        }

        binding.seekFps.progress = (qualityFps - 1).coerceIn(0, 59)
        binding.tvFpsValue.text = "$qualityFps 帧/秒"

        binding.optBr3000.isSelected = bitrateKbps == 3000
        binding.optBr6000.isSelected = bitrateKbps == 6000
        binding.optBr10000.isSelected = bitrateKbps == 10000
        binding.optBr15000.isSelected = bitrateKbps == 15000
        binding.tvBitrateValue.text = String.format("%.0f Mbps", bitrateKbps / 1000.0)

        refreshSensUi()

        val summary = "当前：${qualityWidth} × ${qualityWidth * 9 / 16} · ${qualityFps}fps · 码率上限 ${mbpsText()}"
        binding.tvSettingsSummary.text = summary
        updatePillInfo()
    }

    // ==================== 右侧边栏 ====================

    private fun setupSidebar() {
        binding.railHandle.setOnClickListener { openSidePanel(PANEL_OPERATE) }
        binding.railOperate.setOnClickListener { toggleSidePanel(PANEL_OPERATE) }
        binding.railKeyboard.setOnClickListener { toggleSidePanel(PANEL_KEYBOARD) }
        binding.railShortcuts.setOnClickListener { toggleSidePanel(PANEL_SHORTCUTS) }
        binding.railDisplay.setOnClickListener { toggleSidePanel(PANEL_DISPLAY) }
        binding.railDisconnect.setOnClickListener { finish() }

        binding.btnTileExit.setOnClickListener { finish() }
        binding.btnTileKeyboard.setOnClickListener { openSidePanel(PANEL_KEYBOARD) }
        binding.btnTileShortcuts.setOnClickListener { openSidePanel(PANEL_SHORTCUTS) }
        binding.btnTileGame.setOnClickListener { setGameMode(!gameMode) }
        binding.btnTileDisplay.setOnClickListener { openSidePanel(PANEL_DISPLAY) }

        binding.rowDisplay.setOnClickListener { openSidePanel(PANEL_DISPLAY) }
        binding.rowSecurity.setOnClickListener { requestPermanentLink() }
        binding.rowDevice.setOnClickListener { openSidePanel(PANEL_DISPLAY) }
        binding.rowMore.setOnClickListener { showAboutDialog() }
        binding.rowShortcuts.setOnClickListener { openSidePanel(PANEL_SHORTCUTS) }

        binding.btnDisplayClose.setOnClickListener {
            if (sidePanel == PANEL_DISPLAY) closeSidePanel()
        }
        binding.btnKeyboardHeaderClose.setOnClickListener {
            if (sidePanel == PANEL_KEYBOARD) closeSidePanel()
        }
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(this, R.style.ConfirmDialogTheme)
            .setTitle("更多")
            .setMessage("远程控制 · 侧边栏版\n低延迟画面 · 完整键鼠 · 游戏模式\n\n连接后可通过「安全」申请永久链接，之后免输入配对码直连。")
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun openSidePanel(panel: Int) {
        if (!isPaired) return
        if (panel == PANEL_KEYBOARD) {
            sidePanel = PANEL_KEYBOARD
            refreshUi()
            binding.etKeyboard.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(binding.etKeyboard, InputMethodManager.SHOW_IMPLICIT)
            return
        }
        if (sidePanel == PANEL_KEYBOARD) clearKeyboardInput()
        sidePanel = panel
        refreshUi()
    }

    private fun toggleSidePanel(panel: Int) {
        if (sidePanel == panel) closeSidePanel() else openSidePanel(panel)
    }

    private fun closeSidePanel() {
        if (sidePanel == PANEL_NONE) return
        val wasKeyboard = sidePanel == PANEL_KEYBOARD
        sidePanel = PANEL_NONE
        if (wasKeyboard) clearKeyboardInput()
        refreshUi()
    }

    private fun clearKeyboardInput() {
        binding.etKeyboard.setText("")
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etKeyboard.windowToken, 0)
    }

    // ==================== 操作按钮 ====================

    private fun applyModeToToolBar() {
        val pcButtons = listOf(
            binding.btnRight, binding.btnWheelUp, binding.btnWheelDown,
            binding.btnEsc, binding.btnEnter, binding.btnModCtrl, binding.btnModAlt
        )
        val phoneButtons = listOf(binding.btnBack, binding.btnHome, binding.btnRecents)

        pcButtons.forEach { it.visibility = if (isPcMode) View.VISIBLE else View.GONE }
        phoneButtons.forEach { it.visibility = if (isPcMode) View.GONE else View.VISIBLE }
        if (!isPcMode && sidePanel == PANEL_KEYBOARD) {
            sidePanel = PANEL_NONE
        }
    }

    private fun setupToolButtons() {
        binding.btnRight.setOnClickListener {
            sendMouseClick(cursorX, cursorY, "right")
        }

        binding.btnWheelUp.setOnClickListener { sendWheel(120) }
        binding.btnWheelDown.setOnClickListener { sendWheel(-120) }
        binding.btnEsc.setOnClickListener { sendKey("Escape") }
        binding.btnEnter.setOnClickListener { sendKey("Enter") }

        binding.btnModCtrl.setOnClickListener {
            ctrlHeld = !ctrlHeld
            binding.btnModCtrl.isSelected = ctrlHeld
            sendKeyEvent("Control", ctrlHeld)
        }

        binding.btnModAlt.setOnClickListener {
            altHeld = !altHeld
            binding.btnModAlt.isSelected = altHeld
            sendKeyEvent("Alt", altHeld)
        }

        binding.btnBack.setOnClickListener {
            send(JSONObject().put("type", "keyevent").put("action", "back"))
        }
        binding.btnHome.setOnClickListener {
            send(JSONObject().put("type", "keyevent").put("action", "home"))
        }
        binding.btnRecents.setOnClickListener {
            send(JSONObject().put("type", "keyevent").put("action", "recents"))
        }

        binding.btnKeyboardClose.setOnClickListener { hideKeyboardPanel() }
        binding.btnShortcutsClose.setOnClickListener { showShortcuts(false) }

        // 键盘面板顶部操作
        binding.btnKbSend.setOnClickListener { sendKey("Enter") }
        binding.btnKbClear.setOnClickListener { binding.etKeyboard.text?.clear() }

        // 键盘面板快捷按键行（单击发送对应按键）
        val quickKeys = mapOf(
            binding.btnQkEsc to "Escape",
            binding.btnQkTab to "Tab",
            binding.btnQkEnter to "Enter",
            binding.btnQkBackspace to "Backspace",
            binding.btnQkUp to "ArrowUp",
            binding.btnQkDown to "ArrowDown",
            binding.btnQkLeft to "ArrowLeft",
            binding.btnQkRight to "ArrowRight"
        )
        quickKeys.forEach { (view, key) ->
            view.setOnClickListener { sendKey(key) }
        }
    }

    // ==================== 预制快捷指令 ====================

    private data class ShortcutItem(val label: String, val combo: String, val vks: IntArray, val icon: Int)

    private val shortcutItems = listOf(
        ShortcutItem("复制", "Ctrl+C", intArrayOf(0x11, 0x43), R.drawable.ic_copy),
        ShortcutItem("粘贴", "Ctrl+V", intArrayOf(0x11, 0x56), R.drawable.ic_clipboard),
        ShortcutItem("剪切", "Ctrl+X", intArrayOf(0x11, 0x58), R.drawable.ic_scissors),
        ShortcutItem("撤销", "Ctrl+Z", intArrayOf(0x11, 0x5A), R.drawable.ic_undo),
        ShortcutItem("全选", "Ctrl+A", intArrayOf(0x11, 0x41), R.drawable.ic_check),
        ShortcutItem("保存", "Ctrl+S", intArrayOf(0x11, 0x53), R.drawable.ic_save),
        ShortcutItem("查找", "Ctrl+F", intArrayOf(0x11, 0x46), R.drawable.ic_search),
        ShortcutItem("刷新", "F5", intArrayOf(0x74), R.drawable.ic_refresh),
        ShortcutItem("切窗口", "Alt+Tab", intArrayOf(0x12, 0x09), R.drawable.ic_layers),
        ShortcutItem("显示桌面", "Win+D", intArrayOf(0x5B, 0x44), R.drawable.ic_window),
        ShortcutItem("任务管理", "Ctrl+Shift+Esc", intArrayOf(0x11, 0x10, 0x1B), R.drawable.ic_cpu),
        ShortcutItem("关闭窗口", "Alt+F4", intArrayOf(0x12, 0x73), R.drawable.ic_x)
    )

    private fun setupShortcuts() {
        val container = binding.shortcutContainer
        container.removeAllViews()
        // 侧边栏 2 列 × 6 行卡片
        shortcutItems.chunked(2).forEach { rowItems ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(7) }
            }
            rowItems.forEachIndexed { index, item ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_side_card)
                    setPadding(dp(9), dp(8), dp(9), dp(9))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { if (index == 0) marginEnd = dp(7) }
                    isClickable = true
                    isFocusable = true
                }
                val top = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(ImageView(this).apply {
                    setImageResource(item.icon)
                    imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#9CC0FF"))
                    layoutParams = LinearLayout.LayoutParams(dp(14), dp(14))
                })
                top.addView(TextView(this).apply {
                    text = item.label
                    setTextColor(Color.parseColor("#F0F1F4"))
                    textSize = 11.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(dp(6), 0, 0, 0)
                    maxLines = 1
                })
                card.addView(top)

                val keys = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                }
                item.combo.split("+").forEach { k ->
                    keys.addView(TextView(this).apply {
                        text = k.trim()
                        setTextColor(Color.parseColor("#DDDEE5"))
                        textSize = 9.5f
                        typeface = android.graphics.Typeface.MONOSPACE
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                        background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_keychip)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(4) }
                    })
                }
                card.addView(keys)

                card.setOnClickListener { sendKeyCombo(*item.vks) }
                row.addView(card)
            }
            container.addView(row)
        }
    }

    private fun sendKeyCombo(vararg vks: Int) {
        vks.forEach { vk ->
            send(JSONObject().put("type", "key").put("vk", vk).put("action", "down"))
        }
        vks.reversed().forEach { vk ->
            send(JSONObject().put("type", "key").put("vk", vk).put("action", "up"))
        }
    }

    private fun showShortcuts(show: Boolean) {
        if (show) {
            openSidePanel(PANEL_SHORTCUTS)
        } else if (sidePanel == PANEL_SHORTCUTS) {
            closeSidePanel()
        }
    }

    private fun releaseHeldKeys() {
        binding.ivScreen.removeCallbacks(longPressRunnable)
        longPressed = false
        multiTouch = false
        if (dragging) {
            send(JSONObject().put("type", "mouse_up")
                .put("x", cursorX).put("y", cursorY).put("button", "left"))
            dragging = false
        }
        if (ctrlHeld) {
            sendKeyEvent("Control", false)
            ctrlHeld = false
        }
        if (altHeld) {
            sendKeyEvent("Alt", false)
            altHeld = false
        }
        binding.btnModCtrl.isSelected = false
        binding.btnModAlt.isSelected = false

        // 松开游戏模式按住中的按键/鼠标键，避免断开或切后台后远端一直走/一直按住
        if (heldGameKeys.isNotEmpty()) {
            heldGameKeys.toList().forEach { vk ->
                send(JSONObject().put("type", "key").put("vk", vk).put("action", "up"))
            }
            heldGameKeys.clear()
        }
        if (heldGameMouse.isNotEmpty()) {
            heldGameMouse.toList().forEach { button ->
                send(JSONObject().put("type", "mouse_up").put("button", button))
            }
            heldGameMouse.clear()
        }
        gameButtonViews.forEach { it.isSelected = false }
        relAccumX = 0f
        relAccumY = 0f
        releaseGamePointerCapture()
    }

    // ==================== 键盘输入 ====================

    private fun showKeyboardPanel() {
        openSidePanel(PANEL_KEYBOARD)
    }

    private fun hideKeyboardPanel() {
        if (sidePanel == PANEL_KEYBOARD) closeSidePanel()
    }

    private fun setupKeyboard() {
        // 输入法上屏（含中文）的文字直接发到远程；拼音组合阶段不发送
        val commit: (String) -> Unit = { text -> sendText(text) }
        val deleteBackward: (Int) -> Unit = { count ->
            repeat(count) { sendKey("Backspace") }
        }
        val specialKey: (String, Boolean) -> Unit = { key, down -> sendKeyEvent(key, down) }

        binding.etKeyboard.onCommitText = commit
        binding.etKeyboard.onDeleteBackward = deleteBackward
        binding.etKeyboard.onSpecialKey = specialKey

        // 隐藏输入框：不打开面板时，外接键盘的中文也要经过输入法组词
        binding.etHiddenInput.onCommitText = commit
        binding.etHiddenInput.onDeleteBackward = deleteBackward
        binding.etHiddenInput.onSpecialKey = specialKey
    }

    /**
     * 让隐藏输入框保持焦点，输入法才能收到外接键盘的按键并组词。
     * 只有焦点还不够：输入法必须被真正激活并建立 InputConnection，
     * 否则按键会被输入框直接插入（英文能出，中文永远出不来）。
     */
    @Suppress("DEPRECATION")
    private fun focusRemoteKeyboard() {
        if (!isPaired) return
        if (binding.keyboardPanel.visibility == View.VISIBLE) return
        if (!binding.etHiddenInput.hasFocus()) {
            binding.etHiddenInput.requestFocus()
        }

        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val hasHardKeyboard = resources.configuration.keyboard != Configuration.KEYBOARD_NOKEYS
        if (!hasHardKeyboard) {
            // 触摸设备：隐藏输入框只负责占位，绝不能自己弹软键盘
            binding.etHiddenInput.showSoftInputOnFocus = false
            return
        }

        binding.etHiddenInput.showSoftInputOnFocus = true
        if (imm.isActive(binding.etHiddenInput)) return
        if (imeForceScheduled) return

        // 先正常请求；系统因为接了物理键盘可能不弹界面，这时输入法也没真正激活，
        // 再强制激活一次，否则中文永远组不了词（英文会被输入框直接插入）。
        imm.showSoftInput(binding.etHiddenInput, InputMethodManager.SHOW_IMPLICIT)
        imeForceScheduled = true
        binding.etHiddenInput.postDelayed({
            imeForceScheduled = false
            if (!isPaired || binding.keyboardPanel.visibility == View.VISIBLE) return@postDelayed
            if (imm.isActive(binding.etHiddenInput)) return@postDelayed
            imm.showSoftInput(binding.etHiddenInput, InputMethodManager.SHOW_FORCED)
        }, 500)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 蓝牙键盘接入/断开后重新决定输入法策略
        binding.etHiddenInput.post { focusRemoteKeyboard() }
    }

    /** 连接期间持有唤醒锁，避免平板熄屏后网络被冻结导致掉线 */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remotecontrol:control").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "释放唤醒锁失败: ${e.message}")
        }
        wakeLock = null
    }

    // ==================== 永久链接 ====================

    private fun controllerName(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    private fun ensureControllerId(): String {
        val saved = prefs.getString(PREF_CONTROLLER_ID, null)
        if (!saved.isNullOrEmpty()) return saved
        val id = "android-c-" + java.util.UUID.randomUUID().toString()
        prefs.edit().putString(PREF_CONTROLLER_ID, id).apply()
        return id
    }

    /** 把当前连着的设备加成永久链接 */
    private fun requestPermanentLink() {
        if (!isPaired) {
            toast("先连接上设备，再建立永久链接")
            return
        }
        if (linkPending) return
        if (!socket.isConnected()) {
            toast("连接已断开，等重连成功后再试")
            return
        }

        socket.send(JSONObject()
            .put("type", "link_request")
            .put("controllerName", controllerName()))
        linkPending = true
        if (sidePanel != PANEL_NONE) closeSidePanel()
        binding.linkPendingPanel.visibility = View.VISIBLE
        refreshUi()
    }

    private fun startLinkConnect(link: LinkDevice) {
        // 卡片可能来自之前用过的另一台服务器，必须用保存绑定时的地址
        val targetUrl = link.serverUrl.ifBlank { serverUrl }
        if (targetUrl.isBlank()) {
            toast("服务器地址为空，请返回首页填写")
            return
        }
        serverUrl = targetUrl
        binding.tvServerHint.text = serverUrl
        currentDeviceId = link.deviceId
        currentLink = link
        binding.tvConnectStatus.text = "正在通过永久链接连接「${link.deviceName}」……"
        binding.btnConnect.isEnabled = false
        socket.connectLink(serverUrl, link.token, link.deviceId, controllerId, controllerName())
    }

    override fun onLinkWaiting() {
        runOnUiThread {
            linkPending = true
            binding.linkPendingPanel.visibility = View.VISIBLE
        }
    }

    override fun onLinkCreated(deviceId: String, token: String, deviceName: String) {
        runOnUiThread {
            linkPending = false
            binding.linkPendingPanel.visibility = View.GONE
            if (deviceId.isNotEmpty() && token.isNotEmpty()) {
                val name = deviceName.ifEmpty { binding.tvPillDevice.text.toString() }
                val link = LinkDevice(deviceId, name, token, serverUrl)
                saveLink(link)
                currentDeviceId = deviceId
                currentLink = link
                socket.usePermanentLink(token, deviceId, controllerId, controllerName())
                renderMyDevices()
            }
            toast("永久链接已建立，以后可直接连接")
        }
    }

    override fun onLinkFailed(message: String) {
        runOnUiThread {
            linkPending = false
            binding.linkPendingPanel.visibility = View.GONE
            toast(message)
        }
    }

    override fun onLinkRevoked() {
        runOnUiThread {
            if (currentDeviceId.isNotEmpty()) {
                links.removeAll { it.deviceId == currentDeviceId }
                saveLinks()
                renderMyDevices()
                currentLink = null
            }
            toast("永久链接已解除")
        }
    }

    private fun confirmUnbind(link: LinkDevice) {
        AlertDialog.Builder(this, R.style.ConfirmDialogTheme)
            .setTitle("解除永久链接")
            .setMessage("解除后，连接「${link.deviceName}」需要重新输入配对码。")
            .setPositiveButton("解除") { _, _ ->
                if (isPaired && currentDeviceId == link.deviceId) {
                    links.removeAll { it.deviceId == link.deviceId }
                    saveLinks()
                    renderMyDevices()
                    socket.send(JSONObject().put("type", "link_revoke"))
                    if (currentLink?.deviceId == link.deviceId) currentLink = null
                    toast("已解除")
                    return@setPositiveButton
                }

                // 设备离线或正在控制其他设备时，用独立连接让旧 token 在服务端失效
                val targetUrl = link.serverUrl.ifBlank { serverUrl }
                if (targetUrl.isBlank()) {
                    toast("服务器地址为空，无法解绑")
                    return@setPositiveButton
                }
                toast("正在解除永久链接……")
                ControllerWebSocket(this).revokePermanentLink(
                    targetUrl, link.token, link.deviceId
                ) { success, message ->
                    if (isDestroyed) return@revokePermanentLink
                    if (success) {
                        links.removeAll { it.deviceId == link.deviceId }
                        saveLinks()
                        renderMyDevices()
                        if (currentLink?.deviceId == link.deviceId) currentLink = null
                    }
                    toast(message)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderMyDevices() {
        val container = binding.myDevices
        container.removeAllViews()
        val hasLinks = links.isNotEmpty()
        binding.tvMyDevices.visibility = if (hasLinks) View.VISIBLE else View.GONE
        binding.myDevices.visibility = if (hasLinks) View.VISIBLE else View.GONE
        binding.tvOrCode.text = if (hasLinks) "或输入 6 位配对码" else "输入 6 位配对码"
        links.forEachIndexed { index, link -> container.addView(buildDeviceCard(link, index == 0)) }
    }

    private fun buildDeviceCard(link: LinkDevice, selected: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(11), dp(13), dp(11))
            background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_dev_row)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            isClickable = true
            isFocusable = true
            isSelected = selected
        }
        val avatar = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_icon_box)
        }
        avatar.addView(ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
            setImageResource(R.drawable.ic_monitor)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#ECECF0"))
        })
        card.addView(avatar)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = link.deviceName.ifEmpty { "已链接设备" }
            setTextColor(Color.parseColor("#F3F4F6"))
            textSize = 13.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = "已链接 · 点击直连"
            setTextColor(Color.parseColor("#A0A1AA"))
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
        })
        card.addView(texts)

        card.addView(TextView(this).apply {
            text = "直连"
            setTextColor(Color.parseColor("#9CC0FF"))
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(6), dp(13), dp(6))
            background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_tool_button)
        })
        card.setOnClickListener { startLinkConnect(link) }
        card.setOnLongClickListener { confirmUnbind(link); true }
        return card
    }

    /** 连接页 6 格配对码：输入框内容同步显示到格子里 */
    private fun setupConnectOtp() {
        val cells = listOf(
            binding.otp1, binding.otp2, binding.otp3,
            binding.otp4, binding.otp5, binding.otp6
        )
        binding.etCode.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                val text = s?.toString().orEmpty().filter { it.isDigit() }.take(6)
                cells.forEachIndexed { i, cell ->
                    cell.text = if (i < text.length) text[i].toString() else ""
                    cell.isSelected = i == text.length
                }
            }
        })
    }

    private fun loadLinks() {
        links.clear()
        val raw = prefs.getString(PREF_LINKS, null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val deviceId = o.optString("deviceId", "")
                val token = o.optString("token", "")
                if (deviceId.isEmpty() || token.isEmpty()) continue
                links.add(LinkDevice(
                    deviceId,
                    o.optString("deviceName", ""),
                    token,
                    o.optString("serverUrl", serverUrl)
                ))
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取永久链接失败: ${e.message}")
        }
    }

    private fun saveLink(link: LinkDevice) {
        links.removeAll { it.deviceId == link.deviceId }
        links.add(0, link)
        saveLinks()
    }

    private fun saveLinks() {
        val arr = JSONArray()
        links.forEach { link ->
            arr.put(JSONObject().apply {
                put("deviceId", link.deviceId)
                put("deviceName", link.deviceName)
                put("token", link.token)
                put("serverUrl", link.serverUrl)
            })
        }
        prefs.edit().putString(PREF_LINKS, arr.toString()).apply()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ==================== 系统 UI ====================

    private fun setupImeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.keyboardPanel) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val base = (10 * resources.displayMetrics.density).toInt()
            view.setPadding(base, base, base, base + ime.bottom)
            insets
        }
    }

    private fun hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun toast(msg: String) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
}
