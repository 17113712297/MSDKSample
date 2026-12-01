package com.example.msdksample

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.msdksample.logs.OperationLogger
import dji.sdk.keyvalue.key.GimbalKey
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.sdk.keyvalue.value.common.Attitude
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager

/**
 * WaypointController
 *
 * 通过 PSDK 低速通道发送航点记录指令到 Jetson。
 * Jetson 收到后调用 waypoint_recorder_node 的 ROS 服务，并返回 ACK。
 *
 * CMD_RECORD_WAYPOINT (0x41) — 记录当前位姿为航点
 * CMD_SAVE_WAYPOINTS  (0x42) — 保存航点到文件
 * CMD_CLEAR_WAYPOINTS (0x43) — 清除内存中所有航点
 */
class WaypointController {

    companion object {
        private const val TAG = "WaypointController"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    var logCallback: ((String) -> Unit)? = null
    var gimbalIndexProvider: () -> ComponentIndexType = { ComponentIndexType.LEFT_OR_MAIN }

    fun recordWaypoint() {
        try {
        KeyManager.getInstance().getValue(
            KeyTools.createKey(GimbalKey.KeyGimbalAttitude, gimbalIndexProvider()),
            object : CommonCallbacks.CompletionCallbackWithParam<Attitude> {
                override fun onSuccess(value: Attitude?) {
                    val pitch = value?.pitch
                    if (pitch == null || !pitch.isFinite()) {
                        log("记录航点失败：云台俯仰角不可用")
                        return
                    }
                    log("CMD: record waypoint pitch=$pitch")
                    DroneControlService.sendFrame(DroneCommProtocol.encodeRecordWaypoint(pitch.toFloat()))
                }
                override fun onFailure(error: IDJIError) {
                    log("记录航点失败：读取云台角度失败 ${error.description()}")
                }
            }
        )
        } catch (e: Exception) {
            log("记录航点失败：读取云台角度异常 ${e.message}")
        }
    }

    fun recordMarkedWaypoint(marker: Int) {
        require(marker == 1 || marker == 2)
        val sent = java.util.concurrent.atomic.AtomicBoolean(false)
        fun send(pitch: Float?) {
            if (!sent.compareAndSet(false, true)) return
            log("CMD: record waypoint marker=$marker pitch=${pitch ?: "unavailable"}")
            DroneControlService.sendFrame(DroneCommProtocol.encodeMarkedWaypoint(marker, pitch))
        }
        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(GimbalKey.KeyGimbalAttitude, gimbalIndexProvider()),
                object : CommonCallbacks.CompletionCallbackWithParam<Attitude> {
                    override fun onSuccess(value: Attitude?) {
                        send(value?.pitch?.toFloat()?.takeIf { it.isFinite() })
                    }
                    override fun onFailure(error: IDJIError) {
                        log("标记采点：云台角度不可用，本航点不记录云台角度")
                        send(null)
                    }
                }
            )
        } catch (e: Exception) {
            log("标记采点：云台读取异常，本航点不记录云台角度")
            send(null)
        }
    }

    fun saveWaypoints() {
        log("CMD: save waypoints")
        DroneControlService.sendFrame(
            DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_SAVE_WAYPOINTS)
        )
    }

    fun clearWaypoints() {
        log("CMD: clear waypoints")
        DroneControlService.sendFrame(
            DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_CLEAR_WAYPOINTS)
        )
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        OperationLogger.state("航点指令", msg)
        mainHandler.post { logCallback?.invoke(msg) }
    }
}
