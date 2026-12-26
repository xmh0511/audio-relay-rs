package com.audiorelay.client

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class AudioRelayService : Service() {

    private var webSocket: WebSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)
    @Volatile private var shouldReconnect = false
    private var connectHost = ""
    private var connectPort = 8080
    private var pingJob: Job? = null
    private var playbackJob: Job? = null
    @Volatile private var audioFrames: Channel<AudioFrame>? = null

    var onStateChanged: ((ServiceState) -> Unit)? = null
    var onAudioLevel: ((Float) -> Unit)? = null
    var onLatencyUpdate: ((Float, Float) -> Unit)? = null

    private var currentState = ServiceState.DISCONNECTED
    private var latencySamples = mutableListOf<Float>()
    private data class AudioFrame(val sampleRate: Int, val data: ByteArray)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.d(TAG, "Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST) ?: "192.168.1.100"
                val port = intent.getIntExtra(EXTRA_PORT, 8080)
                startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.connecting_to, host, port)))
                shouldReconnect = true
                connect(host, port)
            }
            ACTION_STOP -> {
                shouldReconnect = false
                stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    @Synchronized
    fun connect(host: String, port: Int) {
        if (!shouldReconnect || isRunning.get()) return

        connectHost = host
        connectPort = port
        isRunning.set(true)
        acquireWakeLock()
        acquireWifiLock()
        registerNetworkCallback()

        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url("ws://$host:$port")
            .build()

        updateState(ServiceState.CONNECTING)
        updateNotification(getString(R.string.connecting_to, host, port))

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handleOpen(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(webSocket)) return
                try {
                    handleMessage(text)
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing message: ${e.message}", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (!isCurrentSocket(webSocket)) return
                try {
                    handleBinaryMessage(webSocket, bytes)
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing binary message: ${e.message}", e)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closing: $code $reason")
                webSocket.close(1000, null)
                handleDisconnect(webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closed: $code $reason")
                handleDisconnect(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failure: ${t.message}")
                handleDisconnect(webSocket)
            }
        })
    }

    @Synchronized
    private fun isCurrentSocket(socket: WebSocket): Boolean = webSocket === socket

    @Synchronized
    private fun handleOpen(socket: WebSocket) {
        if (!isCurrentSocket(socket)) {
            socket.close(1000, "Connection no longer active")
            return
        }
        Log.d(TAG, "WebSocket connected")
        startPlayback(socket)
        sendHello(socket)
        updateNotification(getString(R.string.connected_waiting))
        updateState(ServiceState.CONNECTED)
        startPingJob()
    }

    private fun startPingJob() {
        pingJob?.cancel()
        pingJob = scope.launch {
            sendPing()
            while (isActive) {
                delay(APP_PING_INTERVAL_MS)
                sendPing()
            }
        }
    }

    private fun sendHello(ws: WebSocket) {
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: Build.MODEL
        val hello = JSONObject().apply {
            put("Hello", JSONObject().apply {
                put("client_id", deviceId)
                put("mode", "Speaker")
                put("sample_rate", SAMPLE_RATE)
                put("channels", CHANNELS)
            })
        }
        Log.d(TAG, "Sending Hello with device_id=$deviceId")
        ws.send(hello.toString())
    }

    private fun handleMessage(text: String) {
        val json = JSONObject(text)

        when {
            json.has("HelloAck") -> {
                val ack = json.getJSONObject("HelloAck")
                val sessionId = ack.optString("session_id", "")
                val serverSampleRate = ack.optInt("sample_rate", SAMPLE_RATE)
                Log.d(TAG, "HelloAck: session=$sessionId, rate=$serverSampleRate")
                updateNotification(getString(R.string.notification_text))
                updateState(ServiceState.STREAMING)
            }
            json.has("Pong") -> {
                val pongJson = json.getJSONObject("Pong")
                val sentTimestamp = pongJson.optLong("timestamp", 0)
                val now = System.currentTimeMillis()
                val latency = (now - sentTimestamp).toFloat()
                latencySamples.add(latency)
                if (latencySamples.size > 60) {
                    latencySamples.removeAt(0)
                }
                val avg = latencySamples.average().toFloat()
                onLatencyUpdate?.invoke(latency, avg)
            }
            json.has("Ping") -> {
                val pingJson = json.getJSONObject("Ping")
                val timestamp = pingJson.optLong("timestamp", 0)
                val pong = JSONObject().apply {
                    put("Pong", JSONObject().apply {
                        put("timestamp", timestamp)
                    })
                }
                webSocket?.send(pong.toString())
            }
        }
    }

    @Synchronized
    private fun handleBinaryMessage(socket: WebSocket, bytes: okio.ByteString) {
        if (!isCurrentSocket(socket)) return
        val buffer = bytes.toByteArray()
        if (buffer.size < 20) return

        val sampleRate = java.nio.ByteBuffer.wrap(buffer, 16, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        val pcmData = buffer.copyOfRange(20, buffer.size)
        if (pcmData.isNotEmpty()) audioFrames?.trySend(AudioFrame(sampleRate, pcmData))
    }

    private fun initAudioTrack(serverSampleRate: Int): AudioTrack {
        val channelConfig = AudioFormat.CHANNEL_OUT_MONO

        val bufferSize = AudioTrack.getMinBufferSize(
            serverSampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT
        ) * 4
        require(bufferSize > 0) { "Unsupported audio sample rate: $serverSampleRate" }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(serverSampleRate)
                    .setChannelMask(channelConfig)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track.play()
        Log.d(TAG, "AudioTrack initialized: ${serverSampleRate}Hz, buffer=$bufferSize")
        return track
    }

    private fun startPlayback(socket: WebSocket) {
        val frames = Channel<AudioFrame>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        audioFrames = frames
        playbackJob = scope.launch {
            var track: AudioTrack? = null
            var sampleRate = 0
            try {
                for (frame in frames) {
                    if (frame.sampleRate != sampleRate || track == null) {
                        track?.release()
                        track = null
                        track = initAudioTrack(frame.sampleRate)
                        sampleRate = frame.sampleRate
                    }
                    val currentTrack = checkNotNull(track)
                    var offset = 0
                    while (offset < frame.data.size) {
                        ensureActive()
                        val written = currentTrack.write(
                            frame.data, offset, frame.data.size - offset, AudioTrack.WRITE_NON_BLOCKING
                        )
                        check(written >= 0) { "AudioTrack write failed: $written" }
                        if (written == 0) {
                            delay(5)
                        } else {
                            offset += written
                        }
                    }
                    var sum = 0L
                    for (b in frame.data) {
                        sum += kotlin.math.abs(b.toInt())
                    }
                    val level = (sum.toFloat() / frame.data.size / 128f).coerceIn(0f, 1f)
                    onAudioLevel?.invoke(level)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Audio playback failed", e)
                if (isCurrentSocket(socket)) socket.cancel()
            } finally {
                track?.release()
            }
        }
    }

    private fun stopPlayback() {
        audioFrames?.cancel()
        audioFrames = null
        playbackJob?.cancel()
        playbackJob = null
    }

    fun sendPing() {
        val ping = JSONObject().apply {
            put("Ping", JSONObject().apply {
                put("timestamp", System.currentTimeMillis())
            })
        }
        webSocket?.send(ping.toString())
    }

    @Synchronized
    private fun handleDisconnect(socket: WebSocket) {
        if (!isCurrentSocket(socket)) return
        if (!isRunning.compareAndSet(true, false)) return

        pingJob?.cancel()
        webSocket = null
        stopPlayback()

        if (shouldReconnect) {
            Log.d(TAG, "Connection lost, reconnecting in 3s...")
            updateNotification(getString(R.string.reconnecting))
            updateState(ServiceState.CONNECTING)
            scope.launch {
                delay(3000)
                if (shouldReconnect) {
                    connect(connectHost, connectPort)
                }
            }
        } else {
            releaseWakeLock()
            releaseWifiLock()
            updateState(ServiceState.DISCONNECTED)
            updateNotification(getString(R.string.disconnected))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    @Synchronized
    fun stop() {
        shouldReconnect = false
        pingJob?.cancel()
        unregisterNetworkCallback()
        webSocket?.close(1000, "Client disconnect")
        webSocket = null
        isRunning.set(false)
        stopPlayback()
        releaseWakeLock()
        releaseWifiLock()
        updateState(ServiceState.DISCONNECTED)
    }

    fun isConnected(): Boolean = isRunning.get()

    fun getLatency(): Float = latencySamples.lastOrNull() ?: 0f
    fun getAvgLatency(): Float = latencySamples.average().toFloat()

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                Log.w(TAG, "Network lost, will reconnect when available")
            }

            override fun onAvailable(network: Network) {
                Log.d(TAG, "Network available")
                if (shouldReconnect && !isRunning.get()) {
                    scope.launch {
                        delay(1000)
                        connect(connectHost, connectPort)
                    }
                }
            }
        }

        cm.registerNetworkCallback(request, networkCallback!!)
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            try {
                cm.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister network callback", e)
            }
        }
        networkCallback = null
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing != null) {
            if (!existing.isHeld) existing.acquire(24 * 60 * 60 * 1000L)
            return
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AudioRelay::StreamingLock"
        ).apply {
            acquire(24 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val manager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        wifiLock = manager.createWifiLock(
            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "AudioRelay::StreamingWifiLock"
        ).apply {
            acquire()
        }
    }

    private fun releaseWifiLock() {
        wifiLock?.let {
            if (it.isHeld) it.release()
        }
        wifiLock = null
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AudioRelayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AudioRelayApp.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.stop), stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update notification", e)
        }
    }

    private fun updateState(state: ServiceState) {
        currentState = state
        onStateChanged?.invoke(state)
    }

    override fun onDestroy() {
        instance = null
        stop()
        scope.cancel()
        super.onDestroy()
    }

    enum class ServiceState {
        DISCONNECTED, CONNECTING, CONNECTED, STREAMING
    }

    companion object {
        private const val TAG = "AudioRelayService"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.audiorelay.START"
        const val ACTION_STOP = "com.audiorelay.STOP"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val APP_PING_INTERVAL_MS = 5_000L
        private const val SAMPLE_RATE = 44100
        private const val CHANNELS = 1

        @Volatile
        var instance: AudioRelayService? = null
            private set
    }
}
