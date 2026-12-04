package com.remotecontrol

import android.content.Context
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
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 控制端连接：向中继服务器注册为 controller，接收画面帧、发送鼠标键盘指令。
 */
class ControllerWebSocket(private val context: Context) {

    companion object {
        private const val TAG = "ControllerWS"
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
        /** 连接结束，reason 用于界面提示 */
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
    }

    private var webSocket: WebSocket? = null
    private var client: OkHttpClient? = null

    @Volatile
    private var connected = false

    var listener: Listener? = null

    fun connect(serverUrl: String, code: String, controllerId: String, controllerName: String) {
        open(serverUrl, JSONObject().apply {
            put("type", "register")
            put("role", "controller")
            put("code", code)
            put("controllerId", controllerId)
            put("controllerName", controllerName)
        })
    }

    /** 用永久链接的 token 直连，不用配对码 */
    fun connectLink(
        serverUrl: String,
        token: String,
        deviceId: String,
        controllerId: String,
        controllerName: String
    ) {
        open(serverUrl, JSONObject().apply {
            put("type", "register")
            put("role", "controller")
            put("linkToken", token)
            put("deviceId", deviceId)
            put("controllerId", controllerId)
            put("controllerName", controllerName)
        })
    }

    private fun open(serverUrl: String, register: JSONObject) {
        disconnect()

        client = buildClient()
        val request = Request.Builder().url(serverUrl).build()

        webSocket = client?.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                Log.i(TAG, "已连接服务器")
                connected = true
                ws.send(register.toString())
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                listener?.onFrame(bytes.toByteArray())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    handleMessage(JSONObject(text))
                } catch (e: Exception) {
                    Log.e(TAG, "解析消息失败: $text", e)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
                connected = false
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                connected = false
                listener?.onClosed(closeReason(code, reason))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                connected = false
                Log.e(TAG, "连接失败: ${t.message}")
                listener?.onClosed("连接失败：${t.message}")
            }
        })
    }

    private fun handleMessage(msg: JSONObject) {
        when (msg.optString("type", "")) {
            "paired" -> {
                val info = msg.optJSONObject("deviceInfo") ?: JSONObject()
                listener?.onPaired(info)
            }
            "waiting_for_device" -> listener?.onStatus("等待设备上线……\n请先在被控设备上启动被控端")
            "waiting_confirmation" -> listener?.onStatus("等待对方确认连接……")
            "rejected" -> listener?.onClosed("对方拒绝了本次连接")
            "busy" -> listener?.onClosed("该设备已被其他控制端占用")
            "queued" -> listener?.onStatus("服务器繁忙，当前排在第 ${msg.optInt("position", 0)} 位")
            "disconnected" -> listener?.onClosed("被控设备已断开")
            "screen_locked" -> listener?.onScreenLockChanged(true)
            "screen_unlocked" -> listener?.onScreenLockChanged(false)
            "link_waiting" -> listener?.onLinkWaiting()
            "link_created" -> listener?.onLinkCreated(
                msg.optString("deviceId", ""),
                msg.optString("token", ""),
                msg.optString("deviceName", "")
            )
            "link_rejected", "link_timeout", "link_failed", "link_invalid" ->
                listener?.onLinkFailed(msg.optString("message", "永久链接申请未完成"))
            "link_revoked" -> listener?.onLinkRevoked()
            else -> listener?.onStatus("")
        }
    }

    private fun closeReason(code: Int, reason: String): String {
        return when {
            reason.isNotEmpty() -> reason
            code == 4002 -> "该设备已被占用"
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

    fun disconnect() {
        connected = false
        try {
            webSocket?.close(1000, "bye")
        } catch (e: Exception) {
            Log.w(TAG, "关闭连接出错: ${e.message}")
        }
        webSocket = null
        client?.dispatcher?.executorService?.shutdown()
        client?.connectionPool?.evictAll()
        client = null
    }

    /**
     * 信任内置的自签名证书，与服务器建立 WSS 加密连接
     */
    private fun buildClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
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
