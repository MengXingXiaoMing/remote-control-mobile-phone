package com.remotecontrol

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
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
 * 控制端界面：全屏显示被控设备画面，通过手势和工具栏操作远程设备。
 * 连接电脑时自动切换为鼠标键盘模式，连接手机时为触摸模式。
 */
class ControllerActivity : AppCompatActivity(), ControllerWebSocket.Listener {

    companion object {
        private const val TAG = "ControllerActivity"
        const val EXTRA_SERVER_URL = "extra_server_url"
        private const val LONG_PRESS_MS = 600L
        private const val TAP_SLOP_DP = 12f
    }

    private lateinit var binding: ActivityControllerBinding
    private val socket = ControllerWebSocket(this)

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

    // 触摸状态
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var longPressed = false
    private var lastMoveSent = 0L
    private var wheelAcc = 0f
    private var lastTwoFingerY = 0f

    // 鼠标位置（帧坐标）
    private var cursorX = 0f
    private var cursorY = 0f

    private var leftHeld = false
    private var ctrlHeld = false
    private var altHeld = false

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

        socket.listener = this

        binding.btnConnect.setOnClickListener { startConnect() }
        binding.btnCancel.setOnClickListener { finish() }
        binding.btnDisconnect.setOnClickListener { finish() }
        binding.btnBarToggle.setOnClickListener { toggleToolBar() }

        setupGestures()
        setupToolButtons()
        setupKeyboard()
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
            binding.topBar.visibility = View.VISIBLE
            binding.toolBar.visibility = View.VISIBLE
            applyModeToToolBar()

            binding.tvFps.post(fpsRunnable)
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
            if (isPaired) {
                binding.tvConnectStatus.text = reason
                binding.tvConnectStatus.visibility = View.VISIBLE
                isPaired = false
            } else {
                binding.tvConnectStatus.text = reason
            }
            binding.btnConnect.isEnabled = true
            resetToConnectPanel()
            toast(reason)
        }
    }

    private fun resetToConnectPanel() {
        releaseHeldKeys()
        binding.connectPanel.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        binding.topBar.visibility = View.GONE
        binding.toolBar.visibility = View.GONE
        binding.keyboardPanel.visibility = View.GONE
        binding.ivScreen.setImageDrawable(null)
        currentBitmap?.recycle()
        currentBitmap = null
        binding.tvFps.removeCallbacks(fpsRunnable)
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
                val p = toFrameCoords(event.x, event.y) ?: return
                downX = p.first
                downY = p.second
                downTime = System.currentTimeMillis()
                moved = false
                longPressed = false
                wheelAcc = 0f
                binding.ivScreen.postDelayed(longPressRunnable, LONG_PRESS_MS)
                sendMouseMove(p.first, p.second)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 双指：滚动模式，取消长按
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
            }
        }
    }

    private fun handlePhoneTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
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

    // ==================== 指令发送 ====================

    private fun send(cmd: JSONObject) = socket.send(cmd)

    private fun sendMouseMove(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        send(JSONObject().put("type", "mouse_move").put("x", x).put("y", y))
    }

    private fun sendMouseClick(x: Float, y: Float, button: String) {
        cursorX = x
        cursorY = y
        send(JSONObject().put("type", "mouse_click").put("x", x).put("y", y).put("button", button))
    }

    private fun sendWheel(delta: Int) {
        send(JSONObject().put("type", "wheel").put("delta", delta))
    }

    private fun sendKey(key: String) {
        send(JSONObject().put("type", "key").put("key", key).put("action", "down"))
        send(JSONObject().put("type", "key").put("key", key).put("action", "up"))
    }

    private fun sendText(text: String) {
        send(JSONObject().put("type", "type").put("text", text))
    }

    // ==================== 工具栏 ====================

    private fun applyModeToToolBar() {
        val pcButtons = listOf(
            binding.btnLeft, binding.btnRight, binding.btnWheelUp, binding.btnWheelDown,
            binding.btnKeyboard, binding.btnEsc, binding.btnEnter, binding.btnModCtrl, binding.btnModAlt
        )
        val phoneButtons = listOf(binding.btnBack, binding.btnHome, binding.btnRecents)

        pcButtons.forEach { it.visibility = if (isPcMode) View.VISIBLE else View.GONE }
        phoneButtons.forEach { it.visibility = if (isPcMode) View.GONE else View.VISIBLE }

        binding.btnKeyboard.visibility = if (isPcMode) View.VISIBLE else View.GONE
        if (!isPcMode) binding.keyboardPanel.visibility = View.GONE
    }

    private fun toggleToolBar() {
        toolBarVisible = !toolBarVisible
        binding.toolBar.visibility = if (toolBarVisible) View.VISIBLE else View.GONE
        binding.btnBarToggle.text = if (toolBarVisible) "隐藏" else "工具栏"
    }

    private fun setupToolButtons() {
        binding.btnLeft.setOnClickListener {
            leftHeld = !leftHeld
            setButtonActive(binding.btnLeft, leftHeld)
            if (leftHeld) {
                send(JSONObject().put("type", "mouse_down")
                    .put("x", cursorX).put("y", cursorY).put("button", "left"))
            } else {
                send(JSONObject().put("type", "mouse_up")
                    .put("x", cursorX).put("y", cursorY).put("button", "left"))
            }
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
            setButtonActive(binding.btnModCtrl, ctrlHeld)
            send(JSONObject().put("type", "key").put("key", "Control")
                .put("action", if (ctrlHeld) "down" else "up"))
        }

        binding.btnModAlt.setOnClickListener {
            altHeld = !altHeld
            setButtonActive(binding.btnModAlt, altHeld)
            send(JSONObject().put("type", "key").put("key", "Alt")
                .put("action", if (altHeld) "down" else "up"))
        }

        // 手机模式按键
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

    private fun setButtonActive(button: android.widget.Button, active: Boolean) {
        button.setBackgroundResource(
            if (active) R.drawable.btn_primary_bg else R.drawable.btn_secondary_bg
        )
    }

    private fun releaseHeldKeys() {
        if (leftHeld) {
            send(JSONObject().put("type", "mouse_up")
                .put("x", cursorX).put("y", cursorY).put("button", "left"))
            leftHeld = false
        }
        if (ctrlHeld) {
            send(JSONObject().put("type", "key").put("key", "Control").put("action", "up"))
            ctrlHeld = false
        }
        if (altHeld) {
            send(JSONObject().put("type", "key").put("key", "Alt").put("action", "up"))
            altHeld = false
        }
    }

    // ==================== 键盘输入 ====================

    private fun showKeyboardPanel() {
        binding.keyboardPanel.visibility = View.VISIBLE
        binding.etKeyboard.requestFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(binding.etKeyboard, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboardPanel() {
        binding.keyboardPanel.visibility = View.GONE
        binding.etKeyboard.setText("")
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

        binding.btnKbBackspace.setOnClickListener {
            sendKey("Backspace")
        }

        // 外接物理键盘按回车等同于点发送
        binding.etKeyboard.setOnKeyListener { _, keyCode, event ->
            if (event.action == android.view.KeyEvent.ACTION_DOWN &&
                keyCode == android.view.KeyEvent.KEYCODE_ENTER
            ) {
                binding.btnKbSend.performClick()
                true
            } else {
                false
            }
        }
    }

    // ==================== 系统 UI ====================

    /** 软键盘弹出时把输入栏顶到键盘上方，避免被遮挡 */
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
