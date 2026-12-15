// z:\ba-noi\android\app\src\main\java\com\banoi\remote\SignalingClient.kt
package com.banoi.remote

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class SignalingClient(
    private val serverUrl: String,
    private val pin: String,
    private val token: String,
    private val listener: Listener
) {
    interface Listener {
        fun onSignalingConnected()
        fun onSignalingMessage(msg: JSONObject)
        fun onSignalingDisconnected(reason: String)
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webSocket: WebSocket? = null
    @Volatile private var stopped = false
    private var reconnectDelayMs = 1500L

    fun connect() {
        stopped = false
        openSocket()
    }

    private fun openSocket() {
        if (stopped) return
        val request = Request.Builder().url(serverUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectDelayMs = 1500L
                val reg = JSONObject().apply {
                    put("type", "register-host")
                    put("pin", pin)
                    if (token.isNotEmpty()) put("token", token)
                }
                ws.send(reg.toString())
                listener.onSignalingConnected()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    listener.onSignalingMessage(json)
                } catch (_: Exception) {
                    // ignore malformed payloads
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                listener.onSignalingDisconnected(t.message ?: "Mất kết nối server")
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                listener.onSignalingDisconnected(reason.ifEmpty { "Đã đóng kết nối" })
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopped) return
        val delay = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(10000L)
        mainHandler.postDelayed({ openSocket() }, delay)
    }

    fun send(json: JSONObject) {
        webSocket?.send(json.toString())
    }

    fun close() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        webSocket?.close(1000, "User stopped")
        webSocket = null
        client.dispatcher.executorService.shutdown()
    }
}
