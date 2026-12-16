package com.example.msdksample

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dji.sdk.keyvalue.key.CameraKey
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.value.camera.CameraMode
import dji.sdk.keyvalue.value.camera.CameraVideoStreamSourceType
import dji.sdk.keyvalue.value.camera.VideoFrameRate
import dji.sdk.keyvalue.value.camera.VideoResolution
import dji.sdk.keyvalue.value.camera.VideoResolutionFrameRate
import dji.sdk.keyvalue.value.common.CameraLensType
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.sdk.keyvalue.value.common.EmptyMsg
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager
import dji.v5.manager.datacenter.MediaDataCenter
import dji.v5.manager.interfaces.ICameraStreamManager

class CameraController(
    private var cameraIndex: ComponentIndexType = ComponentIndexType.LEFT_OR_MAIN
) {

    /** 切换镜头后同步抓帧/推流使用的相机索引 */
    fun updateCameraIndex(index: ComponentIndexType) {
        if (index == ComponentIndexType.UNKNOWN || index == cameraIndex) return
        cameraIndex = index
        log("cameraIndex -> $index")
    }

    companion object {
        private const val TAG = "CameraController"
        private const val PHOTO_SETTLE_MS = 800L
        private const val RECORD_SETTLE_MS = 300L

        /** 一组抓帧的最长等待时间 */
        private const val CAPTURE_TIMEOUT_MS = 2_500L
        private const val CAPTURE_FRAME_INTERVAL_MS = 100L
    }

    /**
     * 航点抓拍快照。
     * bytes 是 YUV420_888 原始数据（I420 平面序），尺寸由 width/height 给出。
     */
    data class FrameSnapshot(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val capturedAtMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    var logCallback: ((String) -> Unit)? = null
    var streamDiagnostic: ((String) -> Unit)? = null
    private var lastFrameWidth = 0
    private var lastFrameHeight = 0
    private var lastFrameFormat: ICameraStreamManager.FrameFormat? = null

    private fun emitStreamDiagnostic(message: String) {
        runCatching { streamDiagnostic?.invoke(message) }
            .onFailure { Log.w(TAG, "相机诊断回调失败", it) }
    }

    var frameCallback: ((data: ByteArray, offset: Int, length: Int, width: Int, height: Int) -> Unit)? = null

    private var pendingCapture: PendingCapture? = null

    /**
     * 每组抓拍用一个临时监听，拿到所需帧数或超时后摘除。
     * 常驻的 [frameListener] 是给视觉降落用的，两者互不干扰。
     */
    private inner class PendingCapture(
        private val count: Int,
        private val onResult: (List<FrameSnapshot>) -> Unit
    ) : ICameraStreamManager.CameraFrameListener {
        private val lock = Any()
        private val frames = mutableListOf<FrameSnapshot>()
        private var finished = false
        private val timeout = Runnable { finish() }

        fun start() {
            mainHandler.postDelayed(timeout, CAPTURE_TIMEOUT_MS)
            runCatching {
                MediaDataCenter.getInstance().cameraStreamManager.addFrameListener(
                    cameraIndex,
                    ICameraStreamManager.FrameFormat.YUV420_888,
                    this
                )
            }.onFailure {
                Log.e(TAG, "注册抓帧监听失败", it)
                finish()
            }
        }

        override fun onFrame(
            frameData: ByteArray,
            offset: Int,
            length: Int,
            width: Int,
            height: Int,
            format: ICameraStreamManager.FrameFormat
        ) {
            val complete = synchronized(lock) {
                if (finished || frames.size >= count) return
                val now = SystemClock.elapsedRealtime()
                val previous = frames.lastOrNull()
                if (previous != null && now - previous.capturedAtMs < CAPTURE_FRAME_INTERVAL_MS) return
                val bytes = runCatching { frameData.copyOfRange(offset, offset + length) }
                    .onFailure { Log.w(TAG, "抓帧数据拷贝失败", it) }
                    .getOrNull() ?: return
                frames += FrameSnapshot(bytes, width, height, now)
                frames.size == count
            }
            if (complete) mainHandler.post { finish() }
        }

        fun finish() {
            val snapshots = synchronized(lock) {
                if (finished) return
                finished = true
                frames.toList()
            }
            mainHandler.removeCallbacks(timeout)
            pendingCapture = null
            runCatching { MediaDataCenter.getInstance().cameraStreamManager.removeFrameListener(this) }
                .onFailure { Log.w(TAG, "摘除抓帧监听失败", it) }
            onResult(snapshots)
        }
    }

    private val frameListener = object : ICameraStreamManager.CameraFrameListener {
        override fun onFrame(
            frameData: ByteArray,
            offset: Int,
            length: Int,
            width: Int,
            height: Int,
            format: ICameraStreamManager.FrameFormat
        ) {
            if (width != lastFrameWidth || height != lastFrameHeight || format != lastFrameFormat) {
                lastFrameWidth = width; lastFrameHeight = height; lastFrameFormat = format
                emitStreamDiagnostic("FRAME_FORMAT camera=$cameraIndex width=$width height=$height format=$format offset=$offset length=$length buffer=${frameData.size}")
            }
            frameCallback?.invoke(frameData, offset, length, width, height)
        }
    }

    fun startVideoStream() {
        log("CMD: startVideoStream")
        lastFrameWidth = 0; lastFrameHeight = 0; lastFrameFormat = null
        emitStreamDiagnostic("STREAM_REGISTER_REQUEST camera=$cameraIndex format=YUV420_888")
        try {
            MediaDataCenter.getInstance().cameraStreamManager.addFrameListener(
                cameraIndex,
                ICameraStreamManager.FrameFormat.YUV420_888,
                frameListener
            )
            log("视频帧监听器注册成功")
            emitStreamDiagnostic("STREAM_REGISTER_OK camera=$cameraIndex，后续需实际帧回调确认")
        } catch (e: Exception) {
            Log.e(TAG, "❌ 注册视频帧监听器失败: ${e.message}", e)
            log("流注册异常: ${e.message}")
            emitStreamDiagnostic("STREAM_REGISTER_ERROR camera=$cameraIndex error=${e.javaClass.simpleName}:${e.message}")
        }
    }

    fun stopVideoStream() {
        log("CMD: stopVideoStream")
        emitStreamDiagnostic("STREAM_REMOVE_REQUEST camera=$cameraIndex")
        try {
            MediaDataCenter.getInstance().cameraStreamManager.removeFrameListener(frameListener)
            emitStreamDiagnostic("STREAM_REMOVE_OK camera=$cameraIndex")
        } catch (error: Exception) {
            emitStreamDiagnostic("STREAM_REMOVE_ERROR camera=$cameraIndex error=${error.message}")
            throw error
        }
    }

    /**
     * 在主线程请求一组图传帧。超时会返回已收到的帧，录像期间也可以抓帧。
     */
    fun captureFrames(count: Int, onResult: (List<FrameSnapshot>) -> Unit) {
        if (pendingCapture != null) {
            mainHandler.post { onResult(emptyList()) }
            return
        }
        val capture = PendingCapture(count, onResult)
        pendingCapture = capture
        capture.start()
    }

    fun cancelFrameCapture() {
        pendingCapture?.finish()
    }

    fun setMode(isPhoto: Boolean, onResult: (Boolean, String) -> Unit) {
        val mode = if (isPhoto) CameraMode.PHOTO_NORMAL else CameraMode.VIDEO_NORMAL
        log("CMD: setMode ${if (isPhoto) "PHOTO" else "VIDEO"}")

        KeyManager.getInstance().setValue(
            KeyTools.createKey(CameraKey.KeyCameraMode, cameraIndex),
            mode,
            object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    log("setMode OK")
                    onResult(true, "OK")
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("setMode FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    fun shootPhoto(onResult: (Boolean, String) -> Unit) {
        log("CMD: shootPhoto")
        KeyManager.getInstance().performAction(
            KeyTools.createKey(CameraKey.KeyStartShootPhoto, cameraIndex),
            object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                override fun onSuccess(value: EmptyMsg?) {
                    mainHandler.postDelayed({
                        log("shootPhoto OK")
                        onResult(true, "OK")
                    }, PHOTO_SETTLE_MS)
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("shootPhoto FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    fun startRecord(onResult: (Boolean, String) -> Unit) {
        log("CMD: startRecord")
        KeyManager.getInstance().performAction(
            KeyTools.createKey(CameraKey.KeyStartRecord, cameraIndex),
            object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                override fun onSuccess(value: EmptyMsg?) {
                    mainHandler.postDelayed({
                        log("startRecord OK")
                        onResult(true, "OK")
                    }, RECORD_SETTLE_MS)
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("startRecord FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    fun stopRecord(onResult: (Boolean, String) -> Unit) {
        log("CMD: stopRecord")
        KeyManager.getInstance().performAction(
            KeyTools.createKey(CameraKey.KeyStopRecord, cameraIndex),
            object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                override fun onSuccess(value: EmptyMsg?) {
                    mainHandler.postDelayed({
                        log("stopRecord OK")
                        onResult(true, "OK")
                    }, RECORD_SETTLE_MS)
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("stopRecord FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    // ⭐ 深度重构点：参数显式依赖 lensCode，与外部状态解耦；增加红外镜头拦截
    fun setVideoCfg(lensCode: Byte, resCode: Byte, fpsCode: Byte, onResult: (Boolean, String) -> Unit) {
        val lens = mapLensCodeToCameraLensType(lensCode)

        // 【核心保护机制】：多镜头模组中的红外相机分辨率被硬件锁死在 640x512，拒绝更改
        if (lens == CameraLensType.CAMERA_LENS_THERMAL) {
            log("CMD: setVideoCfg 拦截 - 当前在红外画面，分辨率固定不支持修改")
            onResult(false, "红外镜头不支持修改分辨率")
            return
        }

        val res = mapResolution(resCode) ?: run {
            onResult(false, "未知的辨率代码")
            return
        }
        val fps = mapFrameRate(fpsCode) ?: run {
            onResult(false, "未知的帧率代码")
            return
        }

        log("CMD: setVideoCfg res=$res fps=$fps lens=$lens")
        val combo = VideoResolutionFrameRate(res, fps)

        KeyManager.getInstance().setValue(
            KeyTools.createCameraKey(CameraKey.KeyVideoResolutionFrameRate, cameraIndex, lens),
            combo,
            object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    log("setVideoCfg OK")
                    onResult(true, "OK")
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    // 增加对【录制中】这种高发冲突状态的拦截提示
                    if (msg.contains("recording", ignoreCase = true) || msg.contains("busy", ignoreCase = true)) {
                        log("setVideoCfg FAIL: 正在录制中无法切换分辨率")
                        onResult(false, "录制中，无法切换")
                    } else {
                        log("setVideoCfg FAIL: $msg")
                        onResult(false, msg)
                    }
                }
            }
        )
    }

    private fun mapLensCodeToCameraLensType(code: Byte): CameraLensType = when (code) {
        DroneCommProtocol.CAM_LENS_ZOOM     -> CameraLensType.CAMERA_LENS_ZOOM
        DroneCommProtocol.CAM_LENS_INFRARED -> CameraLensType.CAMERA_LENS_THERMAL
        else                                -> CameraLensType.CAMERA_LENS_WIDE
    }

    private fun mapResolution(code: Byte): VideoResolution? = when (code) {
        DroneCommProtocol.CAM_RES_1920X1080 -> VideoResolution.RESOLUTION_1920x1080
        DroneCommProtocol.CAM_RES_3840X2160 -> VideoResolution.RESOLUTION_3840x2160
        DroneCommProtocol.CAM_RES_2720X1530 -> VideoResolution.RESOLUTION_2720x1530
        else -> null
    }

    private fun mapFrameRate(code: Byte): VideoFrameRate? = when (code) {
        DroneCommProtocol.CAM_FPS_24 -> VideoFrameRate.RATE_24FPS
        DroneCommProtocol.CAM_FPS_25 -> VideoFrameRate.RATE_25FPS
        DroneCommProtocol.CAM_FPS_30 -> VideoFrameRate.RATE_30FPS
        DroneCommProtocol.CAM_FPS_48 -> VideoFrameRate.RATE_48FPS
        DroneCommProtocol.CAM_FPS_50 -> VideoFrameRate.RATE_50FPS
        DroneCommProtocol.CAM_FPS_60 -> VideoFrameRate.RATE_60FPS
        else -> null
    }

    fun setLensAndZoom(
        lensCode: Byte, shouldSetRatio: Boolean, ratio: Float,
        onResult: (Boolean, String) -> Unit
    ) {
        val streamSource = mapLensToStreamSource(lensCode) ?: run {
            onResult(false, "unknown lens code: 0x${lensCode.toUByte().toString(16)}")
            return
        }
        val willSetRatio = shouldSetRatio && lensCode == DroneCommProtocol.CAM_LENS_ZOOM
        log("CMD: setLens stream=$streamSource " +
                if (willSetRatio) "ratio=$ratio" else "(no ratio change)")

        KeyManager.getInstance().setValue(
            KeyTools.createKey(CameraKey.KeyCameraVideoStreamSource, cameraIndex),
            streamSource,
            object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    log("setLens OK ($streamSource)")
                    if (willSetRatio) {
                        setZoomRatio(ratio, onResult)
                    } else {
                        onResult(true, "OK")
                    }
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("setLens FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    private fun setZoomRatio(ratio: Float, onResult: (Boolean, String) -> Unit) {
        KeyManager.getInstance().setValue(
            KeyTools.createCameraKey(
                CameraKey.KeyCameraZoomRatios,
                cameraIndex,
                CameraLensType.CAMERA_LENS_ZOOM
            ),
            ratio.toDouble(),
            object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    log("setZoomRatio OK: $ratio")
                    onResult(true, "OK")
                }
                override fun onFailure(error: IDJIError) {
                    val msg = error.description() ?: error.errorCode()
                    log("setZoomRatio FAIL: $msg")
                    onResult(false, msg)
                }
            }
        )
    }

    private fun mapLensToStreamSource(code: Byte): CameraVideoStreamSourceType? = when (code) {
        DroneCommProtocol.CAM_LENS_WIDE     -> CameraVideoStreamSourceType.WIDE_CAMERA
        DroneCommProtocol.CAM_LENS_ZOOM     -> CameraVideoStreamSourceType.ZOOM_CAMERA
        DroneCommProtocol.CAM_LENS_INFRARED -> CameraVideoStreamSourceType.INFRARED_CAMERA
        else -> null
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        mainHandler.post { logCallback?.invoke(msg) }
    }
}
