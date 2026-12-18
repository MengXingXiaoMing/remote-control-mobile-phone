package com.remotecontrol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object WebSocketManager {

    private const val TAG = "WebSocketManager"
    private const val RECONNECT_MIN = 1000L
    private const val RECONNECT_MAX = 15000L

    private var webSocket: WebSocket? = null
    private var client: OkHttpClient? = null
    @Volatile
    private var isConnected = false
    @Volatile
    private var shouldReconnect = false

    private var serverUrl = ""
    private var pairingCode = ""
    private var deviceInfo: JSONObject? = null
    private var appContext: Context? = null
    private var deviceId = ""
    private var autoAccept = true
    private var reconnectDelay = RECONNECT_MIN
    private var reconnectScheduled = false
    private var resumeToken = ""
    private var connectingSince = 0L

    private val mainHandler = Handler(Looper.getMainLooper())

    fun connect(
        url: String,
        code: String,
        deviceInfo: JSONObject,
        context: Context,
        deviceId: String,
        autoAccept: Boolean
    ) {
        disconnect()

        this.serverUrl = url
        this.pairingCode = code
        this.deviceInfo = deviceInfo
        this.appContext = context.applicationContext
        this.deviceId = deviceId
        this.autoAccept = autoAccept
        this.shouldReconnect = true
        this.resumeToken = ""

        doConnect()
    }

    private fun doConnect() {
        if (serverUrl.isEmpty()) return
        connectingSince = SystemClock.elapsedRealtime()

        // 重连前先把上一条连接和线程池清掉，否则越连越多
        val oldSocket = webSocket
        webSocket = null
        try {
            oldSocket?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "关闭旧连接出错: ${e.message}")
        }
        try {
            client?.dispatcher?.executorService?.shutdown()
            client?.connectionPool?.evictAll()
        } catch (e: Exception) {
            Log.w(TAG, "清理连接池出错: ${e.message}")
        }
        client = null

        val builder = OkHttpClient.Builder()
            // 心跳短一点，切后台/锁屏回来后能尽快发现半死连接
            .pingInterval(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
        appContext?.let { applySsl(builder, it) }
        val c = builder.build()
        client = c

        val request = Request.Builder().url(serverUrl).build()

        webSocket = c.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) {
                    ws.cancel()
                    return
                }
                Log.i(TAG, "WebSocket connected")
                isConnected = true
                connectingSince = 0
                reconnectDelay = RECONNECT_MIN

                val register = JSONObject().apply {
                    put("type", "register")
                    put("role", "device")
                    put("code", pairingCode)
                    put("deviceId", deviceId)
                    put("autoAccept", autoAccept)
                    if (resumeToken.isNotEmpty()) put("resumeToken", resumeToken)
                    deviceInfo?.let { put("deviceInfo", it) }
                }
                ws.send(register.toString())
                ServiceManager.updateStatus("已连接服务器，等待控制端...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                try {
                    val msg = JSONObject(text)
                    val type = msg.optString("type", "")
                    when (type) {
                        "registered" -> {
                            Log.i(TAG, "Registered on server")
                            val token = msg.optString("resumeToken", "")
                            if (token.isNotEmpty()) resumeToken = token
                            // 服务器可能因配对码冲突而重分配新码
                            val code = msg.optString("code", "")
                            if (code.isNotEmpty() && code != pairingCode) {
                                pairingCode = code
                                ServiceManager.onCodeAssigned(code)
                            }
                        }
                        "controller_request" -> ServiceManager.onControllerRequest()
                        "paired" -> ServiceManager.onPairedEvent()
                        "link_request" -> ServiceManager.onLinkRequest(
                            msg.optString("controllerName", "控制端")
                        )
                        "link_created" -> ServiceManager.onLinkCreated(
                            msg.optString("controllerName", "控制端")
                        )
                        "link_timeout" -> ServiceManager.onLinkFailed("永久链接申请已超时")
                        "link_rejected" -> ServiceManager.onLinkFailed(
                            msg.optString("message", "对方未同意建立永久链接")
                        )
                        "link_revoked" -> ServiceManager.onLinkRevoked()
                        "link_invalid" -> ServiceManager.updateStatus(
                            msg.optString("message", "永久链接已失效")
                        )
                        "queued" -> {
                            val position = msg.optInt("position", 0)
                            ServiceManager.onQueuedEvent(position)
                        }
                        "controller_disconnected" -> ServiceManager.onControllerDisconnected()
                        "pair_code_expired" -> {
                            shouldReconnect = false
                            ServiceManager.updateStatus("配对码已过期，请重新开始")
                        }
                        else -> ServiceManager.onCommand(msg)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Parse error: $text", e)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                Log.i(TAG, "WebSocket closing: $code $reason")
                ws.close(1000, null)
                isConnected = false
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                Log.i(TAG, "WebSocket closed: code=$code reason=$reason")
                isConnected = false
                connectingSince = 0
                if (shouldReconnect) {
                    ServiceManager.onConnectionLost("正在重连服务器……")
                    scheduleReconnect()
                } else {
                    ServiceManager.updateStatus("连接已断开(码:$code)")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                Log.e(TAG, "WebSocket error: ${t.message}")
                isConnected = false
                connectingSince = 0
                val code = response?.code ?: -1
                if (shouldReconnect) {
                    ServiceManager.onConnectionLost("网络中断，正在重连……")
                    scheduleReconnect()
                } else {
                    ServiceManager.updateStatus("连接失败:${t.message}(码:$code)")
                }
            }
        })
    }

    private fun applySsl(builder: OkHttpClient.Builder, context: Context) {
        try {
            // 信任内置自签证书，实现 WSS 加密传输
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
                // 证书已固定为自签名证书，hostname 校验可放宽（不降低安全性）
                builder.hostnameVerifier { _, _ -> true }
            }
        } catch (e: Exception) {
            Log.e(TAG, "配置证书信任失败: ${e.message}")
        }
    }

    private fun scheduleReconnect() {
        if (reconnectScheduled) return
        reconnectScheduled = true
        val delay = reconnectDelay
        // 指数退避：1s → 2s → 5s → 10s → 15s，避免网络没恢复时疯狂重试
        reconnectDelay = when {
            reconnectDelay < 2000 -> 2000L
            reconnectDelay < 5000 -> 5000L
            reconnectDelay < 10000 -> 10000L
            else -> RECONNECT_MAX
        }
        mainHandler.postDelayed({
            reconnectScheduled = false
            if (shouldReconnect && !isConnected) {
                Log.i(TAG, "Reconnecting...")
                doConnect()
            }
        }, delay)
    }

    fun sendFrame(data: ByteArray) {
        val socket = webSocket
        // 弱网下丢弃来不及发送的旧画面，避免 OkHttp 队列在后台持续堆积
        if (isConnected && socket != null && socket.queueSize() < 2 * 1024 * 1024) {
            socket.send(data.toByteString(0, data.size))
        }
    }

    fun sendText(text: String) {
        val socket = webSocket
        if (isConnected && socket != null) {
            socket.send(text)
        }
    }

    fun confirmConnection() {
        sendText(JSONObject().apply {
            put("type", "confirm_connection")
        }.toString())
    }

    fun rejectConnection() {
        sendText(JSONObject().apply {
            put("type", "reject_connection")
        }.toString())
    }

    /** 回复永久链接申请 */
    fun answerLink(accept: Boolean) {
        sendText(JSONObject().apply {
            put("type", "link_answer")
            put("accept", accept)
            put("autoAccept", autoAccept)
        }.toString())
    }

    /** 修改本机「信任设备免确认」设置，并同步给服务器 */
    fun setAutoAccept(value: Boolean) {
        autoAccept = value
        sendText(JSONObject().apply {
            put("type", "set_auto_accept")
            put("autoAccept", value)
        }.toString())
    }

    fun disconnect() {
        shouldReconnect = false
        reconnectScheduled = false
        reconnectDelay = RECONNECT_MIN
        connectingSince = 0
        mainHandler.removeCallbacksAndMessages(null)
        try {
            webSocket?.close(1000, "disconnect")
        } catch (e: Exception) {
            Log.e(TAG, "Close WebSocket failed", e)
        }
        webSocket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
        isConnected = false
    }

    /**
     * 从后台/锁屏回来时调用：如果连接已经悄悄断掉就立刻重连，
     * 不用等退避定时器慢慢等。
     */
    fun ensureConnected() {
        if (!shouldReconnect || isConnected || serverUrl.isEmpty()) return
        // 正在握手时不要反复取消；超过 8 秒才认为这次连接卡死
        if (connectingSince > 0 && SystemClock.elapsedRealtime() - connectingSince < 8000) return
        mainHandler.removeCallbacksAndMessages(null)
        reconnectScheduled = false
        reconnectDelay = RECONNECT_MIN
        Log.i(TAG, "前台恢复，立即重连")
        doConnect()
    }

    fun isConnected(): Boolean = isConnected
}
