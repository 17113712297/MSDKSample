package com.example.msdksample

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.msdksample.network.StreamAddressResolver
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.key.ProductKey
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager
import dji.v5.manager.datacenter.MediaDataCenter
import dji.v5.manager.datacenter.camera.StreamInfo
import dji.v5.manager.datacenter.livestream.LiveStreamSettings
import dji.v5.manager.datacenter.livestream.LiveStreamStatus
import dji.v5.manager.datacenter.livestream.LiveStreamStatusListener
import dji.v5.manager.datacenter.livestream.LiveStreamType
import dji.v5.manager.datacenter.livestream.StreamQuality
import dji.v5.manager.datacenter.livestream.settings.RtmpSettings
import dji.v5.manager.interfaces.ICameraStreamManager
import dji.v5.manager.interfaces.ILiveStreamManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class LiveStreamUiState(
    val isRequested: Boolean = true,
    val isStreaming: Boolean = false,
    val isBusy: Boolean = false,
    val streamAddress: String = "",
    val streamStatusText: String = "准备推流",
    val isError: Boolean = false
)

class LiveStreamController(context: Context) {

    companion object {
        private const val TAG = "LiveStreamController"
        private const val PREFS_NAME = "live_stream_prefs"
        private const val PREF_KEY_RTMP_URL = "rtmp_url"
        private const val DEFAULT_RTMP_URL = "rtmp://10.29.3.184:1935/live/obs1"
        private const val MSG_UNSUPPORTED_CODEC = "当前视频编码不支持 RTMP，请将飞行器视频切换为 H.264"
        private const val COMMAND_TIMEOUT_MS = 30_000L
        private const val RESTART_DELAY_MS = 1_200L
        private const val SRS_API_PORT = 1985
        private const val HEALTH_CHECK_INTERVAL_MS = 5_000L
        private const val HEALTH_CHECK_STARTUP_GRACE_MS = 15_000L
        private const val HEALTH_CHECK_CONNECT_TIMEOUT_MS = 2_500
        private const val HEALTH_CHECK_READ_TIMEOUT_MS = 2_500
        private const val HEALTH_CHECK_MIN_RECV_BYTES_DELTA = 32L * 1024L
        private const val HEALTH_CHECK_MAX_UNHEALTHY_POLLS = 3
        private var latestBinding = 0L
    }

    private data class SrsStreamHealth(
        val streamFound: Boolean,
        val publishActive: Boolean,
        val recv30sKbps: Long?,
        val recvBytes: Long?,
        val frames: Long?,
        val hasVideo: Boolean,
        val matchedStreamName: String?,
        val detail: String
    )

    private enum class Command { START, STOP }

    private inner class InFlightCommand(val command: Command) {
        val timeout = Runnable { finishCommand(this, "SDK 操作超时", timedOut = true) }
    }

    private class HealthSession(val address: String) {
        val startedAt = SystemClock.elapsedRealtime()
        var lastReceivedBytes: Long? = null
        var unhealthyPolls = 0
    }

    private val liveStreamManager: ILiveStreamManager
        get() = MediaDataCenter.getInstance().getLiveStreamManager()

    private val cameraStreamManager: ICameraStreamManager
        get() = MediaDataCenter.getInstance().cameraStreamManager

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val retry = LiveStreamRetry(
        SystemClock::uptimeMillis,
        { task, delay -> mainHandler.postDelayed(task, delay) },
        mainHandler::removeCallbacks,
        ::reconcile
    )

    // The controller and its retry queue are owned by the main thread.
    private var currentCameraIndex = ComponentIndexType.LEFT_OR_MAIN
    private var latestMimeType: ICameraStreamManager.MimeType? = null
    private var receiveStreamListener: ICameraStreamManager.ReceiveStreamListener? = null
    private var binding = 0L
    private var released = false
    private var statusListenerRegistered = false
    private var networkCallbackRegistered = false
    private var requested = true
    private var inFlight: InFlightCommand? = null
    private var restartRequired = false
    private var stopAfterStartTimeout = false
    private var streamNetwork: Network? = null
    private var publishingAddress: String? = null
    private var lastState = LiveStreamUiState(streamAddress = getConfiguredStreamAddress())
    private var healthCheckExecutor: ScheduledExecutorService? = null
    @Volatile private var healthSession: HealthSession? = null

