package com.remotecontrol

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.remotecontrol.databinding.ActivityControllerBinding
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
    private val socket = ControllerWebSocket(this)
    private val prefs by lazy { getSharedPreferences("remote_control", MODE_PRIVATE) }

    // 画面解码
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val frameLock = Any()
    private var pendingFrame: ByteArray? = null
    private val decoding = AtomicBoolean(false)
    private var currentBitmap: Bitmap? = null

    // 状态
    private var serverUrl = ""
    private var isPcMode = false
    private var isPaired = false
    private var toolBarVisible = true
    private var settingsVisible = false

    // 画质设置
    private var qualityWidth = 1920
    private var qualityFps = 20

    // 触摸状态
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var longPressed = false
    private var lastMoveSent = 0L
    private var wheelAcc = 0f
    private var lastTwoFingerY = 0f

    // 鼠标位置（画面坐标）
    private var cursorX = 0f
    private var cursorY = 0f

    private var leftHeld = false
    private var ctrlHeld = false
    private var altHeld = false

    // 拖拽模式：点「拖拽」后，下一次在画面上滑动就是按住左键拖动
    private var dragMode = false
    private var dragActive = false

    // FPS 统计
    private var frameCount = 0
    private val fpsRunnable = object : Runnable {
        override fun run() {
            binding.tvFps.text = "$frameCount FPS"
            frameCount = 0
            binding.tvFps.postDelayed(this, 1000)
        }
    }

    private val longPressRunnable = Runnable {
        if (!moved && isPcMode) {
            longPressed = true
            sendMouseClick(downX, downY, "right")
            binding.ivScreen.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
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
        qualityFps = prefs.getInt(PREF_FPS, 20)

        socket.listener = this

        binding.btnConnect.setOnClickListener { startConnect() }
        binding.btnCancel.setOnClickListener { finish() }
        binding.btnDisconnect.setOnClickListener { finish() }
        binding.fab.setOnClickListener {
            toolBarVisible = true
            refreshUi()
        }

        setupGestures()
        setupToolButtons()
        setupKeyboard()
        setupSettingsPanel()
        setupImeInsets()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseHeldKeys()
        socket.disconnect()
        decodeExecutor.shutdownNow()
        binding.tvFps.removeCallbacks(fpsRunnable)
        binding.ivScreen.removeCallbacks(longPressRunnable)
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

        binding.btnConnect.isEnabled = false
        binding.tvConnectStatus.text = "正在连接服务器……"
        socket.connect(serverUrl, code)
    }

    override fun onRegistered() {
        runOnUiThread { binding.tvConnectStatus.text = "已连接服务器，正在配对……" }
    }

    override fun onStatus(message: String) {
        runOnUiThread {
            if (!isPaired) binding.tvConnectStatus.text = message
        }
    }

    override fun onPaired(deviceInfo: JSONObject) {
        runOnUiThread {
            isPaired = true
            isPcMode = deviceInfo.optString("platform") == "windows"
            val name = deviceInfo.optString("model").ifEmpty {
                if (isPcMode) "Windows 电脑" else "Android 设备"
            }
            binding.tvDeviceName.text = name

            binding.connectPanel.visibility = View.GONE
            binding.ivScreen.visibility = View.VISIBLE
            toolBarVisible = false
            settingsVisible = false
            applyModeToToolBar()
            refreshUi()

            binding.tvFps.post(fpsRunnable)
            // 把用户选好的画质下发给被控端
            sendQualitySettings()
            // 电脑模式先把光标摆在画面中心，让用户知道指针在哪
            if (isPcMode) {
                binding.ivScreen.post {
                    updateCursorDot(binding.ivScreen.width / 2f, binding.ivScreen.height / 2f)
                }
            }
        }
    }

    override fun onFrame(jpeg: ByteArray) {
        synchronized(frameLock) {
            pendingFrame = jpeg
            if (decoding.get()) return
            decoding.set(true)
        }

        decodeExecutor.execute {
            while (true) {
                val data = synchronized(frameLock) {
                    val f = pendingFrame
                    pendingFrame = null
                    if (f == null) {
                        decoding.set(false)
                        null
                    } else {
                        f
                    }
                } ?: break

                val bmp = try {
                    BitmapFactory.decodeByteArray(data, 0, data.size)
                } catch (e: Exception) {
                    Log.w(TAG, "解码失败: ${e.message}")
                    null
                }
                if (bmp != null) {
                    runOnUiThread {
                        binding.ivScreen.setImageBitmap(bmp)
                        currentBitmap = bmp
                        frameCount++
                    }
                }
            }
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
            isPaired = false
            binding.tvConnectStatus.text = reason
            binding.btnConnect.isEnabled = true
            resetToConnectPanel()
            toast(reason)
        }
    }

    private fun resetToConnectPanel() {
        releaseHeldKeys()
        binding.connectPanel.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        toolBarVisible = false
        settingsVisible = false
        dragMode = false
        dragActive = false
        binding.btnLeft.isSelected = false
        binding.cursorDot.visibility = View.GONE
        binding.ivScreen.setImageDrawable(null)
        currentBitmap?.recycle()
        currentBitmap = null
        binding.tvFps.removeCallbacks(fpsRunnable)
        refreshUi()
    }

    /** 统一控制悬浮球、工具栏、键盘、设置面板的显示关系 */
    private fun refreshUi() {
        val keyboardShowing = binding.keyboardPanel.visibility == View.VISIBLE
        val showSettings = settingsVisible
        val showToolBar = toolBarVisible && !showSettings && !keyboardShowing
        val showFab = isPaired && !toolBarVisible && !showSettings && !keyboardShowing

        binding.settingsPanel.visibility = if (showSettings) View.VISIBLE else View.GONE
        binding.toolBar.visibility = if (showToolBar) View.VISIBLE else View.GONE
        binding.fab.visibility = if (showFab) View.VISIBLE else View.GONE
    }

    // ==================== 画面与手势 ====================

    /** 把屏幕触摸点换算成画面帧坐标，超出画面范围时返回 null */
    private fun toFrameCoords(x: Float, y: Float): Pair<Float, Float>? {
        val bmp = currentBitmap ?: return null
        val vw = binding.ivScreen.width.toFloat()
        val vh = binding.ivScreen.height.toFloat()
        if (vw <= 0f || vh <= 0f) return null

        val scale = min(vw / bmp.width, vh / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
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
        binding.ivScreen.setOnTouchListener { _, event ->
            if (!isPaired) return@setOnTouchListener false
            if (isPcMode) handlePcTouch(event) else handlePhoneTouch(event)
            true
        }
    }

    private fun handlePcTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 工具栏展开时，这一下只用来收起工具栏
                if (toolBarVisible) {
                    toolBarVisible = false
                    refreshUi()
                    return
                }

                val p = toFrameCoords(event.x, event.y) ?: return

                // 拖拽模式：直接按下左键，后续移动即为拖动
                if (dragMode) {
                    dragActive = true
                    cursorX = p.first
                    cursorY = p.second
                    updateCursorDot(event.x, event.y)
                    send(JSONObject().put("type", "mouse_down")
                        .put("x", p.first).put("y", p.second).put("button", "left"))
                    return
                }

                // 外接鼠标右键按下时直接发右键
                if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) {
                    sendMouseClick(p.first, p.second, "right")
                    longPressed = true
                    return
                }

                downX = p.first
                downY = p.second
                downTime = System.currentTimeMillis()
                moved = false
                longPressed = false
                wheelAcc = 0f
                binding.ivScreen.postDelayed(longPressRunnable, LONG_PRESS_MS)
                updateCursorDot(event.x, event.y)
                sendMouseMove(p.first, p.second)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                moved = true
                if (event.pointerCount >= 2) {
                    lastTwoFingerY = (event.getY(0) + event.getY(1)) / 2f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragActive) {
                    val p = toFrameCoords(event.x, event.y) ?: return
                    updateCursorDot(event.x, event.y)
                    sendMouseMove(p.first, p.second)
                    return
                }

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
                updateCursorDot(event.x, event.y)
                val slop = TAP_SLOP_DP * resources.displayMetrics.density
                if (abs(p.first - downX) > slop || abs(p.second - downY) > slop) {
                    moved = true
                    binding.ivScreen.removeCallbacks(longPressRunnable)
                }
                val now = System.currentTimeMillis()
                if (now - lastMoveSent >= 40) {
                    lastMoveSent = now
                    sendMouseMove(p.first, p.second)
                }
            }

            MotionEvent.ACTION_UP -> {
                if (dragActive) {
                    dragActive = false
                    dragMode = false
                    binding.btnLeft.isSelected = false
                    val p = toFrameCoords(event.x, event.y) ?: return
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", p.first).put("y", p.second).put("button", "left"))
                    return
                }

                binding.ivScreen.removeCallbacks(longPressRunnable)
                if (longPressed) {
                    longPressed = false
                    return
                }
                if (moved) return
                val p = toFrameCoords(event.x, event.y) ?: return
                sendMouseClick(p.first, p.second, "left")
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                if (dragActive) {
                    dragActive = false
                    dragMode = false
                    binding.btnLeft.isSelected = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", cursorX).put("y", cursorY).put("button", "left"))
                }
            }
        }
    }

    private fun handlePhoneTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (toolBarVisible) {
                    toolBarVisible = false
                    refreshUi()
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
                if (now - lastMoveSent < 50) return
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
                val p = toFrameCoords(event.x, event.y) ?: return true
                updateCursorDot(event.x, event.y)
                val now = System.currentTimeMillis()
                if (now - lastMoveSent >= 30) {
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
        // 输入框聚焦时保持正常输入行为
        if (binding.etKeyboard.hasFocus()) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true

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

        // 普通可打印字符
        if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            val ch = event.unicodeChar
            if (ch != 0) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    sendText(String(Character.toChars(ch)))
                }
                return true
            }
        }

        return super.dispatchKeyEvent(event)
    }

    private fun sendKeyEvent(key: String, down: Boolean) {
        send(JSONObject().put("type", "key").put("key", key)
            .put("action", if (down) "down" else "up"))
    }

    // ==================== 指令发送 ====================

    private fun send(cmd: JSONObject) = socket.send(cmd)

    private fun sendMouseMove(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        send(JSONObject().put("type", "mouse_move").put("x", x).put("y", y))
    }

    private fun sendMouseClick(x: Float, y: Float, button: String) {
        // 如果左键还处于按下状态，先补一个抬起，否则点击会被系统当成拖拽
        if (leftHeld) {
            leftHeld = false
            binding.btnLeft.isSelected = false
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

    /** 把当前画质设置发给被控端 */
    private fun sendQualitySettings() {
        val quality = when {
            qualityWidth <= 1280 -> 55
            qualityWidth <= 1600 -> 62
            qualityWidth <= 1920 -> 70
            else -> 75
        }
        send(JSONObject()
            .put("type", "settings")
            .put("maxWidth", qualityWidth)
            .put("quality", quality)
            .put("fps", qualityFps))
    }

    // ==================== 画质设置面板 ====================

    private fun setupSettingsPanel() {
        binding.btnSettings.setOnClickListener { showSettings(true) }
        binding.btnSettingsClose.setOnClickListener { showSettings(false) }

        val widthViews = mapOf(
            1280 to binding.opt1280,
            1600 to binding.opt1600,
            1920 to binding.opt1920,
            2560 to binding.opt2560
        )
        widthViews.forEach { (width, view) ->
            view.setOnClickListener {
                qualityWidth = width
                prefs.edit().putInt(PREF_WIDTH, width).apply()
                refreshQualityUi()
                if (isPaired) sendQualitySettings()
            }
        }

        val fpsViews = mapOf(
            15 to binding.optFps15,
            20 to binding.optFps20,
            25 to binding.optFps25,
            30 to binding.optFps30
        )
        fpsViews.forEach { (fps, view) ->
            view.setOnClickListener {
                qualityFps = fps
                prefs.edit().putInt(PREF_FPS, fps).apply()
                refreshQualityUi()
                if (isPaired) sendQualitySettings()
            }
        }

        refreshQualityUi()
    }

    private fun refreshQualityUi() {
        binding.opt1280.isSelected = qualityWidth == 1280
        binding.opt1600.isSelected = qualityWidth == 1600
        binding.opt1920.isSelected = qualityWidth == 1920
        binding.opt2560.isSelected = qualityWidth == 2560

        binding.optFps15.isSelected = qualityFps == 15
        binding.optFps20.isSelected = qualityFps == 20
        binding.optFps25.isSelected = qualityFps == 25
        binding.optFps30.isSelected = qualityFps == 30
    }

    private fun showSettings(show: Boolean) {
        settingsVisible = show
        refreshUi()
    }

    // ==================== 工具栏 ====================

    private fun applyModeToToolBar() {
        val pcButtons = listOf(
            binding.btnLeft, binding.btnRight, binding.btnWheelUp, binding.btnWheelDown,
            binding.btnKeyboard, binding.btnEsc, binding.btnEnter,
            binding.btnModCtrl, binding.btnModAlt
        )
        val phoneButtons = listOf(binding.btnBack, binding.btnHome, binding.btnRecents)

        pcButtons.forEach { it.visibility = if (isPcMode) View.VISIBLE else View.GONE }
        phoneButtons.forEach { it.visibility = if (isPcMode) View.GONE else View.VISIBLE }
        if (!isPcMode) binding.keyboardPanel.visibility = View.GONE
    }

    private fun setupToolButtons() {
        // 拖拽：点一下进入拖拽模式，之后在画面上滑动即为按住左键拖动
        binding.btnLeft.setOnClickListener {
            dragMode = true
            dragActive = false
            binding.btnLeft.isSelected = true
            toolBarVisible = false
            refreshUi()
            toast("现在在画面上拖动就能拖拽窗口")
        }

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

        binding.btnKeyboard.setOnClickListener { showKeyboardPanel() }
        binding.btnKeyboardClose.setOnClickListener { hideKeyboardPanel() }
    }

    private fun releaseHeldKeys() {
        if (leftHeld) {
            send(JSONObject().put("type", "mouse_up")
                .put("x", cursorX).put("y", cursorY).put("button", "left"))
            leftHeld = false
        }
        if (ctrlHeld) {
            sendKeyEvent("Control", false)
            ctrlHeld = false
        }
        if (altHeld) {
            sendKeyEvent("Alt", false)
            altHeld = false
        }
    }

    // ==================== 键盘输入 ====================

    private fun showKeyboardPanel() {
        binding.keyboardPanel.visibility = View.VISIBLE
        refreshUi()
        binding.etKeyboard.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(binding.etKeyboard, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboardPanel() {
        binding.keyboardPanel.visibility = View.GONE
        binding.etKeyboard.setText("")
        toolBarVisible = false
        refreshUi()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(binding.etKeyboard.windowToken, 0)
    }

    private fun setupKeyboard() {
        binding.btnKbSend.setOnClickListener {
            val text = binding.etKeyboard.text.toString()
            if (text.isNotEmpty()) {
                sendText(text)
                binding.etKeyboard.setText("")
            }
        }

        binding.btnKbBackspace.setOnClickListener { sendKey("Backspace") }

        // 外接物理键盘在输入框里按回车等同于点发送
        binding.etKeyboard.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ENTER) {
                binding.btnKbSend.performClick()
                true
            } else {
                false
            }
        }
    }

    // ==================== 系统 UI ====================

    private fun setupImeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.keyboardPanel) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val base = (8 * resources.displayMetrics.density).toInt()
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
