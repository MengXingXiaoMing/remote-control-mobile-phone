package com.remotecontrol

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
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
        private const val PREF_CONTROLLER_ID = "controller_id"
        private const val PREF_LINKS = "link_devices"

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

    // 永久链接
    private var linkPending = false
    private var controllerId = ""
    private val links = mutableListOf<LinkDevice>()

    private data class LinkDevice(
        val deviceId: String,
        val deviceName: String,
        val token: String,
        val serverUrl: String
    )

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

    private var ctrlHeld = false
    private var altHeld = false

    // 左键是否处于按下中（鼠标按住，或手指拖动中）
    private var dragging = false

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
        qualityFps = prefs.getInt(PREF_FPS, 20).coerceIn(1, 30)

        socket.listener = this

        controllerId = ensureControllerId()
        loadLinks()
        renderMyDevices()

        binding.btnConnect.setOnClickListener { startConnect() }
        binding.btnCancel.setOnClickListener { finish() }
        binding.btnDisconnect.setOnClickListener { finish() }
        binding.btnLink.setOnClickListener { requestPermanentLink() }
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
        socket.listener = null
        socket.disconnect()
        decodeExecutor.shutdownNow()
        binding.tvFps.removeCallbacks(fpsRunnable)
        binding.ivScreen.removeCallbacks(longPressRunnable)
    }

    override fun onResume() {
        super.onResume()
        // 挂后台回来时连接可能已经被系统断掉了，立刻补一次重连
        socket.ensureConnected()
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
            isPaired = true
            binding.tvReconnect.visibility = View.GONE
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

    override fun onScreenLockChanged(locked: Boolean) {
        runOnUiThread {
            binding.lockTip.visibility = if (locked && isPaired) View.VISIBLE else View.GONE
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
            isPaired = false
            binding.tvConnectStatus.text = reason
            binding.btnConnect.isEnabled = true
            linkPending = false
            binding.linkPendingPanel.visibility = View.GONE
            binding.tvReconnect.visibility = View.GONE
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

    /** 被控设备掉线：连接不关，等它重新上线后自动接回 */
    override fun onDeviceLost(message: String) {
        runOnUiThread {
            isPaired = false
            releaseHeldKeys()
            resetToConnectPanel()
            binding.tvConnectStatus.text = message
            binding.btnConnect.isEnabled = false
            binding.tvReconnect.visibility = View.GONE
        }
    }

    private fun resetToConnectPanel() {
        releaseHeldKeys()
        binding.connectPanel.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        toolBarVisible = false
        settingsVisible = false
        dragging = false
        binding.cursorDot.visibility = View.GONE
        binding.lockTip.visibility = View.GONE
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
        // 外接鼠标按住就是按下左键；手指触摸则根据有没有拖动自动判断点击还是拖拽
        val isMouse = (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 工具栏展开时，这一下只用来收起工具栏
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
                longPressed = false
                dragging = false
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
                if (now - lastMoveSent >= 40) {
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
                    return
                }

                val p = toFrameCoords(event.x, event.y) ?: return

                if (dragging) {
                    // 松开就结束拖拽
                    dragging = false
                    send(JSONObject().put("type", "mouse_up")
                        .put("x", p.first).put("y", p.second).put("button", "left"))
                } else {
                    // 全程没拖动过，算一次点击
                    sendMouseClick(p.first, p.second, "left")
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                binding.ivScreen.removeCallbacks(longPressRunnable)
                if (dragging) {
                    dragging = false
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
        // 软键盘在输入框聚焦时交给输入法；外接物理键盘始终转发到远程
        val isPhysical = event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD
        if (!isPhysical && binding.etKeyboard.hasFocus()) return super.dispatchKeyEvent(event)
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

    /** 把当前画质设置发给被控端 */
    private fun sendQualitySettings() {
        val quality = when {
            qualityWidth <= 1280 -> 55
            qualityWidth <= 1600 -> 62
            qualityWidth <= 1920 -> 70
            qualityWidth <= 2560 -> 76
            else -> 82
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

        // 帧率用滑块自由调节 1~30，网速慢就调低
        binding.seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                qualityFps = progress + 1
                binding.tvFpsValue.text = "$qualityFps 帧/秒"
                if (fromUser) {
                    prefs.edit().putInt(PREF_FPS, qualityFps).apply()
                    if (isPaired) sendQualitySettings()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.edit().putInt(PREF_FPS, qualityFps).apply()
            }
        })

        refreshQualityUi()
    }

    private fun refreshQualityUi() {
        binding.opt1280.isSelected = qualityWidth == 1280
        binding.opt1600.isSelected = qualityWidth == 1600
        binding.opt1920.isSelected = qualityWidth == 1920
        binding.opt2560.isSelected = qualityWidth == 2560
        binding.opt3840.isSelected = qualityWidth == 3840

        binding.seekFps.progress = qualityFps - 1
        binding.tvFpsValue.text = "$qualityFps 帧/秒"
    }

    private fun showSettings(show: Boolean) {
        settingsVisible = show
        refreshUi()
    }

    // ==================== 工具栏 ====================

    private fun applyModeToToolBar() {
        val pcButtons = listOf(
            binding.btnRight, binding.btnWheelUp, binding.btnWheelDown,
            binding.btnKeyboard, binding.btnEsc, binding.btnEnter,
            binding.btnModCtrl, binding.btnModAlt
        )
        val phoneButtons = listOf(binding.btnBack, binding.btnHome, binding.btnRecents)

        pcButtons.forEach { it.visibility = if (isPcMode) View.VISIBLE else View.GONE }
        phoneButtons.forEach { it.visibility = if (isPcMode) View.GONE else View.VISIBLE }
        if (!isPcMode) binding.keyboardPanel.visibility = View.GONE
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

        binding.btnKeyboard.setOnClickListener { showKeyboardPanel() }
        binding.btnKeyboardClose.setOnClickListener { hideKeyboardPanel() }
    }

    private fun releaseHeldKeys() {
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
        // 输入法上屏（含中文）的文字直接发到远程；拼音组合阶段不发送
        binding.etKeyboard.onCommitText = { text -> sendText(text) }
        binding.etKeyboard.onDeleteBackward = { count ->
            repeat(count) { sendKey("Backspace") }
        }
        binding.etKeyboard.onSpecialKey = { key, down -> sendKeyEvent(key, down) }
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

        socket.send(JSONObject()
            .put("type", "link_request")
            .put("controllerName", controllerName()))
        linkPending = true
        toolBarVisible = false
        settingsVisible = false
        binding.linkPendingPanel.visibility = View.VISIBLE
        refreshUi()
    }

    private fun startLinkConnect(link: LinkDevice) {
        if (serverUrl.isBlank()) {
            toast("服务器地址为空，请返回首页填写")
            return
        }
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
                val name = deviceName.ifEmpty { binding.tvDeviceName.text.toString() }
                saveLink(LinkDevice(deviceId, name, token, serverUrl))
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
        runOnUiThread { toast("永久链接已解除") }
    }

    private fun confirmUnbind(link: LinkDevice) {
        AlertDialog.Builder(this, R.style.ConfirmDialogTheme)
            .setTitle("解除永久链接")
            .setMessage("解除后，连接「${link.deviceName}」需要重新输入配对码。")
            .setPositiveButton("解除") { _, _ ->
                links.removeAll { it.deviceId == link.deviceId }
                saveLinks()
                renderMyDevices()
                if (isPaired) socket.send(JSONObject().put("type", "link_revoke"))
                toast("已解除")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderMyDevices() {
        val container = binding.myDevices
        container.removeAllViews()
        val hasLinks = links.isNotEmpty()
        binding.tvMyDevices.visibility = if (hasLinks) View.VISIBLE else View.GONE
        binding.myDevicesScroll.visibility = if (hasLinks) View.VISIBLE else View.GONE
        links.forEach { container.addView(buildDeviceChip(it)) }
    }

    private fun buildDeviceChip(link: LinkDevice): View {
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = ContextCompat.getDrawable(this@ControllerActivity, R.drawable.bg_tool_button)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            isClickable = true
            isFocusable = true
        }
        chip.addView(TextView(this).apply {
            text = link.deviceName.ifEmpty { "已链接设备" }
            setTextColor(Color.parseColor("#E6EDF3"))
            textSize = 14f
        })
        chip.addView(TextView(this).apply {
            text = "永久链接"
            setTextColor(Color.parseColor("#58A6FF"))
            textSize = 11f
            setPadding(0, dp(2), 0, 0)
        })
        chip.setOnClickListener { startLinkConnect(link) }
        chip.setOnLongClickListener { confirmUnbind(link); true }
        return chip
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
