package com.remotecontrol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 控制端连接：向中继服务器注册为 controller，接收画面帧、发送鼠标键盘指令。
 * 网络抖动或切到后台被系统冻结后会自动重连，不需要用户手动重连。
 */
class ControllerWebSocket(private val context: Context) {

    companion object {
        private const val TAG = "ControllerWS"
        private val RECONNECT_DELAYS = longArrayOf(1000, 2000, 3000, 5000, 8000, 12000, 15000)
        private const val CONNECT_TIMEOUT_MS = 8000L
        // 定期发应用层心跳；超过这个时间什么都没收到就判定连接已死
        private const val WATCHDOG_INTERVAL_MS = 20000L
        private const val DEAD_TIMEOUT_MS = 55000L
        private const val PING_PAYLOAD = "{\"type\":\"ping\"}"
    }

    interface Listener {
        /** 已注册到服务器，开始等待被控端确认 */
        fun onRegistered()
        /** 配对成功，可以开始操作 */
        fun onPaired(deviceInfo: JSONObject)
        /** 状态提示文案 */
        fun onStatus(message: String)
        /** 收到一帧 JPEG 画面（网络线程回调） */
        fun onFrame(jpeg: ByteArray)
        /** 连接彻底结束（被拒绝、被占用、用户主动断开等） */
        fun onClosed(reason: String)
        /** 被控电脑锁屏状态变化 */
        fun onScreenLockChanged(locked: Boolean)
        /** 永久链接申请已送达，等待对方确认 */
        fun onLinkWaiting()
        /** 永久链接建立成功 */
        fun onLinkCreated(deviceId: String, token: String, deviceName: String)
        /** 永久链接申请失败/被拒/超时 */
        fun onLinkFailed(message: String)
        /** 永久链接被解除 */
        fun onLinkRevoked()
        /** 网络中断，正在自动重连 */
        fun onReconnecting(attempt: Int, reason: String)
        /** 重连成功 */
        fun onReconnected()
        /** 被控设备掉线（连接还在，等它重新上线） */
        fun onDeviceLost(message: String)
        /** 收到被控端的视频编码参数（H.264 的宽高） */
        fun onVideoConfig(width: Int, height: Int) {}
    }

    private val handler = Handler(Looper.getMainLooper())

    private var webSocket: WebSocket? = null
    private var client: OkHttpClient? = null

    @Volatile
    private var connected = false
    private var autoReconnect = false
    private var attempt = 0
    private var reconnectScheduled = false
    private var connectingSince = 0L
    private var register: JSONObject? = null
    private var url = ""
    // 服务端在 paired 时下发，用来证明这是本次会话的合法重连
    private var resumeToken = ""
    private var terminated = false
    // 最近一次收到服务器数据的时间，用来发现“看着还连着、其实已经没数据”的死连接
    private var lastInboundAt = 0L

