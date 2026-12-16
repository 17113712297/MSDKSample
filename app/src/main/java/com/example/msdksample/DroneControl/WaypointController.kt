package com.example.msdksample

import android.os.Handler
import android.os.SystemClock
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

    private val commandState = WaypointCommandState()
    var onStateChanged: (() -> Unit)? = null
    /** 航点指令不再互斥：界面层与 ModeController 的 blocked 判断统一走这里，恒为 false。 */
    val isCommandBlocked: Boolean get() = false
    val statusMessage: String
        get() {
            val action = when (commandState.command) {
                0x41 -> "记录航点"
                0x42 -> "保存航线"
                else -> "清空航点"
            }
            val late = if (commandState.lateAck) "迟到回执：" else ""
            return when (commandState.phase) {
                WaypointCommandState.Phase.PREPARING -> if (commandState.command == 0x41) "正在读取云台角度，请等待…" else "正在准备$action…"
                WaypointCommandState.Phase.WAITING -> "$action 已发送，等待机载确认…"
                WaypointCommandState.Phase.UNCONFIRMED -> "$action 超时未确认；请检查连接，等待回执，勿重复操作"
                WaypointCommandState.Phase.IDLE -> when (commandState.result) {
                    WaypointCommandState.Result.RECORDED -> "${late}航点已加入机载内存，请保存航线写入文件"
                    WaypointCommandState.Result.SAVED -> "${late}航线已保存到 YAML 文件"
                    WaypointCommandState.Result.CLEARED -> "${late}机载内存航点已清空"
                    WaypointCommandState.Result.FAILED -> "$late$action 失败，请检查日志"
                    WaypointCommandState.Result.PREPARE_FAILED -> "未发送航点：云台角度读取失败或超时"
                    else -> ""
                }
            }
        }
    private val commandTimeout = Runnable {
        if (commandState.expire(SystemClock.elapsedRealtime())) publishState()
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post { action() }
    }

    private fun begin(cmd: Byte): Long? {
        if (DroneControlService.modeController?.collectStopPending == true) {
            log("正在结束采点，请等待机载确认")
            return null
        }
        val token = commandState.begin(cmd.toInt() and 0xFF, SystemClock.elapsedRealtime())
            ?: commandState.beginAfterRelease(cmd.toInt() and 0xFF, SystemClock.elapsedRealtime())
        if (token == null) {
            log(statusMessage)
            return null
        }
        armTimeout()
        publishState()
        return token
    }

    private fun armTimeout() {
        mainHandler.removeCallbacks(commandTimeout)
        mainHandler.postDelayed(commandTimeout, WaypointCommandState.TIMEOUT_MS)
    }

    private fun publishState() {
        if (!commandState.blocked) mainHandler.removeCallbacks(commandTimeout)
        log(statusMessage)
        onStateChanged?.invoke()
    }

    fun recordWaypoint() = record(null)

    fun recordMarkedWaypoint(marker: Int) {
        require(marker == 1 || marker == 2)
        record(marker)
    }

    private fun record(marker: Int?) = onMain {
        // Acquire before the asynchronous SDK call; every record entry shares this gate.
        val token = begin(DroneCommProtocol.CMD_RECORD_WAYPOINT) ?: return@onMain
        fun send(pitch: Float?) = onMain sendAction@ {
            if (!commandState.markSent(token, SystemClock.elapsedRealtime())) return@sendAction
            armTimeout()
            publishState()
            DroneControlService.sendFrame(if (marker == null) {
                DroneCommProtocol.encodeRecordWaypoint(requireNotNull(pitch))
            } else DroneCommProtocol.encodeMarkedWaypoint(marker, pitch))
        }
        fun unavailable() = onMain {
            if (marker != null) {
                send(null)
            } else if (commandState.cancelPreparation(token)) publishState()
        }
        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(GimbalKey.KeyGimbalAttitude, gimbalIndexProvider()),
                object : CommonCallbacks.CompletionCallbackWithParam<Attitude> {
                    override fun onSuccess(value: Attitude?) {
                        val pitch = value?.pitch?.toFloat()?.takeIf { it.isFinite() }
                        if (pitch == null) unavailable() else send(pitch)
                    }
                    override fun onFailure(error: IDJIError) {
                        unavailable()
                    }
                }
            )
        } catch (e: Exception) {
            unavailable()
        }
    }

    fun saveWaypoints() = sendSimple(DroneCommProtocol.CMD_SAVE_WAYPOINTS)

    fun clearWaypoints() = sendSimple(DroneCommProtocol.CMD_CLEAR_WAYPOINTS)

    private fun sendSimple(cmd: Byte) = onMain {
        val token = begin(cmd) ?: return@onMain
        if (!commandState.markSent(token, SystemClock.elapsedRealtime())) return@onMain
        armTimeout()
        publishState()
        DroneControlService.sendFrame(DroneCommProtocol.encodeSimple(cmd))
    }

    /** Both legacy and standard ACK frames arrive here on the main thread. */
    fun onCommandAck(cmd: Byte, success: Boolean) = onMain {
        if (commandState.onAck(cmd.toInt() and 0xFF, success)) publishState()
    }

    private fun log(msg: String) {
        Log.i(TAG, msg)
        OperationLogger.state("航点指令", msg)
        mainHandler.post { logCallback?.invoke(msg) }
    }
}
