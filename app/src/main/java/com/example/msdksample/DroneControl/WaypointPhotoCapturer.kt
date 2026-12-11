package com.example.msdksample

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.msdksample.logs.OperationLogger
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import android.os.SystemClock
import dji.sdk.keyvalue.key.GimbalKey
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.value.common.Attitude
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager

/**
 * 到达航点抓拍。
 *
 * 收到机载 0x79（航点到位）后延迟 [CAPTURE_DELAY_MS] 抓三帧图传画面，
 * 等飞机在点位上悬停稳住、画面不糊了再抓。
 *
 * 抓的是视频流本身，不切相机模式、不下快门，所以**不会打断正在进行的录像**。
 * JPEG 编码放到独立线程，避免阻塞相机回调线程（那会拖累推流和视觉处理）。
 *
 * 照片只落盘不上传，真正的上传由 VideoTransferManager 在停录、收到 1.1 指令后
 * 统一按批次做，见 `uploadPendingPhotos`。
 */
class WaypointPhotoCapturer(
    private val store: WaypointPhotoStore,
    private val cameraProvider: () -> CameraController?,
    private val enabledProvider: () -> Boolean,
    private val gimbalIndexProvider: () -> ComponentIndexType = { ComponentIndexType.LEFT_OR_MAIN }
) {

    companion object {
        private const val TAG = "WaypointPhoto"

        /** 到位后等悬停收敛再抓 */
        private const val CAPTURE_DELAY_MS = 300L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val encoder = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "wp-photo-encode").apply { isDaemon = true }
    }
    private var activeRequest: DroneCommProtocol.WpArrivedPayload? = null
    @Volatile private var released = false

    /** 状态提示（主线程回调） */
    var onStatus: ((String) -> Unit)? = null

    /** 抓拍成功（主线程回调），参数为落盘文件 */
    var onCaptured: ((File) -> Unit)? = null

    fun onWaypointArrived(request: DroneCommProtocol.WpArrivedPayload, onCaptureFinished: () -> Unit) {
        val stopNumber = request.stopNumber
        if (released) {
            onCaptureFinished()
            return
        }
        if (activeRequest != null) {
            if (activeRequest != request) {
                status("上一点位仍在抓拍，点位 $stopNumber 未抓拍")
                onCaptureFinished()
            }
            return
        }
        activeRequest = request

        fun finish() {
            activeRequest = null
            onCaptureFinished()
        }

        fun capture() {
            if (released) return
            if (!enabledProvider()) {
                status("媒体上传已关闭，跳过点位 $stopNumber 抓拍")
                finish()
                return
            }
            val camera = cameraProvider()
            if (camera == null) {
                status("相机未就绪，点位 $stopNumber 未抓拍")
                finish()
                return
            }

            val count = WaypointPhotoStore.PHOTOS_PER_WAYPOINT
            status("点位 $stopNumber 到位，正在抓拍 $count 张")
            camera.captureFrames(count) { snapshots ->
                finish()
                if (released) return@captureFrames
                if (snapshots.isEmpty()) {
                    status("点位 $stopNumber 抓拍失败：没有可用视频帧")
                    return@captureFrames
                }
                encoder.execute {
                    val saved = snapshots.mapIndexedNotNull { index, snapshot ->
                        runCatching {
                            val jpeg = YuvJpegEncoder.encodeI420ToJpeg(
                                data = snapshot.bytes,
                                offset = 0,
                                length = snapshot.bytes.size,
                                width = snapshot.width,
                                height = snapshot.height
                            ) ?: error("JPEG 编码返回空")
                            store.savePhoto(stopNumber, index + 1, jpeg)
                        }.onFailure {
                            Log.w(TAG, "点位 $stopNumber 第 ${index + 1} 张照片落盘失败", it)
                        }.getOrNull()
                    }
                    mainHandler.post {
                        if (released) return@post
                        status("点位 $stopNumber 抓拍完成 ${saved.size}/$count 张")
                        saved.forEach { onCaptured?.invoke(it) }
                    }
                }
            }
        }

        val target = request.targetPitch
        if (target == null) {
            mainHandler.postDelayed({ capture() }, CAPTURE_DELAY_MS)
            return
        }
        val start = SystemClock.elapsedRealtime()
        var stableSamples = 0
        val lastActual = AtomicReference<Double?>(null)
        val angleCheckComplete = AtomicBoolean(false)
        fun finishCheck(arrived: Boolean) {
            if (released || !angleCheckComplete.compareAndSet(false, true)) return
            if (!arrived) {
                val msg = "点位 $stopNumber 云台未到位：目标 ${target}°，实际 ${lastActual.get()?.let { "%.1f".format(it) } ?: "未知"}°"
                status(msg)
                OperationLogger.state("航点云台", msg)
            }
            mainHandler.postDelayed({ capture() }, CAPTURE_DELAY_MS)
        }
        fun poll() {
            if (released || angleCheckComplete.get()) return
            if (SystemClock.elapsedRealtime() - start >= 3000L) {
                finishCheck(false)
                return
            }
            try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(GimbalKey.KeyGimbalAttitude, gimbalIndexProvider()),
                object : CommonCallbacks.CompletionCallbackWithParam<Attitude> {
                    override fun onSuccess(value: Attitude?) {
                        if (angleCheckComplete.get()) return
                        val actual = value?.pitch
                        lastActual.set(actual)
                        stableSamples = if (actual != null && kotlin.math.abs(actual - target) <= 2.0) stableSamples + 1 else 0
                        if (stableSamples >= 2) finishCheck(true)
                        else mainHandler.postDelayed({ poll() }, 100L)
                    }
                    override fun onFailure(error: IDJIError) {
                        if (!angleCheckComplete.get()) mainHandler.postDelayed({ poll() }, 100L)
                    }
                }
            )
            } catch (e: Exception) {
                OperationLogger.state("航点云台", "读取点位 $stopNumber 角度失败：${e.message}")
                mainHandler.postDelayed({ poll() }, 100L)
            }
        }
        mainHandler.postDelayed({
            try {
                GimbalController(gimbalIndexProvider()).rotatePitch(target) { ok, detail ->
                    if (!ok) OperationLogger.state("航点云台", "点位 $stopNumber 转动指令失败：$detail")
                }
            } catch (e: Exception) {
                OperationLogger.state("航点云台", "点位 $stopNumber 转动指令异常：${e.message}")
            }
            poll()
        }, 200L)
        mainHandler.postDelayed({ finishCheck(false) }, 3000L)
    }

    fun release() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        cameraProvider()?.cancelFrameCapture()
        encoder.shutdown()
    }

    private fun status(message: String) {
        Log.i(TAG, message)
        mainHandler.post { if (!released) onStatus?.invoke(message) }
    }
}