    var onStateChanged: ((LiveStreamUiState) -> Unit)? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (released || !requested) return@post
                if (!lastState.isStreaming) retry.resetBackoff()
                checkNow()
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                if (network == streamNetwork) requestStreamRecovery("推流网络断开")
            }
        }
    }

    private val statusListener = object : LiveStreamStatusListener {
        override fun onLiveStreamStatusUpdate(status: LiveStreamStatus) {
            val streaming = status.isStreaming()
            val text = if (streaming) {
                val resolution = runCatching { status.getResolution().toString() }.getOrDefault("unknown")
                "正在推流 ${status.getFps()} fps | ${status.getVbps()} bps | $resolution"
            } else {
                ""
            }
            mainHandler.post {
                if (released || inFlight != null) return@post
                if (!requested) {
                    if (streaming && !restartRequired) checkNow()
                } else if (lastState.isStreaming && !restartRequired) {
                    if (streaming) {
                        publishStatus(text, streaming = true)
                    } else if (!managerIsStreaming()) {
                        retry.cancel()
                        waitToRetry("推流中断，正在重试")
                    }
                }
            }
        }

        override fun onError(error: IDJIError) {
            val message = error.description() ?: error.errorCode()
            mainHandler.post {
                if (inFlight == null && lastState.isStreaming) {
                    requestStreamRecovery(message)
                }
            }
        }
    }

    fun bind() {
        if (released) return
        if (binding == 0L) {
            binding = ++latestBinding
            runCatching {
                connectivity?.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = connectivity != null
            }.onFailure { Log.w(TAG, "Failed to observe network changes", it) }
        }
        runCatching { ensureStatusListener() }
            .onFailure { Log.w(TAG, "Failed to register stream status listener", it) }
        checkNow()
    }

    fun release() {
        if (released) return
        released = true
        requested = false
        retry.cancel()
        stopStreamHealthMonitor()
        onStateChanged = null
        if (networkCallbackRegistered) {
            runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        if (statusListenerRegistered) {
            runCatching { liveStreamManager.removeLiveStreamStatusListener(statusListener) }
            statusListenerRegistered = false
        }
        removeReceiveStreamListener()
        if (inFlight == null && binding == latestBinding && managerIsStreaming()) {
            stopReleasedStream()
        }
    }

    fun isStreamRequested(): Boolean = requested

    fun startRtmpLiveStream() {
        if (released) return
        requested = true
        retry.resetBackoff()
        publishStatus("准备推流")
        checkNow()
    }

    fun stopLiveStream() {
        requested = false
        retry.cancel()
        publishStatus("正在停止推流…", busy = true)
        checkNow()
    }

    fun updateLiveStreamCameraSource(cameraIndex: ComponentIndexType) {
        if (released) return
        removeReceiveStreamListener()
        if (currentCameraIndex != cameraIndex) {
            currentCameraIndex = cameraIndex
            latestMimeType = null
        }
        runCatching {
            liveStreamManager.setCameraIndex(cameraIndex)
            ensureReceiveStreamListener()
        }.onFailure { Log.w(TAG, "Failed to update live stream camera source", it) }
    }

    fun getConfiguredStreamAddress(): String =
        prefs.getString(PREF_KEY_RTMP_URL, DEFAULT_RTMP_URL)?.trim().orEmpty().ifBlank { DEFAULT_RTMP_URL }

    fun updateConfiguredStreamAddress(address: String) {
        val previousAddress = getConfiguredStreamAddress()
        prefs.edit().putString(PREF_KEY_RTMP_URL, address.trim()).apply()
        val streamAddress = getConfiguredStreamAddress()
        if (streamAddress == previousAddress) return
        publishState(lastState.copy(streamAddress = streamAddress))
        if (requested && !lastState.isStreaming) {
            retry.resetBackoff()
            checkNow()
        } else if (!requested && inFlight == null && !managerIsStreaming()) {
            publishIdle()
        }
    }

    fun recoverAfterMediaTransfer(reason: String) {
        mainHandler.post {
            if (released || !requested) return@post
            updateLiveStreamCameraSource(currentCameraIndex)
            requestStreamRecovery("媒体传输完成：$reason")
        }
    }

    private fun checkNow() {
        if (!released && binding != 0L && inFlight == null) retry.schedule()
    }

    private fun reconcile() {
        if (released || inFlight != null) return
        val streaming = managerIsStreaming()
        val codecSupported = latestMimeType == null || latestMimeType == ICameraStreamManager.MimeType.H264
        val aircraftConnected = requested && isProductConnected()
        val address = getConfiguredStreamAddress()
        val preferredNetwork = activeNetwork()
        val target = if (streaming) publishingAddress ?: address else address
        val networkAvailable = requested && (preferredNetwork != null || hasLocalRoute(target))
        val usedNetwork = streamNetwork
        val publishingNetworkLost = streaming && usedNetwork != null && usedNetwork != preferredNetwork &&
            runCatching { connectivity?.getNetworkCapabilities(usedNetwork) == null }.getOrDefault(false)

        if (stopAfterStartTimeout ||
            (streaming && (restartRequired || !codecSupported || !aircraftConnected ||
                !networkAvailable || publishingNetworkLost))
        ) {
            restartRequired = true
            runCommand(Command.STOP)
            return
        }

        if (streaming) {
            if (!lastState.isStreaming) markStreaming(address)
            retry.schedule(HEALTH_CHECK_INTERVAL_MS)
            return
        }

        restartRequired = false
        publishingAddress = null
        streamNetwork = null
        if (!requested) {
            publishIdle()
            return
        }

        val invalidAddress = addressError(address)
        when {
            invalidAddress != null -> waitToRetry(invalidAddress, isError = true)
            !networkAvailable -> waitToRetry("等待网络连接，恢复后将自动推流")
            !aircraftConnected -> waitToRetry("等待飞行器连接，连接后将自动推流")
            !codecSupported -> waitToRetry(MSG_UNSUPPORTED_CODEC, isError = true)
            else -> {
                val configuration = runCatching { configureRtmpSettings(address) }
                if (configuration.isFailure) {
                    Log.w(TAG, "Failed to configure RTMP stream", configuration.exceptionOrNull())
                    waitToRetry("配置推流失败，正在重试", isError = true)
                    return
                }
                publishingAddress = address
                streamNetwork = preferredNetwork
                runCommand(Command.START)
            }
        }
    }

    private fun addressError(address: String): String? =
        if (address.startsWith("rtmp://", ignoreCase = true) &&
            address.substringAfter("://").substringBefore('/').isNotBlank()
        ) null else "请输入有效的 RTMP 地址"

    private fun activeNetwork(): Network? = runCatching { connectivity?.activeNetwork }.getOrNull()

    @Suppress("DEPRECATION")
    private fun hasLocalRoute(address: String): Boolean {
        // An unvalidated Wi-Fi network can still reach an RTMP server on the LAN.
        if (runCatching { connectivity?.allNetworks?.isNotEmpty() }.getOrNull() != false) return true
        val host = StreamAddressResolver.extractHost(address)?.trim('[', ']')
        return host.equals("localhost", ignoreCase = true) || host == "::1" || host?.startsWith("127.") == true
    }

    private fun managerIsStreaming(): Boolean =
        runCatching { liveStreamManager.isStreaming() }.getOrDefault(false)

    private fun isProductConnected(): Boolean = runCatching {
        KeyManager.getInstance().getValue(KeyTools.createKey(ProductKey.KeyConnection)) ?: false
    }.getOrDefault(false)

    private fun runCommand(command: Command) {
        val operation = InFlightCommand(command)
        inFlight = operation
        publishStatus(
            if (command == Command.START) "正在开始推流…" else "正在停止推流…",
            busy = true
        )
        mainHandler.postDelayed(operation.timeout, COMMAND_TIMEOUT_MS)
        val completion = object : CommonCallbacks.CompletionCallback {
            override fun onSuccess() {
                mainHandler.post { finishCommand(operation, null) }
            }

            override fun onFailure(error: IDJIError) {
                val message = error.description() ?: error.errorCode()
                mainHandler.post { finishCommand(operation, message) }
            }
        }
        runCatching {
            when (command) {
                Command.START -> liveStreamManager.startStream(completion)
                Command.STOP -> liveStreamManager.stopStream(completion)
            }
        }.onFailure { finishCommand(operation, it.message ?: "SDK 操作失败") }
    }

    private fun finishCommand(operation: InFlightCommand, error: String?, timedOut: Boolean = false) {
        if (released) {
            if (inFlight === operation) {
                mainHandler.removeCallbacks(operation.timeout)
                inFlight = null
            }
            if (inFlight == null && binding == latestBinding &&
                (operation.command == Command.START && (error == null || timedOut) || managerIsStreaming())
            ) {
                stopReleasedStream()
            }
            return
        }
        if (inFlight !== operation) {
            if (inFlight == null &&
                (!requested || (!lastState.isStreaming && operation.command == Command.START && error == null)) &&
                managerIsStreaming()
            ) {
                restartRequired = true
                checkNow()
            }
            return
        }
        mainHandler.removeCallbacks(operation.timeout)
        inFlight = null
        if (error != null) Log.w(TAG, "RTMP ${operation.command} failed: $error")

        if (operation.command == Command.START) {
            when {
                timedOut -> {
                    stopAfterStartTimeout = true
                    checkNow()
                }
                !requested || restartRequired -> checkNow()
                error == null -> markStreaming(getConfiguredStreamAddress())
                else -> {
                    restartRequired = true
                    waitToRetry("推流启动失败，正在重试：$error", isError = true)
                }
            }
            return
        }

        stopAfterStartTimeout = false
        if (managerIsStreaming()) {
            waitToRetry("正在重试停止推流", isError = error != null)
        } else {
            restartRequired = false
            publishingAddress = null
            streamNetwork = null
            if (requested) {
                publishStatus("等待恢复推流")
                retry.schedule(RESTART_DELAY_MS)
            } else {
                publishIdle()
            }
        }
    }

    private fun stopReleasedStream() {
        runCatching {
            liveStreamManager.stopStream(object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() = Unit

                override fun onFailure(error: IDJIError) {
                    Log.w(TAG, "Failed to stop stream during release: ${error.description()}")
                }
            })
        }.onFailure { Log.w(TAG, "Failed to stop stream during release", it) }
    }

    private fun requestStreamRecovery(reason: String) {
        if (released || !requested || restartRequired) return
        if (lastState.isStreaming || inFlight?.command == Command.START) {
            Log.i(TAG, "Recovering RTMP stream: $reason")
            restartRequired = true
            if (inFlight == null) publishStatus("推流中断，正在恢复")
        }
        checkNow()
    }

    private fun markStreaming(address: String) {
        if (publishingAddress == null) {
            publishingAddress = address
            streamNetwork = activeNetwork()
        }
        retry.resetBackoff()
        publishStatus("正在推流", streaming = true)
        retry.schedule(HEALTH_CHECK_INTERVAL_MS)
    }

    private fun waitToRetry(message: String, isError: Boolean = false) {
        publishStatus(message, isError = isError)
        retry.afterFailure()
    }

    private fun publishIdle() {
        val error = addressError(getConfiguredStreamAddress())
        publishStatus(error ?: "准备推流", isError = error != null)
    }

    private fun publishStatus(
        text: String,
        streaming: Boolean = false,
        busy: Boolean = false,
        isError: Boolean = false
    ) {
        publishState(LiveStreamUiState(requested, streaming, busy, getConfiguredStreamAddress(), text, isError))
    }

    private fun publishState(state: LiveStreamUiState) {
        if (state == lastState) return
        val wasStreaming = lastState.isStreaming
        lastState = state
        when {
            state.isStreaming && !wasStreaming -> startStreamHealthMonitor()
            !state.isStreaming && wasStreaming -> stopStreamHealthMonitor()
        }
        onStateChanged?.invoke(state)
    }

    private fun ensureStatusListener() {
        if (statusListenerRegistered) return
        liveStreamManager.addLiveStreamStatusListener(statusListener)
        statusListenerRegistered = true
    }

    private fun ensureReceiveStreamListener() {
        if (receiveStreamListener != null) return
        val listener = object : ICameraStreamManager.ReceiveStreamListener {
            @Volatile private var reportedMime: ICameraStreamManager.MimeType? = null

            override fun onReceiveStream(data: ByteArray, offset: Int, length: Int, streamInfo: StreamInfo) {
                val mime = streamInfo.getMimeType()
                if (reportedMime == mime) return
                reportedMime = mime
                mainHandler.post {
                    if (released || receiveStreamListener !== this) return@post
                    latestMimeType = mime
                    if (requested) checkNow()
                }
            }
        }
        cameraStreamManager.addReceiveStreamListener(currentCameraIndex, listener)
        receiveStreamListener = listener
    }

    private fun removeReceiveStreamListener() {
        val listener = receiveStreamListener ?: return
        runCatching { cameraStreamManager.removeReceiveStreamListener(listener) }
        receiveStreamListener = null
    }

    private fun configureRtmpSettings(address: String) {
        ensureStatusListener()
        ensureReceiveStreamListener()
        val rtmpSettings = RtmpSettings.Builder().setUrl(address).build()
        val liveStreamSettings = LiveStreamSettings.Builder()
            .setLiveStreamType(LiveStreamType.RTMP)
            .setRtmpSettings(rtmpSettings)
            .build()

        liveStreamManager.setLiveStreamSettings(liveStreamSettings)
        liveStreamManager.setCameraIndex(currentCameraIndex)
        liveStreamManager.setLiveStreamQuality(StreamQuality.HD)
        liveStreamManager.setLiveAudioEnabled(false)
    }

    private fun startStreamHealthMonitor() {
        val address = publishingAddress ?: return
        if (healthSession != null) return
        val session = HealthSession(address)
        healthSession = session
        healthCheckExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "rtmp-health-check").apply { isDaemon = true }
        }.also { executor ->
            executor.scheduleAtFixedRate(
                {
                    runCatching { runStreamHealthCheck(session) }
                        .onFailure { Log.w(TAG, "RTMP health check failed: ${it.message}") }
                },
                HEALTH_CHECK_INTERVAL_MS,
                HEALTH_CHECK_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun stopStreamHealthMonitor() {
        healthSession = null
        healthCheckExecutor?.shutdownNow()
        healthCheckExecutor = null
    }

    private fun runStreamHealthCheck(session: HealthSession) {
        if (healthSession !== session ||
            SystemClock.elapsedRealtime() - session.startedAt < HEALTH_CHECK_STARTUP_GRACE_MS
        ) return

        val parsedAddress = StreamAddressResolver.parse(session.address) ?: return
        val streamPath = parsedAddress.streamPath ?: return
        val health = querySrsStreamHealth(parsedAddress.host, streamPath)
        val receivedBytes = health.recvBytes
        val previousBytes = session.lastReceivedBytes
        val receivedBytesDelta = if (
            previousBytes != null && receivedBytes != null && receivedBytes >= previousBytes
        ) receivedBytes - previousBytes else null
        session.lastReceivedBytes = receivedBytes

        val unhealthyReason = when {
            !health.streamFound -> "SRS stream $streamPath not found"
            !health.publishActive -> "SRS publish inactive for $streamPath"
            !health.hasVideo -> "SRS reports no video track for $streamPath"
            receivedBytesDelta != null && receivedBytesDelta < HEALTH_CHECK_MIN_RECV_BYTES_DELTA ->
                "SRS receive bytes too low for $streamPath: +$receivedBytesDelta in ${HEALTH_CHECK_INTERVAL_MS / 1000}s"
            else -> null
        }

        if (unhealthyReason == null) {
            session.unhealthyPolls = 0
            Log.d(
                TAG,
                "RTMP health ok for ${health.matchedStreamName ?: streamPath}: recv30s=${health.recv30sKbps}kbps recvBytes=${health.recvBytes} delta=$receivedBytesDelta frames=${health.frames}"
            )
            return
        }

        session.unhealthyPolls += 1
        Log.w(
            TAG,
            "RTMP health unhealthy (${session.unhealthyPolls}/$HEALTH_CHECK_MAX_UNHEALTHY_POLLS): $unhealthyReason; ${health.detail}"
        )
        if (session.unhealthyPolls >= HEALTH_CHECK_MAX_UNHEALTHY_POLLS) {
            session.unhealthyPolls = 0
            mainHandler.post {
                if (healthSession === session) requestStreamRecovery("SRS health check failed: $unhealthyReason")
            }
        }
    }

    private fun querySrsStreamHealth(host: String, targetStreamPath: String): SrsStreamHealth {
        val requestUrl = "http://$host:$SRS_API_PORT/api/v1/streams/"
        val connection = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = HEALTH_CHECK_CONNECT_TIMEOUT_MS
            readTimeout = HEALTH_CHECK_READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }

        try {
            val statusCode = connection.responseCode
            val body = (if (statusCode in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            if (statusCode !in 200..299) {
                throw IllegalStateException("HTTP $statusCode from $requestUrl: $body")
            }

            val root = JSONObject(body)
            val streams = extractSrsStreams(root)
            val matchedStream = findMatchingSrsStream(streams, targetStreamPath)
                ?: return SrsStreamHealth(
                    streamFound = false,
                    publishActive = false,
                    recv30sKbps = null,
                    recvBytes = null,
                    frames = null,
                    hasVideo = false,
                    matchedStreamName = null,
                    detail = "SRS returned ${streams.length()} streams"
                )

            val publishActive = optBooleanFlexible(matchedStream.opt("publish"), "active")
            val video = matchedStream.optJSONObject("video")
            val recv30sKbps = optLongFlexible(matchedStream.optJSONObject("kbps"), "recv_30s")
            val recvBytes = optLongFlexible(matchedStream, "recv_bytes")
            val frames = optLongFlexible(matchedStream, "frames")
                ?: optLongFlexible(video, "frames")
            val matchedName = buildSrsStreamPath(matchedStream)
                ?: matchedStream.optString("name").ifBlank { null }

            return SrsStreamHealth(
                streamFound = true,
                publishActive = publishActive,
                recv30sKbps = recv30sKbps,
                recvBytes = recvBytes,
                frames = frames,
                hasVideo = video != null && video.length() > 0,
                matchedStreamName = matchedName,
                detail = "matched=${matchedName ?: targetStreamPath} recv30s=${recv30sKbps ?: -1}kbps recvBytes=${recvBytes ?: -1} frames=${frames ?: -1}"
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun extractSrsStreams(root: JSONObject): JSONArray {
        val directStreams = root.optJSONArray("streams")
        if (directStreams != null) {
            return directStreams
        }

        val data = root.opt("data")
        if (data is JSONArray) {
            return data
        }
        if (data is JSONObject) {
            data.optJSONArray("streams")?.let { return it }
        }

        return JSONArray()
    }

    private fun findMatchingSrsStream(streams: JSONArray, targetStreamPath: String): JSONObject? {
        val normalizedTargetPath = "/${targetStreamPath.trim('/')}"
        for (index in 0 until streams.length()) {
            val stream = streams.optJSONObject(index) ?: continue
            val derivedPath = buildSrsStreamPath(stream)
            if (derivedPath == normalizedTargetPath) {
                return stream
            }
        }
        return null
    }

    private fun buildSrsStreamPath(stream: JSONObject): String? {
        val url = stream.optString("url").trim().substringBefore('?')
        if (url.isNotBlank()) {
            return "/${url.trim('/')}"
        }

        val app = stream.optString("app").trim()
        val streamName = stream.optString("name").ifBlank {
            stream.optString("stream")
        }.trim()
        if (app.isBlank() || streamName.isBlank()) {
            return null
        }
        return "/$app/$streamName"
    }

    private fun optBooleanFlexible(source: Any?, key: String): Boolean {
        val value = when (source) {
            is JSONObject -> source.opt(key)
            else -> null
        } ?: return false

        return when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value.equals("true", ignoreCase = true) || value == "1"
            else -> false
        }
    }

    private fun optLongFlexible(source: JSONObject?, key: String): Long? {
        if (source == null || !source.has(key)) {
            return null
        }

        val value = source.opt(key)
        return when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull()
            else -> null
        }
    }
}
