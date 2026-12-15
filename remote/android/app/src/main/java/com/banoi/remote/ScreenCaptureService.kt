// z:\ba-noi\android\app\src\main\java\com\banoi\remote\ScreenCaptureService.kt
package com.banoi.remote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class ScreenCaptureService : Service(), SignalingClient.Listener {

    companion object {
        const val ACTION_START = "com.banoi.remote.ACTION_START"
        const val ACTION_STOP = "com.banoi.remote.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        const val ACTION_STATUS_BROADCAST = "com.banoi.remote.STATUS"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_STATUS_TEXT = "status_text"

        private const val OP_TOUCH_DOWN = 1
        private const val OP_TOUCH_MOVE = 2
        private const val OP_TOUCH_UP = 3
        private const val OP_POINTER_SHOW = 4
        private const val OP_POINTER_HIDE = 5

        private const val CHANNEL_ID = "banoi_remote_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastStatusText: String = "Sẵn sàng kết nối với cháu"
            private set
    }

    private var signaling: SignalingClient? = null
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null

    private var controlChannel: DataChannel? = null
    private var realtimeChannel: DataChannel? = null

    private var iceServers: MutableList<PeerConnection.IceServer> = mutableListOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
    )

    private var screenAspectRatio = 9f / 16f
    // Default to 540p 60fps (16.6ms frame interval) for lowest glass-to-glass latency
    private var currentWidth = 544
    private var currentHeight = 960
    private var currentFps = 60

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForeground(NOTIF_ID, buildNotification("Đang kết nối với cháu..."))
                isRunning = true
                broadcastStatus("Đang kết nối tới server...")
                initWebRtcAndCapture(resultData)
                startSignaling()
            }

            ACTION_STOP -> {
                shutdownAll()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Hỗ Trợ Bà Nội",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Hỗ Trợ Bà Nội đang bật")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng hỗ trợ", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun broadcastStatus(text: String) {
        lastStatusText = text
        updateNotification(text)
        sendBroadcast(Intent(ACTION_STATUS_BROADCAST).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, isRunning)
            putExtra(EXTRA_STATUS_TEXT, text)
        })
    }

    private fun computeCaptureDimensions(targetWidth: Int): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (sw, sh) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }

        screenAspectRatio = sw.toFloat() / sh.toFloat().coerceAtLeast(1f)
        val w = (targetWidth / 16) * 16
        val h = (((w / screenAspectRatio).toInt()) / 16) * 16
        return Pair(w.coerceAtLeast(320), h.coerceAtLeast(480))
    }

    private fun initWebRtcAndCapture(permissionData: Intent) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                .setFieldTrials("WebRTC-H264HighProfile/Disabled/WebRTC-ZeroPlayoutDelay/Enabled/")
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        eglBase = EglBase.create()
        val encoderFactory = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        val (w, h) = computeCaptureDimensions(540)
        currentWidth = w
        currentHeight = h
        currentFps = 60

        videoCapturer = ScreenCapturerAndroid(
            permissionData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    shutdownAll()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        )

        surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCapture", eglBase!!.eglBaseContext)
        videoSource = factory!!.createVideoSource(true)
        videoCapturer!!.initialize(surfaceTextureHelper, applicationContext, videoSource!!.capturerObserver)
        videoCapturer!!.startCapture(currentWidth, currentHeight, currentFps)

        videoTrack = factory!!.createVideoTrack("screen_v0", videoSource)
        videoTrack?.setEnabled(true)

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        audioSource = factory!!.createAudioSource(audioConstraints)
        audioTrack = factory!!.createAudioTrack("voice_a0", audioSource)
        audioTrack?.setEnabled(false)
    }

    private fun startSignaling() {
        val url = Config.getServerUrl(this)
        val pin = Config.getOrCreatePin(this)
        val token = Config.getToken(this)
        signaling = SignalingClient(url, pin, token, this).also { it.connect() }
    }

    override fun onSignalingConnected() {
        broadcastStatus("Đã sẵn sàng — đang chờ cháu kết nối...")
    }

    override fun onSignalingDisconnected(reason: String) {
        if (isRunning) {
            broadcastStatus("Đang kết nối lại server...")
        }
    }

    override fun onSignalingMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "registered" -> {
                parseIceServers(msg.optJSONArray("iceServers"))
                if (msg.optBoolean("controllerPresent", false)) {
                    createPeerAndOffer()
                }
            }

            "controller-joined" -> {
                broadcastStatus("Cháu vừa vào — đang chia sẻ màn hình...")
                createPeerAndOffer()
            }

            "answer" -> {
                val sdp = msg.optString("sdp")
                if (sdp.isNotEmpty()) {
                    peerConnection?.setRemoteDescription(
                        SimpleSdpObserver(),
                        SessionDescription(SessionDescription.Type.ANSWER, sdp)
                    )
                }
            }

            "ice-candidate" -> {
                val c = msg.optJSONObject("candidate") ?: return
                val cand = IceCandidate(
                    c.optString("sdpMid"),
                    c.optInt("sdpMLineIndex"),
                    c.optString("candidate")
                )
                peerConnection?.addIceCandidate(cand)
            }

            "peer-left" -> {
                closePeerOnly()
                broadcastStatus("Cháu đã ngắt — vẫn đang chờ kết nối lại")
            }
        }
    }

    private fun parseIceServers(arr: JSONArray?) {
        if (arr == null || arr.length() == 0) return
        val parsed = mutableListOf<PeerConnection.IceServer>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val urlsVal = item.opt("urls")
            val urlsList = mutableListOf<String>()
            when (urlsVal) {
                is String -> urlsList.add(urlsVal)
                is JSONArray -> {
                    for (j in 0 until urlsVal.length()) {
                        urlsVal.optString(j).takeIf { it.isNotEmpty() }?.let { urlsList.add(it) }
                    }
                }
            }
            if (urlsList.isEmpty()) continue
            val builder = PeerConnection.IceServer.builder(urlsList)
            val user = item.optString("username", "")
            val cred = item.optString("credential", "")
            if (user.isNotEmpty()) builder.setUsername(user)
            if (cred.isNotEmpty()) builder.setPassword(cred)
            parsed.add(builder.createIceServer())
        }
        if (parsed.isNotEmpty()) {
            iceServers = parsed
        }
    }

    private fun tuneOfferSdp(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        val mVideoIdx = lines.indexOfFirst { it.startsWith("m=video ") }
        if (mVideoIdx == -1) return sdp

        val h264Pts = mutableListOf<String>()
        val cbPts = mutableListOf<String>()
        val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+H264/90000", RegexOption.IGNORE_CASE)

        for (line in lines) {
            val m = rtpmapRegex.find(line)
            if (m != null) h264Pts.add(m.groupValues[1])
        }
        for (pt in h264Pts) {
            val fmtpIdx = lines.indexOfFirst { it.startsWith("a=fmtp:$pt ") }
            if (fmtpIdx != -1) {
                val fmtp = lines[fmtpIdx]
                if (fmtp.contains("profile-level-id=42e0", ignoreCase = true)) {
                    cbPts.add(pt)
                }
                if (!fmtp.contains("x-google-start-bitrate")) {
                    lines[fmtpIdx] = "$fmtp;x-google-min-bitrate=800;x-google-start-bitrate=2000;x-google-max-bitrate=3500"
                }
            }
        }

        val preferred = if (cbPts.isNotEmpty()) cbPts else h264Pts
        if (preferred.isNotEmpty()) {
            val parts = lines[mVideoIdx].split(" ")
            val header = parts.take(3)
            val payloads = parts.drop(3)
            val reordered = preferred.filter { it in payloads } + payloads.filter { it !in preferred }
            lines[mVideoIdx] = (header + reordered).joinToString(" ")
        }
        return lines.joinToString("\r\n")
    }

    private fun createPeerAndOffer() {
        closePeerOnly()
        val f = factory ?: return

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceCandidatePoolSize = 8
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        peerConnection = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                val payload = JSONObject().apply {
                    put("type", "ice-candidate")
                    put("candidate", JSONObject().apply {
                        put("candidate", candidate.sdp)
                        put("sdpMid", candidate.sdpMid)
                        put("sdpMLineIndex", candidate.sdpMLineIndex)
                    })
                }
                signaling?.send(payload)
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED ->
                        broadcastStatus("Cháu đang hỗ trợ máy của bà")
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.DISCONNECTED ->
                        broadcastStatus("Kết nối bị chập chờn — đang chờ cháu...")
                    else -> {}
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(dc: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver?, streams: Array<out MediaStream>?) {}
        })

        val pc = peerConnection ?: return

        videoTrack?.let { vt ->
            videoSender = pc.addTrack(vt, listOf("banoi_stream"))
            applyVideoBitrate(2200, currentFps)
        }
        audioTrack?.let { at ->
            pc.addTrack(at, listOf("banoi_stream"))
        }

        val ctrlInit = DataChannel.Init().apply { ordered = true }
        controlChannel = pc.createDataChannel("control", ctrlInit)
        controlChannel?.registerObserver(createChannelObserver())

        // Zero-retransmit unordered channel for 9-byte binary real-time touch & pointer
        val rtInit = DataChannel.Init().apply {
            ordered = false
            maxRetransmits = 0
        }
        realtimeChannel = pc.createDataChannel("realtime", rtInit)
        realtimeChannel?.registerObserver(createChannelObserver())

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription) {
                val tuned = SessionDescription(desc.type, tuneOfferSdp(desc.description))
                pc.setLocalDescription(SimpleSdpObserver(), tuned)
                signaling?.send(JSONObject().apply {
                    put("type", "offer")
                    put("sdp", tuned.description)
                })
            }
        }, constraints)
    }

    private fun applyVideoBitrate(maxBitrateKbps: Int, maxFps: Int) {
        val sender = videoSender ?: return
        val params = sender.parameters ?: return
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        for (enc in params.encodings) {
            enc.maxBitrateBps = maxBitrateKbps * 1000
            enc.maxFramerate = maxFps
            enc.networkPriority = 3 // High priority (DSCP)
        }
        sender.parameters = params
    }

    private fun createChannelObserver(): DataChannel.Observer {
        return object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (buffer.binary) {
                    handleBinaryCommand(buffer)
                } else {
                    val data = ByteArray(buffer.data.remaining())
                    buffer.data.get(data)
                    handleJsonCommand(String(data, StandardCharsets.UTF_8))
                }
            }
        }
    }

    // Zero-allocation 9-byte binary command decoder: [u8 opcode][f32 x][f32 y]
    private fun handleBinaryCommand(buffer: DataChannel.Buffer) {
        val bb = buffer.data
        if (bb.remaining() < 9) return
        bb.order(ByteOrder.BIG_ENDIAN)
        val opcode = bb.get().toInt() and 0xFF
        val x = bb.float
        val y = bb.float

        val rcs = RemoteControlService.instance ?: return
        when (opcode) {
            OP_TOUCH_DOWN -> rcs.onTouchDown(x, y)
            OP_TOUCH_MOVE -> rcs.onTouchMove(x, y)
            OP_TOUCH_UP -> rcs.onTouchUp(x, y)
            OP_POINTER_SHOW -> rcs.showGuidePointer(x, y)
            OP_POINTER_HIDE -> rcs.hideGuidePointer()
        }
    }

    private fun handleJsonCommand(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }

        val rcs = RemoteControlService.instance
        when (json.optString("type")) {
            "swipe" -> {
                rcs?.dispatchSwipe(
                    json.optDouble("x1", 0.5).toFloat(),
                    json.optDouble("y1", 0.5).toFloat(),
                    json.optDouble("x2", 0.5).toFloat(),
                    json.optDouble("y2", 0.5).toFloat(),
                    json.optLong("duration", 120L)
                )
            }

            "nav" -> rcs?.performNavAction(json.optString("action"))

            "text" -> {
                val value = json.optString("value")
                if (value.isNotEmpty()) rcs?.inputText(value)
            }

            "quality" -> {
                val reqWidth = json.optInt("width", 540)
                val reqFps = json.optInt("fps", 60).coerceIn(15, 60)
                val maxBitrate = json.optInt("maxBitrateKbps", 2200).coerceIn(500, 6000)
                val (w, h) = computeCaptureDimensions(reqWidth)
                if (w != currentWidth || h != currentHeight || reqFps != currentFps) {
                    currentWidth = w
                    currentHeight = h
                    currentFps = reqFps
                    try {
                        videoCapturer?.changeCaptureFormat(w, h, reqFps)
                    } catch (_: Exception) {
                    }
                }
                applyVideoBitrate(maxBitrate, reqFps)
            }

            "audio_enable" -> {
                audioTrack?.setEnabled(json.optBoolean("enabled", false))
            }
        }
    }

    private fun closePeerOnly() {
        controlChannel?.close()
        controlChannel = null
        realtimeChannel?.close()
        realtimeChannel = null
        peerConnection?.close()
        peerConnection = null
        videoSender = null
    }

    private fun shutdownAll() {
        isRunning = false
        closePeerOnly()
        signaling?.close()
        signaling = null

        try {
            videoCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        videoCapturer?.dispose()
        videoCapturer = null

        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null

        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null

        factory?.dispose()
        factory = null

        eglBase?.release()
        eglBase = null

        RemoteControlService.instance?.hideGuidePointer()
        broadcastStatus("Đã dừng hỗ trợ")
    }

    override fun onDestroy() {
        shutdownAll()
        super.onDestroy()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(err: String?) {}
        override fun onSetFailure(err: String?) {}
    }
}