    private val watchdog = object : Runnable {
        override fun run() {
            if (!autoReconnect) return
            if (connected) {
                val now = SystemClock.elapsedRealtime()
                if (lastInboundAt > 0 && now - lastInboundAt > DEAD_TIMEOUT_MS) {
                    Log.w(TAG, "超过 ${DEAD_TIMEOUT_MS / 1000} 秒没收到数据，主动重连")
                    restart("连接长时间无响应")
                    return
                }
                webSocket?.send(PING_PAYLOAD)
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    var listener: Listener? = null

    fun connect(serverUrl: String, code: String, controllerId: String, controllerName: String) {
        register = JSONObject().apply {
            put("type", "register")
            put("role", "controller")
            put("code", code)
            put("controllerId", controllerId)
            put("controllerName", controllerName)
        }
        start(serverUrl)
    }

    /** 用永久链接的 token 直连，不用配对码 */
    fun connectLink(
        serverUrl: String,
        token: String,
        deviceId: String,
        controllerId: String,
        controllerName: String
    ) {
        register = JSONObject().apply {
            put("type", "register")
            put("role", "controller")
            put("linkToken", token)
            put("deviceId", deviceId)
            put("controllerId", controllerId)
            put("controllerName", controllerName)
        }
        start(serverUrl)
    }

    private fun start(serverUrl: String) {
        resetSocket()
        if (serverUrl.isBlank()) return
        this.url = serverUrl
        resumeToken = ""
        autoReconnect = true
        terminated = false
        attempt = 0
        open()
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    /** 建立永久链接后，后续自动重连也走 token，避免设备换配对码后接不回来 */
    fun usePermanentLink(token: String, deviceId: String, controllerId: String, controllerName: String) {
        if (token.isEmpty() || deviceId.isEmpty()) return
        register = JSONObject().apply {
            put("type", "register")
            put("role", "controller")
            put("linkToken", token)
            put("deviceId", deviceId)
            put("controllerId", controllerId)
            put("controllerName", controllerName)
        }
    }

    private fun open() {
        reconnectScheduled = false
        connected = false
        connectingSince = SystemClock.elapsedRealtime()

        closeSocket()

        val payload = register?.let { JSONObject(it.toString()) } ?: return
        if (resumeToken.isNotEmpty()) payload.put("resumeToken", resumeToken)

        val c = buildClient()
        client = c
        val request = Request.Builder().url(url).build()

        webSocket = c.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                // 旧连接的迟到回调不能覆盖新连接状态
                if (ws !== webSocket) {
                    ws.cancel()
                    return
                }
                Log.i(TAG, "已连接服务器")
                connected = true
                connectingSince = 0
                lastInboundAt = SystemClock.elapsedRealtime()
                ws.send(payload.toString())
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (ws !== webSocket) return
                lastInboundAt = SystemClock.elapsedRealtime()
                listener?.onFrame(bytes.toByteArray())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                lastInboundAt = SystemClock.elapsedRealtime()
                try {
                    handleMessage(JSONObject(text))
                } catch (e: Exception) {
                    Log.e(TAG, "解析消息失败: $text", e)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                ws.close(1000, null)
                connected = false
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                connected = false
                handleDrop(closeReason(code, reason))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                connected = false
                Log.w(TAG, "连接失败: ${t.message}")
                handleDrop("连接失败：${t.message}")
            }
        })
    }

    private fun handleMessage(msg: JSONObject) {
        when (msg.optString("type", "")) {
            "paired" -> {
                val info = msg.optJSONObject("deviceInfo") ?: JSONObject()
                val token = msg.optString("resumeToken", "")
                if (token.isNotEmpty()) resumeToken = token
                val wasReconnect = attempt > 0
                attempt = 0
                connectingSince = 0
                listener?.onPaired(info)
                if (wasReconnect) listener?.onReconnected()
            }
            "waiting_for_device" ->
                listener?.onStatus("等待设备上线……\n请先在被控设备上启动被控端")
            "waiting_confirmation" -> listener?.onStatus("等待对方确认连接……")
            "rejected" -> fail("对方拒绝了本次连接")
            "busy" -> fail("该设备已被其他控制端占用")
            "queued" -> listener?.onStatus("服务器繁忙，当前排在第 ${msg.optInt("position", 0)} 位")
            "disconnected" -> {
                listener?.onDeviceLost("被控设备已断开，等待对方重新上线……")
            }
            "video_config" -> {
                val w = msg.optInt("width", 0)
                val h = msg.optInt("height", 0)
                if (w > 0 && h > 0) listener?.onVideoConfig(w, h)
            }
            "screen_locked" -> listener?.onScreenLockChanged(true)
            "screen_unlocked" -> listener?.onScreenLockChanged(false)
            "link_waiting" -> listener?.onLinkWaiting()
            "link_created" -> listener?.onLinkCreated(
                msg.optString("deviceId", ""),
                msg.optString("token", ""),
                msg.optString("deviceName", "")
            )
            "link_rejected", "link_timeout", "link_failed" ->
                listener?.onLinkFailed(msg.optString("message", "永久链接申请未完成"))
            // token 已失效，继续自动重连只会无限循环
            "link_invalid" -> fail(msg.optString("message", "永久链接已失效，请用配对码重新连接"))
            "link_revoked" -> listener?.onLinkRevoked()
            else -> listener?.onStatus("")
        }
    }

    /** 连接掉线：能重连就重连，不能重连才通知界面结束 */
    private fun handleDrop(reason: String) {
        if (terminated) return
        connectingSince = 0
        if (!autoReconnect) {
            terminated = true
            listener?.onClosed(reason)
            return
        }
        attempt++
        val delay = RECONNECT_DELAYS[minOf(attempt - 1, RECONNECT_DELAYS.size - 1)]
        listener?.onReconnecting(attempt, reason)
        if (reconnectScheduled) return
        reconnectScheduled = true
        handler.postDelayed({
            reconnectScheduled = false
            if (autoReconnect) open()
        }, delay)
    }

    /** 连接表面还在但已经收不到数据：立即重建，不等退避定时器 */
    private fun restart(reason: String) {
        if (!autoReconnect) return
        connected = false
        connectingSince = 0
        lastInboundAt = 0
        val oldSocket = webSocket
        webSocket = null
        try {
            oldSocket?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "关闭半死连接出错: ${e.message}")
        }
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        attempt = 0
        listener?.onReconnecting(1, reason)
        open()
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    /** 被拒绝/被占用这类情况重连也没用，直接结束 */
    private fun fail(reason: String) {
        if (terminated) return
        terminated = true
        autoReconnect = false
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        listener?.onClosed(reason)
    }

    private fun closeSocket() {
        try {
            webSocket?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "关闭旧连接出错: ${e.message}")
        }
        webSocket = null
        try {
            client?.dispatcher?.executorService?.shutdown()
            client?.connectionPool?.evictAll()
        } catch (e: Exception) {
            Log.w(TAG, "清理旧连接池出错: ${e.message}")
        }
        client = null
    }

    private fun resetSocket() {
        handler.removeCallbacksAndMessages(null)
        closeSocket()
        connected = false
        connectingSince = 0
        reconnectScheduled = false
    }

    private fun closeReason(code: Int, reason: String): String {
        return when {
            reason.isNotEmpty() -> reason
            code == 4002 -> "该设备已被占用"
            code == 4003 -> "永久链接已失效"
            else -> "连接已断开"
        }
    }

    /** 发送一条指令，未连接时静默丢弃 */
    fun send(cmd: JSONObject) {
        if (connected) {
            webSocket?.send(cmd.toString())
        }
    }

    fun isConnected(): Boolean = connected

    /**
     * 从后台回到前台时调用：如果连接已经悄悄断掉（系统冻结过进程），
     * 立刻重连，而不是傻等退避定时器。
     */
    fun ensureConnected() {
        if (!autoReconnect) return
        if (connected) {
            // 进程被系统冻结后，socket 可能还显示连着但早已没有数据
            if (lastInboundAt > 0
                && SystemClock.elapsedRealtime() - lastInboundAt > DEAD_TIMEOUT_MS
            ) {
                restart("连接长时间无响应")
            }
            return
        }
        if (connectingSince > 0
            && SystemClock.elapsedRealtime() - connectingSince < CONNECT_TIMEOUT_MS
        ) {
            return
        }
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        attempt = 0
        open()
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    fun disconnect() {
        terminated = true
        autoReconnect = false
        handler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        connected = false
        try {
            webSocket?.close(1000, "bye")
        } catch (e: Exception) {
            Log.w(TAG, "关闭连接出错: ${e.message}")
        }
        closeSocket()
    }

    /** 独立解除永久链接，不占用或打断当前控制会话 */
    fun revokePermanentLink(
        serverUrl: String,
        token: String,
        deviceId: String,
        callback: (Boolean, String) -> Unit
    ) {
        val revokeClient = buildClient()
        val listener = object : WebSocketListener() {
            private var socket: WebSocket? = null
            private val completed = AtomicBoolean(false)
            private val timeout = Runnable {
                finish(false, "解绑请求超时，请检查网络后重试")
            }

            fun attach(ws: WebSocket) {
                socket = ws
                handler.postDelayed(timeout, 10000)
            }

            fun finish(success: Boolean, message: String) {
                if (!completed.compareAndSet(false, true)) return
                handler.removeCallbacks(timeout)
                if (!success) {
                    try { socket?.cancel() } catch (e: Exception) { /* 忽略 */ }
                }
                try {
                    revokeClient.dispatcher.executorService.shutdown()
                    revokeClient.connectionPool.evictAll()
                } catch (e: Exception) {
                    Log.w(TAG, "清理解绑连接出错: ${e.message}")
                }
                handler.post { callback(success, message) }
            }

            override fun onOpen(ws: WebSocket, response: Response) {
                socket = ws
                ws.send(JSONObject().apply {
                    put("type", "register")
                    put("role", "controller")
                    put("linkToken", token)
                    put("deviceId", deviceId)
                    put("revoke", true)
                }.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    when (JSONObject(text).optString("type", "")) {
                        "link_revoked" -> finish(true, "已解除永久链接")
                        // 服务端已经失效也视为解绑完成，可以安全删掉本机卡片
                        "link_invalid" -> finish(true, "绑定已失效，已从本机移除")
                    }
                } catch (e: Exception) {
                    finish(false, "解绑响应无法识别，请重试")
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                finish(false, "解绑连接已关闭，请重试")
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                finish(false, "解绑失败，请检查服务器地址和网络")
            }
        }

        try {
            val request = Request.Builder().url(serverUrl).build()
            listener.attach(revokeClient.newWebSocket(request, listener))
        } catch (e: Exception) {
            listener.finish(false, "服务器地址无效，无法解绑")
        }
    }

    /**
     * 信任内置的自签名证书，与服务器建立 WSS 加密连接
     */
    private fun buildClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            // 30 秒一次心跳：比 15 秒更能容忍平板 Wi-Fi 的短暂卡顿，
            // 避免 pong 迟到一会儿就被 OkHttp 判定断线；真正的死连接由上层 watchdog 处理
            .pingInterval(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)

        try {
            val cf = CertificateFactory.getInstance("X.509")
            val certInput = context.resources.openRawResource(R.raw.server_cert)
            val ca = cf.generateCertificate(certInput)
            certInput.close()

            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            keyStore.load(null, null)
            keyStore.setCertificateEntry("ca", ca)

            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(keyStore)

            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, tmf.trustManagers, null)

            val trustManager = tmf.trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager
            if (trustManager != null) {
                builder.sslSocketFactory(sslContext.socketFactory, trustManager)
                // 自签名证书已固定，主机名无需再校验
                builder.hostnameVerifier { _, _ -> true }
            }
        } catch (e: Exception) {
            Log.w(TAG, "证书配置失败，将使用系统默认信任链: ${e.message}")
        }

        return builder.build()
    }
}
