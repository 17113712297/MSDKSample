package com.example.msdksample

import android.os.Handler
import android.os.SystemClock
import dji.sdk.keyvalue.value.common.EmptyMsg
import android.os.HandlerThread
import android.util.Log
import com.example.msdksample.logs.OperationLogger
import dji.sdk.keyvalue.key.BatteryKey
import dji.sdk.keyvalue.key.CameraKey
import dji.sdk.keyvalue.key.FlightControllerKey
import dji.sdk.keyvalue.key.GimbalKey
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.sdk.keyvalue.value.camera.CameraVideoStreamSourceType
import dji.sdk.keyvalue.value.common.Velocity3D
import dji.sdk.keyvalue.value.flightcontroller.FlightCoordinateSystem
import dji.sdk.keyvalue.value.flightcontroller.FlightMode
import dji.sdk.keyvalue.value.flightcontroller.RemoteControllerFlightMode
import dji.sdk.keyvalue.value.flightcontroller.FlightControlAuthorityChangeReason
import dji.sdk.keyvalue.value.flightcontroller.FlightControlAuthority
import dji.sdk.keyvalue.value.flightcontroller.RollPitchControlMode
import dji.sdk.keyvalue.value.flightcontroller.VerticalControlMode
import dji.sdk.keyvalue.value.flightcontroller.VirtualStickFlightControlParam
import dji.sdk.keyvalue.value.flightcontroller.YawControlMode
import dji.sdk.keyvalue.value.gimbal.GimbalAngleRotation
import dji.sdk.keyvalue.value.gimbal.GimbalAngleRotationMode
import dji.sdk.keyvalue.value.gimbal.GimbalMode
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager
import dji.v5.manager.aircraft.virtualstick.VirtualStickManager
import dji.v5.manager.aircraft.virtualstick.VirtualStickState
import dji.v5.manager.aircraft.virtualstick.VirtualStickStateListener
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// =========================================================================
// 状态枚举定义 (对外公开)
// =========================================================================
enum class TaskState { INACTIVE, LANDING_PREP, LANDING }

class LandingController(private val operations: VisionOperationGate) {

    companion object {
        const val TAG = "LandingController"
        const val CONTROL_INTERVAL     = 50L
        const val TELEMETRY_INTERVAL   = 500L
        /**
         * 航向对齐超时。
         *
         * 由 15 s 放宽到 25 s：返航掉头需要 180° 时，旧机巢视觉帧率约 2 fps，
         * 15 s 只能转过 135° 左右就中止；加入"失帧保持 300 ms"后正常 12~13 s 完成，
         * 但帧率掉到 1.5~1.7 fps 时需要 18~20 s。25 s 只作为兜底，正常根本走不到。
         * 视觉阶段由总任务超时统一限制。
         */
        const val ALIGN_YAW_TIMEOUT_MS = 25_000L
        /** 视觉丢码容忍：5 s → 8 s（低空偶发丢帧不再直接中止） */
        const val VISION_STALE_MS      = 8_000L
        const val VISION_HOLD_MS       = 200L
        const val INITIAL_SEARCH_TIMEOUT_MS = 20_000L
        /** 视觉降落任务总超时：120 s → 180 s（下降速度本身较慢） */
        const val MISSION_TIMEOUT_MS   = 180_000L
    }

    // =========================================================================
    // 对外暴露的回调接口
    // =========================================================================
    var onTaskStateChanged: ((TaskState) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onMessage: ((String) -> Unit)? = null
    var onSpeedUpdate: ((velX: Double, velY: Double, velZ: Double) -> Unit)? = null
    var onYawRateUpdate: ((yawRate: Double) -> Unit)? = null
    var onBatteryUpdate: ((pct: Int) -> Unit)? = null
    var onLandingSucceed: (() -> Unit)? = null
    var onDockTypeLocked: ((LandingDockType) -> Unit)? = null

    /** 供界面常显的降落实时指标（500 ms 一次） */
    data class LandingTelemetry(
        val phase: String,
        val clearanceM: Double,
        val radialCm: Double,
        val yawDeg: Double,
        val aligned: Boolean,
        val throttle: Double,
        val fps: Double,
        val blocking: String
    )

    var onLandingTelemetry: ((LandingTelemetry) -> Unit)? = null
    /** 任务中止原因（非正常完成），供界面常驻显示 */
    var onMissionStopped: ((String) -> Unit)? = null
    var onPreparationStarted: (() -> Unit)? = null
    val dockSession = LandingDockSession()
    private var operationLease: VisionOperationGate.Lease? = null
    private var announcedDockType: LandingDockType? = null
    private var pendingStartResult: ((Boolean) -> Unit)? = null

    var currentCameraIndex: ComponentIndexType = ComponentIndexType.LEFT_OR_MAIN

    // =========================================================================
    // 数据结构与状态引用
    // =========================================================================
    private data class AircraftState(
        val isFlying: Boolean        = false,
        val altitude: Double         = 999.0,
        val ultrasonicHeight: Double = 999.0,
        val pitch: Double            = Double.NaN,
        val roll: Double             = Double.NaN,
        val yaw: Double              = Double.NaN,
        val velX: Double             = Double.NaN,
        val velY: Double             = Double.NaN,
        val velZ: Double             = Double.NaN,
        val gimbalPitch: Double      = Double.NaN,
        val gimbalRoll: Double       = Double.NaN,
        val gimbalRelativeYaw: Double = Double.NaN,
        val sampledAt: Long = 0L
    )
    private val aircraftStateRef = AtomicReference(AircraftState())

    private data class VisionMeasurement(
        val dockType: LandingDockType? = null,
        val sessionId: Long? = null,
        val targetId:  Int    = -1,
        val errX:      Double = Double.NaN,
        val errY:      Double = Double.NaN,
        val depthZ:    Double = Double.NaN,
        val yawDeg:    Double = Double.NaN,
        val timestamp: Long   = 0L,
        val legacyQuality: LegacyPoseQuality? = null
    )
    private val visionRef = AtomicReference(VisionMeasurement())
    private val visionDiagnosticRef = AtomicReference<LandingVisionDiagnostic?>(null)
    private data class VisionInput(val sessionId: Long, val timestamp: Long, val width: Int, val height: Int, val frames: Long)
    private val visionInputRef = AtomicReference<VisionInput?>(null)
    private var lastSearchGateLogMs = 0L
    private val traceLimiter = LandingTraceLimiter()
    private val traceRecordSequence = AtomicLong(0L)
    private val frameFlow = LandingFrameFlow()
    @Volatile private var diagnosticSessionId = 0L
    @Volatile private var diagnosticStartedMs = 0L
    @Volatile private var observedRemoteMode: RemoteControllerFlightMode? = null
    @Volatile private var observedCameraSource: CameraVideoStreamSourceType? = null
    private var tracePhase = MissionState.IDLE
    private var tracePhaseStartedMs = 0L
    private var traceLastCycleMs = 0L
    private var traceCycles = 0L
    private var traceFreshMeasurements = 0L
    private var traceWaitCycles = 0L
    private var traceInvalidations = 0L
    private var traceMaxCycleGapMs = 0L
    private var traceZeroRequests = 0L
    private var traceSendFailures = 0L
    private var traceFinalStatus = "尚未交接"
    private val visionInvalidation = AtomicLong()
    private var consumedVisionInvalidation = 0L

    private enum class MissionState { IDLE, SEARCHING, ALIGN_YAW, LANDING, FINAL_LANDING, WAIT_MOTORS_OFF }

    private fun isFinalPhase(): Boolean = missionState == MissionState.FINAL_LANDING ||
        missionState == MissionState.WAIT_MOTORS_OFF

    private val taskStateRef = AtomicReference(TaskState.INACTIVE)
    @Volatile private var missionState        = MissionState.IDLE
    @Volatile private var alignYawStartTimeMs = 0L

    private var validVisionFrameCount = 0
    private val REQUIRED_STABLE_FRAMES = 10
    @Volatile private var isVirtualStickActive = false
    @Volatile private var landingStartTimeMs = 0L
    private var lastValidVisionTimeMs = 0L
    private var lastAlignYawLogTime = 0L

    // 追踪进入最终阶段和超声波丢帧的绝对生命周期
    @Volatile private var enterLandingStateTimeMs = 0L
    private var ultrasonicInvalidFrameCount = 0

    @Volatile private var lastKnownFlightMode: String = ""
    private val flightModeListener = object : CommonCallbacks.KeyListener<FlightMode> {
        override fun onValueChange(oldValue: FlightMode?, newValue: FlightMode?) {
            val name = newValue?.name ?: ""
            lastKnownFlightMode = name
            if (isControlBusy()) recordLandingDiagnostic("降落状态", "FLIGHT_MODE old=$oldValue new=$newValue")
            if (taskStateRef.get() == TaskState.LANDING && name.isNotEmpty()) {
                val finalModeAllowed = isFinalPhase() &&
                    (name == "AUTO_LANDING" || name == "LANDING")
                // 正常触地也会退出 AUTO_LANDING，不能仅凭模式变化取消着陆。
                if (!finalModeAllowed && !isAllowedFlightMode(name)) {
                    Log.w(TAG, "🛑 检测到非白名单模式 ($name),判定为飞手接管")
                    stopMission("飞手切挡接管 ($name)")
                }
            }
        }
    }

    private val remoteModeListener = object : CommonCallbacks.KeyListener<RemoteControllerFlightMode> {
        override fun onValueChange(oldValue: RemoteControllerFlightMode?, newValue: RemoteControllerFlightMode?) {
            observedRemoteMode = newValue
            if (isControlBusy()) recordLandingDiagnostic("降落状态", "RC_MODE old=$oldValue new=$newValue")
            if (taskStateRef.get() != TaskState.INACTIVE && newValue != RemoteControllerFlightMode.P) {
                stopMission("遥控器切出 N 挡或挡位状态不可用 (${newValue?.name ?: "未知"})")
            }
        }
    }

    // 控制参数
    private val KP_XY           = 0.8
    private val KP_Z_VEL        = 1.2
    private val MAX_XY_VEL      = 0.15
    private val MAX_DESCEND_VEL = -0.25
    // 下降速度曲线（到交接高度之前的纯下降段）：
    //   v = clamp(DESCENT_K × 离交接高度, DESCENT_VEL_MIN, DESCENT_VEL_MAX)
    // 原为 0.20 / 0.05~0.20；现调整为 0.25 / 0.08~0.22 —— 实测 2.4 m 的下降从 ~18.5 s 缩到 ~14.7 s。
    // 交接点（起落架间隙 0.50 m）、对中门限、800 ms 稳定判定均未改动，末段仍是低速。
    private val DESCENT_K         = 0.25
    private val DESCENT_VEL_MAX   = 0.22
    private val DESCENT_VEL_MIN   = 0.08
    // 偏中蠕降档：径向 5 cm 以外、或航向 ≥3° 时，只要门还开着就慢速下降，
    // 避免"差几厘米就完全悬停"；速度降到 0.03~0.05 m/s，200 ms 一帧只走 1 cm。
    private val DESCENT_CREEP_MAX = 0.05
    private val DESCENT_CREEP_MIN = 0.03
    private val TILT_LIMIT_DEG  = 15.0
    private val DT              = CONTROL_INTERVAL / 1000.0
    private val MAX_XY_ACCEL    = 0.25
    private val MAX_Z_ACCEL     = 0.25
    private val MAX_YAW_ACCEL   = 30.0

    private var cmdPitch    = 0.0
    private var cmdRoll     = 0.0
    private var cmdYaw      = 0.0
    private var cmdThrottle = 0.0
    private val alignmentGate = LandingAlignmentGate()
    /** 最近视觉有效帧速率，用于"高帧率才允许大角度快转"（见 ALIGN_YAW_FAST_MIN_FPS） */
    private val frameRate = FrameRateEstimator()
    private var holdYawLogMs = 0L
    @Volatile private var downwardCameraReady = false
    private var gimbalStableSinceMs = 0L
    private var gimbalPrepareStartedMs = 0L
    private var searchStartedMs = 0L
    private var authorityRequestedMs = 0L
    @Volatile private var authorityConfirmed = false
    private data class StickObservation(val enabled: Boolean = false, val advanced: Boolean = false,
                                        val msdkOwner: Boolean = false, val timestamp: Long = 0L)
    private val stickObservation = AtomicReference(StickObservation())
    private var handoffStableSinceMs = 0L
    private var finalLandingStartedMs = 0L
    private var finalLandingAccepted = false
    private val confirmationRequest = LandingCommandRequest()
    private val finalReleaseRequest = LandingCommandRequest()
    private val finalStartRequest = LandingCommandRequest()
    private var lastFinalStatusLogMs = 0L
    private var finalCompleteSinceMs = 0L
    private var motorsWaitStartedMs = 0L
    private var finalWarningSent = false
    private var motorWarningSent = false
    private var confirmationAttempts = 0
    private var confirmationRequestedMs = 0L
    private var observedAutoLanding = false
    private var autoLandingMissingSinceMs = 0L
    /** 下降阶段状态日志节流 */
    private var lastLandingStatusLogMs = 0L
    /** 界面指标节流 */
    private var lastTelemetryMs = 0L
    private val descentWatchdog = LandingDescentWatchdog()
    private val legacyHoverGate = LegacyHoverHandoffGate()
    private val legacyProgress = LegacyAlignmentProgress()
    private var legacyHoverStartedMs = 0L
    /** 低空兜底：交接高度附近的下降停滞计时（3.5 s 无 2 cm 进展 → 带偏差交接） */
    private var lowAltStallSinceMs = 0L
    private var lowAltStallDepth = Double.NaN
    @Volatile private var missionGeneration = 0
    @Volatile private var stopping = false
    private val enableRequest = LandingCommandRequest()
    private val stopDisableRequest = LandingCommandRequest()
    private val stopCancelRequest = LandingCommandRequest()
    private val enablePending: Boolean get() = enableRequest.pending
    private val stopDisablePending: Boolean get() = stopDisableRequest.pending
    private val stopCancelPending: Boolean get() = stopCancelRequest.pending
    private var stopStickConfirmed = false
    private var stopLandingConfirmed = false
    private var stopDisableAgain = false
    private var stopStartedMs = 0L
    private var lastStopRequestMs = 0L
    private var stopReleaseAttempts = 0
    private var stopRecoveryWarningSent = false
    private var observedStickEnabled: Boolean? = null
    private var observedStickAtMs = 0L
    private val stickStateListener = object : VirtualStickStateListener {
        override fun onVirtualStickStateUpdate(stickState: VirtualStickState) {
            synchronized(this@LandingController) {
                observedStickEnabled = stickState.isVirtualStickEnable
                observedStickAtMs = SystemClock.elapsedRealtime()
                val observation = StickObservation(stickState.isVirtualStickEnable,
                    stickState.isVirtualStickAdvancedModeEnabled,
                    stickState.currentFlightControlAuthorityOwner == FlightControlAuthority.MSDK, observedStickAtMs)
                stickObservation.set(observation)
                if (isControlBusy()) diagnosticLimited("authority") {
                    "AUTHORITY enabled=${observation.enabled} advanced=${observation.advanced} " +
                        "owner=${stickState.currentFlightControlAuthorityOwner} confirmed=$authorityConfirmed"
                }
                if (stopping) {
                    stopStickConfirmed = !stickState.isVirtualStickEnable
                    refreshStopCompletion()
                } else if (authorityConfirmed && taskStateRef.get() == TaskState.LANDING && !isFinalPhase() &&
                    !LandingSafetyPolicy.authorityValid(observation.enabled, observation.advanced, observation.msdkOwner)) {
                    val generation = missionGeneration
                    controlHandler.post {
                        if (generation == missionGeneration && !isFinalPhase()) stopMission("SDK 已报告视觉控制权丢失")
                    }
                }
            }
        }

        override fun onChangeReasonUpdate(reason: FlightControlAuthorityChangeReason) {
            Log.i(TAG, "控制权变化原因: $reason")
            if (isControlBusy()) recordLandingDiagnostic("降落状态", "AUTHORITY_REASON reason=$reason")
            if (authorityConfirmed && taskStateRef.get() == TaskState.LANDING && !isFinalPhase() &&
                reason != FlightControlAuthorityChangeReason.MSDK_REQUEST &&
                reason != FlightControlAuthorityChangeReason.UNKNOWN) {
                val generation = missionGeneration
                controlHandler.post {
                    if (generation == missionGeneration && !isFinalPhase()) stopMission("SDK 控制权异常移交: $reason")
                }
            }
        }
    }

    private var lastUiYawDeg  = Double.NaN
    private var lastUiYawTime = 0L

    // 线程、Runnable 与看门狗
    private val controlThread = HandlerThread("FlightControlThread", android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
    private val controlHandler: Handler

    @Volatile private var lastCmdSendTime = 0L
    private var watchdogTimer: Timer? = null

    private val flightControlRunnable = object : Runnable {
        override fun run() {
            if (taskStateRef.get() != TaskState.LANDING) return
            try {
                pollFlightStatusSync()
                executeLandingStateMachine()
            } catch (e: Exception) {
                Log.e(TAG, "飞控线程异常", e)
                recordLandingDiagnostic("降落异常", "CONTROL_EXCEPTION ${e.stackTraceToString().take(1000)}")
                stopMission("控制逻辑崩溃")
            } finally {
                if (taskStateRef.get() == TaskState.LANDING) {
                    controlHandler.postDelayed(this, CONTROL_INTERVAL)
                }
            }
        }
    }

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            try {
                recoverStopRelease()
                if (taskStateRef.get() != TaskState.LANDING) pollFlightStatusSync()
                pollTelemetryToUI()
                traceRuntime(SystemClock.elapsedRealtime(), aircraftStateRef.get())
            } catch (error: Exception) {
                if (isControlBusy()) diagnosticLimited("telemetry-loop-error") {
                    "TELEMETRY_LOOP_EXCEPTION ${error.javaClass.simpleName}:${error.message}"
                }
            }
            finally { controlHandler.postDelayed(this, TELEMETRY_INTERVAL) }
        }
    }

    // =========================================================================
    // 初始化块
    // =========================================================================
    init {
        controlThread.start()
        controlHandler = Handler(controlThread.looper)
        controlHandler.post(telemetryRunnable)
        runCatching {
            KeyManager.getInstance().listen(KeyTools.createKey(FlightControllerKey.KeyFlightMode), this, flightModeListener)
        }
        runCatching {
            KeyManager.getInstance().listen(KeyTools.createKey(FlightControllerKey.KeyRemoteControllerFlightMode), this, remoteModeListener)
        }
        runCatching { VirtualStickManager.getInstance().setVirtualStickStateListener(stickStateListener) }
            .onFailure { Log.w(TAG, "无法监听虚拟摇杆状态，释放恢复仅依赖接口应答", it) }
    }

    // =========================================================================
    // 公开 API
    // =========================================================================
    fun getTaskState(): TaskState = taskStateRef.get()
    fun isControlBusy(): Boolean = taskStateRef.get() != TaskState.INACTIVE || stopping
    fun canProcessVision(): Boolean = taskStateRef.get() == TaskState.LANDING && downwardCameraReady && !isFinalPhase()

    fun updateVisionData(result: LandingVisionResult) {
        if (taskStateRef.get() != TaskState.INACTIVE && dockSession.accepts(result.sessionId, result.dockType)) {
            visionRef.set(VisionMeasurement(result.dockType, result.sessionId, result.targetId,
                result.errX, result.errY, result.depthZ, result.yawDeg, result.timestamp, result.legacyQuality))
        } else if (isControlBusy()) {
            diagnosticLimited("result-dropped") {
                "VISION_RESULT_IGNORED incomingSession=${result.sessionId} incomingType=${result.dockType} " +
                    "activeSession=${dockSession.activeId()} locked=${dockSession.lockedType()} timestamp=${result.timestamp}"
            }
        }
    }

    fun noteFrameEvent(event: LandingFrameEvent, timestamp: Long = SystemClock.elapsedRealtime(),
        width: Int = 0, height: Int = 0, capturedAt: Long = timestamp,
        droppedTotal: Long = -1L, detail: String = "") {
        val id = dockSession.activeId() ?: return
        frameFlow.note(id, event, timestamp, width, height, timestamp - capturedAt, droppedTotal, detail)
    }

    fun noteExternalEvent(topic: String, detail: String, immediate: Boolean = false) {
        if (!isControlBusy() && dockSession.activeId() == null) return
        if (immediate) recordLandingDiagnostic("降落外部", "$topic $detail")
        else diagnosticLimited("external-$topic") { "$topic $detail" }
    }

    fun updateVisionDiagnostics(value: LandingVisionDiagnostic) {
        val id = dockSession.activeId() ?: return
        if (value.sessionId != id || taskStateRef.get() == TaskState.INACTIVE) return
        visionDiagnosticRef.updateAndGet { previous ->
            if (previous != null && previous.sessionId == id && previous.finishedAt > value.finishedAt) previous else value
        }
    }

    /** SDK 回调线程只更新内存计数，不在这里写文件或打印高频日志。 */
    fun noteVisionInput(id: Long, timestamp: Long, width: Int, height: Int) {
        if (id != dockSession.activeId()) return
        visionInputRef.updateAndGet { previous ->
            VisionInput(id, timestamp, width, height, if (previous?.sessionId == id) previous.frames + 1 else 1)
        }
    }

    private fun recognitionSummary(now: Long): String {
        val value = visionDiagnosticRef.get()
        if (value == null || value.sessionId != dockSession.activeId()) {
            val status = dockSession.confirmationStatus()
            val input = visionInputRef.get()
            val source = if (input?.sessionId == dockSession.activeId()) "相机已收${input?.frames}帧，尚无识别结果" else "尚无相机帧回调"
            return "$source｜确认 ${status.frames}/${LandingDockSession.requiredFrames(status.locked ?: status.candidate)}"
        }
        val silentMs = (now - value.finishedAt).coerceAtLeast(0L)
        return (if (silentMs > 2000L) "识别无更新 ${silentMs}ms｜" else "") + value.summary()
    }

    private fun logSearchGate(now: Long, validMeasurement: Boolean, freshFrame: Boolean) {
        if (missionState != MissionState.SEARCHING || now - lastSearchGateLogMs < 1000L) return
        lastSearchGateLogMs = now
        val status = dockSession.confirmationStatus()
        val input = visionInputRef.get()
        val message = "SEARCH_GATE session=${dockSession.activeId()} " +
            "phase=$missionState confirm=$status validMeasurement=$validMeasurement fresh200ms=$freshFrame " +
            "tracking=$validVisionFrameCount/$REQUIRED_STABLE_FRAMES " +
            "canAlign=${LandingVisionPolicy.canStartAlignment(status.locked, validVisionFrameCount, REQUIRED_STABLE_FRAMES)} " +
            "elapsedMs=${now - searchStartedMs} input=$input " +
            "inputAgeMs=${input?.let { now - it.timestamp } ?: -1L} latest={${recognitionSummary(now)}}"
        recordLandingDiagnostic("降落入口", message)
    }

    private fun recordLandingDiagnostic(source: String, message: String) {
        runCatching {
            val prefix = "diag=full-20261204b sid=$diagnosticSessionId gen=$missionGeneration " +
                "record=${traceRecordSequence.incrementAndGet()} task=${taskStateRef.get()} phase=$missionState"
            val parts = message.chunked(1200)
            parts.forEachIndexed { index, part ->
                val line = "$prefix part=${index + 1}/${parts.size} $part"
                Log.i("LandingDiag", line)
                OperationLogger.state(source, line)
            }
        }.onFailure { Log.w("LandingDiag", "诊断记录失败，不影响降落判定", it) }
    }

    private fun diagnosticLimited(topic: String, now: Long = SystemClock.elapsedRealtime(),
        intervalMs: Long = 1000L, message: () -> String) {
        runCatching {
            if (traceLimiter.allow(diagnosticSessionId, topic, now, intervalMs))
                recordLandingDiagnostic("降落快照", message())
        }.onFailure { Log.w("LandingDiag", "诊断快照失败，不影响控制", it) }
    }

    private fun sdkDiagnostic(action: String, requestId: Long, requestedAt: Long, requestGeneration: Int,
        outcome: String, error: IDJIError? = null) {
        runCatching {
            recordLandingDiagnostic("降落SDK", "SDK action=$action request=$requestId outcome=$outcome " +
                "requestGen=$requestGeneration latencyMs=${SystemClock.elapsedRealtime() - requestedAt} " +
                "errorCode=${error?.errorCode()} error=${error?.description()}")
        }.onFailure { Log.w("LandingDiag", "SDK诊断失败，不影响原回调", it) }
    }

    private fun traceRuntime(now: Long, state: AircraftState) {
        if (!isControlBusy()) return
        if (tracePhase != missionState) {
            recordLandingDiagnostic("降落阶段", "PHASE $tracePhase -> $missionState " +
                "previousDurationMs=${now - tracePhaseStartedMs} totalMs=${now - diagnosticStartedMs}")
            tracePhase = missionState; tracePhaseStartedMs = now
        }
        diagnosticLimited("flight", now) {
            val authority = stickObservation.get()
            "FLIGHT sampledAgeMs=${if (state.sampledAt > 0) now - state.sampledAt else -1L} " +
                "flying=${state.isFlying} mode=$lastKnownFlightMode rc=$observedRemoteMode camera=$currentCameraIndex/$observedCameraSource " +
                "altM=${state.altitude} ultrasoundM=${state.ultrasonicHeight} invalidUltra=$ultrasonicInvalidFrameCount " +
                "attitude=(${state.pitch},${state.roll},${state.yaw}) velocity=(${state.velX},${state.velY},${state.velZ}) " +
                "gimbal=(${state.gimbalPitch},${state.gimbalRoll},${state.gimbalRelativeYaw}) downReady=$downwardCameraReady " +
                "gimbalStableMs=${if (gimbalStableSinceMs > 0) now - gimbalStableSinceMs else 0} " +
                "authority=$authority authorityAgeMs=${if (authority.timestamp > 0) now - authority.timestamp else -1L} " +
                "authorityConfirmed=$authorityConfirmed vsActive=$isVirtualStickActive " +
                "requests=(enable=$enablePending,release=${finalReleaseRequest.pending},land=${finalStartRequest.pending},confirm=${confirmationRequest.pending})"
        }
        diagnosticLimited("frame-flow", now) { "CAMERA_FLOW ${frameFlow.snapshot()}" }
        if (stopping) diagnosticLimited("cleanup", now) {
            "CLEANUP elapsedMs=${now - stopStartedMs} attempts=$stopReleaseAttempts " +
                "stickConfirmed=$stopStickConfirmed landingConfirmed=$stopLandingConfirmed " +
                "enablePending=$enablePending disablePending=$stopDisablePending cancelPending=$stopCancelPending " +
                "disableAgain=$stopDisableAgain observedStick=$observedStickEnabled observedAt=$observedStickAtMs"
        }
    }

    fun invalidateVisionData() {
        visionInvalidation.incrementAndGet()
        visionRef.set(VisionMeasurement())
    }

    @Synchronized
    fun startVisionLanding(onStartResult: ((Boolean) -> Unit)? = null) {
        recordLandingDiagnostic("降落请求", "START_REQUEST camera=$currentCameraIndex " +
            "activeSession=${dockSession.activeId()} stopping=$stopping velocityPanel=${DroneControlService.isVelocityPanelActive}")
        fun reject(message: String) {
            recordLandingDiagnostic("降落请求", "START_REJECT reason=$message")
            OperationLogger.result("视觉降落", false, "启动未受理：$message")
            onError?.invoke(message)
            onStartResult?.invoke(false)
        }
        if (stopping) {
            refreshStopCompletion()
            if (stopping) {
                recordLandingDiagnostic("降落请求", "START_WAIT_CLEANUP attempts=$stopReleaseAttempts " +
                    "enablePending=$enablePending disablePending=$stopDisablePending cancelPending=$stopCancelPending " +
                    "stickConfirmed=$stopStickConfirmed landingConfirmed=$stopLandingConfirmed")
                val km = KeyManager.getInstance()
                if (km.getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) != true || !isRemoteNMode()) {
                    onError?.invoke("上次中止尚未确认释放，请保持连接并切回 N 挡后再次点击")
                } else if (enablePending || stopDisablePending || stopCancelPending) {
                    onError?.invoke("仍在等待控制权操作应答，暂不能重新降落；请保持人工控制")
                } else {
                    onMessage?.invoke("正在重新确认释放控制权，完成后请再次点击降落")
                    requestStopRelease(missionGeneration)
                }
                onStartResult?.invoke(false)
                return
            }
        }
        if (enablePending) {
            reject("正在等待控制权接管应答，请勿重复启动")
            return
        }
        if (taskStateRef.get() != TaskState.INACTIVE) {
            recordLandingDiagnostic("降落请求", "START_IGNORED 已有任务运行")
            onStartResult?.invoke(false)
            return
        }
        if (DroneControlService.isVelocityPanelActive) {
            reject("请先停止手动速度控制，再启动视觉降落")
            return
        }
        LandingDockGeometry.landingError()?.let {
            reject("机巢降落参数未完成: $it")
            return
        }
        if (!isWideCameraSelected()) {
            reject("视觉降落需要广角相机，请先切换广角并等待画面稳定")
            return
        }
        if (!isRemoteNMode()) {
            reject("⚠️ 拦截: 请将遥控器实体挡位切入 N 挡")
            return
        }
        val lease = operations.acquire(VisionOperationGate.Owner.LANDING)
        if (lease == null) {
            reject("预检或上一任务的相机/云台清理尚未结束，请稍后重试")
            return
        }
        operationLease = lease
        val generation = ++missionGeneration
        // 仅在上一任务已结束并确认释放后进入此处。开流/清跟踪缓存不能重置类型。
        diagnosticSessionId = dockSession.begin()
        diagnosticStartedMs = SystemClock.elapsedRealtime()
        tracePhase = MissionState.IDLE; tracePhaseStartedMs = diagnosticStartedMs
        traceLastCycleMs = 0L; traceCycles = 0L; traceFreshMeasurements = 0L
        traceWaitCycles = 0L; traceInvalidations = 0L; traceMaxCycleGapMs = 0L
        traceZeroRequests = 0L; traceSendFailures = 0L; traceFinalStatus = "尚未交接"
        frameFlow.begin(diagnosticSessionId)
        recordLandingDiagnostic("降落配置", "CONFIG camera=$currentCameraIndex model=${DualMarkerLandingConfig.AIRCRAFT_MODEL} " +
            "cameraCalibration=${LandingCameraModel.calibration} fov=${DualMarkerLandingConfig.WIDE_CAMERA_HORIZONTAL_FOV_DEG} " +
            "cameraOffset=(${DualMarkerLandingConfig.cameraForwardM},${DualMarkerLandingConfig.cameraRightM}) " +
            "newGeometry=(frontId=${DualMarkerLandingConfig.frontId},rearId=${DualMarkerLandingConfig.rearId},handoff=${DualMarkerLandingConfig.handoffDepthM}) " +
            "legacyIds=${LegacyMarkerLandingConfig.jointMarkers.keys} legacyMinMarkers=${LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS} " +
            "legacyDepth=${LegacyHoverLandingPolicy.MIN_DEPTH_M}..${LegacyHoverLandingPolicy.MAX_DEPTH_M} " +
            "legacyRadial=${LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M} yaw=${LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG} " +
            "windowMs=${LegacyHoverLandingPolicy.WINDOW_MS} frames=${LegacyHoverLandingPolicy.MIN_STABLE_FRAMES} spanMs=${LegacyHoverLandingPolicy.STABLE_DURATION_MS}")
        recordLandingDiagnostic("降落配置", "CONFIG_TIMING controlMs=$CONTROL_INTERVAL maxMeasurementAgeMs=$VISION_HOLD_MS " +
            "confirmFrames=${LandingDockSession.REQUIRED_FRAMES} confirmSpanMs=${LandingDockSession.MIN_CONFIRM_MS} " +
            "frameGapMs=${LandingDockSession.MAX_FRAME_GAP_MS} searchTimeoutMs=$INITIAL_SEARCH_TIMEOUT_MS " +
            "legacyTimeoutMs=${LegacyHoverLandingPolicy.ALIGNMENT_TIMEOUT_MS} taskTimeoutMs=$MISSION_TIMEOUT_MS " +
            "newLimits=${LandingLimits.NEW_DUAL} maxXY=$MAX_XY_VEL accel=($MAX_XY_ACCEL,$MAX_Z_ACCEL,$MAX_YAW_ACCEL)")
        recordLandingDiagnostic("降落配置", "CONFIG_LEGACY geometry=${LegacyMarkerLandingConfig.jointMarkers.values} " +
            "mode=legacy-adaptive-20261205 " +
            "excluded=${LegacyMarkerLandingConfig.jointExcludedIds} ransacPx=${LegacyMarkerLandingConfig.RANSAC_ERROR_PX} " +
            "cornerPx=${LegacyMarkerLandingConfig.MAX_CORNER_ERROR_PX} rmsPx=${LegacyMarkerLandingConfig.MAX_RMS_ERROR_PX} " +
            "tiltDeg=${LegacyMarkerLandingConfig.MAX_BOARD_TILT_DEG} " +
            "coarseCornerPx=${LegacyMarkerLandingConfig.COARSE_MAX_CORNER_ERROR_PX} coarseRmsPx=${LegacyMarkerLandingConfig.COARSE_MAX_RMS_ERROR_PX} " +
            "minHandoffAreaPx=${LegacyMarkerLandingConfig.MIN_HANDOFF_AREA_PX} maxAlignmentMs=${LegacyHoverLandingPolicy.MAX_ALIGNMENT_MS} " +
            "motion=(${LegacyHoverLandingPolicy.MAX_HORIZONTAL_SPEED_MPS},${LegacyHoverLandingPolicy.MAX_VERTICAL_SPEED_MPS}) " +
            "spread=(${LegacyHoverLandingPolicy.MAX_POSITION_SPREAD_M},${LegacyHoverLandingPolicy.MAX_YAW_SPREAD_DEG},${LegacyHoverLandingPolicy.MAX_DEPTH_SPREAD_M})")
        announcedDockType = null
        pendingStartResult = onStartResult
        setTaskState(TaskState.LANDING_PREP)
        recordLandingDiagnostic("降落准备", "PREP_START lease=${lease.id} owner=${lease.owner}")
        try { onPreparationStarted?.invoke() } catch (error: Exception) {
            dispatchError("视觉流准备失败: ${error.message}"); return
        }

        controlHandler.post {
            synchronized(this@LandingController) {
                try {
                    if (generation != missionGeneration) return@post
                    pollFlightStatusSync()
                    val state = aircraftStateRef.get()
                    if (KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) != true) {
                        dispatchError("⚠️ 拦截: 飞控连接状态不可用")
                        return@post
                    }

                    if (!state.isFlying) {
                        dispatchError("⚠️ 拦截: 无人机尚未起飞!")
                        return@post
                    }
                    if (state.yaw.isNaN()) {
                        dispatchError("⚠️ 拦截: 等待 IMU 航向初始化")
                        return@post
                    }
                    if (!isRemoteNMode()) {
                        dispatchError("⚠️ 拦截: 遥控器已切出 N 挡或挡位状态不可用")
                        return@post
                    }
                    val modeName = runCatching { KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyFlightMode))?.name ?: "" }.getOrElse { "" }
                    if (!isAllowedFlightMode(modeName)) {
                        dispatchError("⚠️ 拦截: 飞控模式不可用于视觉降落 (当前:$modeName)")
                        return@post
                    }
                    lastKnownFlightMode = modeName

                    resetControlState()
                    DroneControlService.onPrepareVisualLanding?.invoke()
                    gimbalPrepareStartedMs = SystemClock.elapsedRealtime()
                    rotateGimbal(-90.0)
                    if (generation != missionGeneration || taskStateRef.get() != TaskState.LANDING_PREP) return@post

                    val enableId = enableRequest.begin(SystemClock.elapsedRealtime())
                    observedStickEnabled = null
                    observedStickAtMs = 0L
                    stickObservation.set(StickObservation())
                    authorityRequestedMs = SystemClock.elapsedRealtime()
                    val enableRequestedAt = authorityRequestedMs
                    sdkDiagnostic("enableVirtualStick", enableId, enableRequestedAt, generation, "REQUEST")
                    VirtualStickManager.getInstance().enableVirtualStick(object : CommonCallbacks.CompletionCallback {
                        override fun onSuccess() {
                            sdkDiagnostic("enableVirtualStick", enableId, enableRequestedAt, generation, "ACK_OK")
                            synchronized(this@LandingController) {
                                if (!enableRequest.complete(enableId)) {
                                    sdkDiagnostic("enableVirtualStick", enableId, enableRequestedAt, generation, "IGNORED_OLD_REQUEST")
                                    return
                                }
                                if (generation != missionGeneration || taskStateRef.get() != TaskState.LANDING_PREP) {
                                    sdkDiagnostic("enableVirtualStick", enableId, enableRequestedAt, generation, "LATE_ACK_RELEASE_REQUIRED")
                                    // 被中止的接管请求晚到：先清除旧释放证据，再关闭，不能让新任务抢先启动。
                                    stopStickConfirmed = false
                                    observedStickEnabled = null
                                    observedStickAtMs = 0L
                                    stopDisableAgain = true
                                    requestStopRelease(missionGeneration)
                                    return
                                }
                                isVirtualStickActive = true
                                try {
                                    sdkDiagnostic("advancedMode=true", enableId, enableRequestedAt, generation, "REQUEST_WAIT_ACTUAL_STATE")
                                    VirtualStickManager.getInstance().setVirtualStickAdvancedModeEnabled(true)
                                } catch (error: Exception) {
                                    dispatchError("高级虚拟摇杆开启异常: ${error.message}")
                                    return
                                }
                                if (!isRemoteNMode()) {
                                    dispatchError("遥控器已切出 N 挡，停止视觉降落并释放控制权")
                                    return
                                }
                                landingStartTimeMs = SystemClock.elapsedRealtime()
                                missionState = MissionState.SEARCHING
                                setTaskState(TaskState.LANDING)
                                startWatchdog()

                                controlHandler.removeCallbacks(flightControlRunnable)
                                controlHandler.post(flightControlRunnable)
                                finishStartResult(true)
                                Log.i(TAG, "✅ 虚拟摇杆已开启, SEARCHING 开始")
                                recordLandingDiagnostic("降落准备", "PREP_ACCEPTED 进入SEARCHING，等待实际控制权和云台反馈")
                            }
                        }

                        override fun onFailure(error: IDJIError) {
                            sdkDiagnostic("enableVirtualStick", enableId, enableRequestedAt, generation, "ACK_FAIL", error)
                            synchronized(this@LandingController) {
                                if (!enableRequest.complete(enableId)) return
                                if (generation == missionGeneration)
                                    dispatchError("🛑 接管被拒: [${error.errorCode()}] ${error.description()}")
                                else refreshStopCompletion()
                            }
                        }
                    })
                    controlHandler.postDelayed({
                        synchronized(this@LandingController) {
                            if (generation == missionGeneration && taskStateRef.get() == TaskState.LANDING_PREP && enablePending)
                                dispatchError("虚拟摇杆接管超时，请人工接管")
                        }
                    }, 8_000L)
                } catch (e: Exception) {
                    Log.e(TAG, "启动降落异常", e)
                    dispatchError("❌ 启动崩溃: ${e.message}")
                }
            }
        }
    }

    @Synchronized
    fun stopMission(reason: String, completed: Boolean = false) {
        val prev = taskStateRef.getAndSet(TaskState.INACTIVE)
        if (prev == TaskState.INACTIVE) return
        val exitDetails = "STOP phase=$missionState completed=$completed reason=$reason " +
            "confirmation=${dockSession.confirmationStatus()} lastFrame={${visionDiagnosticRef.get()?.details() ?: "无识别帧"}}"
        recordLandingDiagnostic("降落诊断", exitDetails)
        recordLandingDiagnostic("降落总结", "SUMMARY elapsedMs=${SystemClock.elapsedRealtime() - diagnosticStartedMs} " +
            "cycles=$traceCycles freshMeasurements=$traceFreshMeasurements invalidations=$traceInvalidations " +
            "waitCycles=$traceWaitCycles maxCycleGapMs=$traceMaxCycleGapMs zeroRequests=$traceZeroRequests sendFailures=$traceSendFailures " +
            "aircraft=${aircraftStateRef.get()} final={$traceFinalStatus} frameFlow=${frameFlow.snapshot()}")
        dockSession.freeze()
        downwardCameraReady = false
        alignmentGate.reset()
        legacyHoverGate.reset()
        val needsStickRelease = isVirtualStickActive || enablePending
        val wasFinalLanding = isFinalPhase()
        stopping = needsStickRelease || (wasFinalLanding && !completed)
        stopStartedMs = SystemClock.elapsedRealtime()
        stopStickConfirmed = !needsStickRelease
        stopLandingConfirmed = !wasFinalLanding || completed
        stopDisableRequest.invalidate()
        stopDisableAgain = false
        stopCancelRequest.invalidate()
        finalReleaseRequest.invalidate()
        finalStartRequest.invalidate()
        confirmationRequest.invalidate()
        lastStopRequestMs = 0L
        stopReleaseAttempts = 0
        stopRecoveryWarningSent = false
        missionGeneration++
        finishStartResult(false)
        // 先切断后续喂帧，再请求零速度，最后释放 SDK 控制权。
        controlHandler.removeCallbacks(flightControlRunnable)
        sendZeroVelocity()
        visionRef.set(VisionMeasurement())
        Log.w(TAG, "🔴 停止任务: $reason (prev=$prev)")
        if (completed) OperationLogger.result("视觉降落", true, reason)
        else OperationLogger.state("视觉降落", "任务退出：$reason，退出前状态=$prev")
        missionState          = MissionState.IDLE
        alignYawStartTimeMs   = 0L
        validVisionFrameCount = 0
        stopWatchdog()
        isVirtualStickActive = false
        landingStartTimeMs = 0L
        enterLandingStateTimeMs = 0L

        onTaskStateChanged?.invoke(TaskState.INACTIVE)
        onMessage?.invoke("🔴 已退出: $reason")
        if (!completed) onMissionStopped?.invoke(reason)

        controlHandler.removeCallbacks(flightControlRunnable)
        if (stopping) requestStopRelease(missionGeneration) else releaseOperationLease()
    }

    /** 只能根据成功应答或近期 SDK 状态解除中止锁；切回 N 挡本身不是释放证据。 */
    @Synchronized
    private fun refreshStopCompletion() {
        if (!stopping || enablePending || stopDisablePending || stopCancelPending) return
        if (stopDisableAgain) {
            requestStopRelease(missionGeneration)
            return
        }
        val km = KeyManager.getInstance()
        if (runCatching { km.getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) }.getOrNull() != true) {
            stopStickConfirmed = false
            observedStickEnabled = null
            observedStickAtMs = 0L
            return
        }
        if (observedStickAtMs >= stopStartedMs && SystemClock.elapsedRealtime() - observedStickAtMs <= 2000L &&
            observedStickEnabled == false) stopStickConfirmed = true
        if (!stopLandingConfirmed &&
            runCatching { km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsInLandingMode)) }.getOrNull() == false) {
            stopLandingConfirmed = true
        }
        if (stopStickConfirmed && stopLandingConfirmed) {
            recordLandingDiagnostic("降落清理", "CLEANUP_CONFIRMED elapsedMs=${SystemClock.elapsedRealtime() - stopStartedMs} attempts=$stopReleaseAttempts")
            stopping = false
            releaseOperationLease()
            onMessage?.invoke("已确认控制权释放；切回 N 挡后可手动重新发起降落")
        }
    }

    private fun releaseOperationLease() {
        operationLease?.let { recordLandingDiagnostic("降落清理", "LEASE_RELEASE id=${it.id} owner=${it.owner}") }
        operations.release(operationLease)
        operationLease = null
    }

    @Synchronized
    private fun recoverStopRelease() {
        if (!stopping) return
        val now = SystemClock.elapsedRealtime()
        if (enableRequest.expire(now)) {
            recordLandingDiagnostic("降落SDK", "TIMEOUT enableVirtualStick duringCleanup，重新确认释放")
            // 接管应答超时后重新发起释放，旧释放证据不能覆盖这个未决请求。
            stopStickConfirmed = false
            observedStickEnabled = null
            observedStickAtMs = 0L
            stopDisableRequest.invalidate()
            stopDisableAgain = true
            lastStopRequestMs = 0L
        }
        if (stopDisableRequest.expire(now)) {
            Log.w(TAG, "释放虚拟摇杆应答超时，重新核实 SDK 状态")
            recordLandingDiagnostic("降落SDK", "TIMEOUT disableVirtualStick duringCleanup")
        }
        if (stopCancelRequest.expire(now)) {
            Log.w(TAG, "取消自动降落应答超时，重新核实 SDK 状态")
            recordLandingDiagnostic("降落SDK", "TIMEOUT cancelAutoLanding duringCleanup")
        }
        refreshStopCompletion()
        if (!stopping || enablePending || stopDisablePending || stopCancelPending) return
        if (stopReleaseAttempts < LandingSafetyPolicy.MAX_RELEASE_ATTEMPTS &&
            now - lastStopRequestMs >= LandingSafetyPolicy.RELEASE_RETRY_MS &&
            KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) == true) {
            requestStopRelease(missionGeneration)
        } else if (stopReleaseAttempts >= LandingSafetyPolicy.MAX_RELEASE_ATTEMPTS && !stopRecoveryWarningSent) {
            stopRecoveryWarningSent = true
            onError?.invoke("控制权释放重试未确认，请人工接管；连接恢复后可点击降落再次核实释放")
        }
    }

    @Synchronized
    private fun requestStopRelease(generation: Int) {
        if (!stopping || generation != missionGeneration || stopDisablePending || stopCancelPending) return
        val now = SystemClock.elapsedRealtime()
        val needsDisable = !stopStickConfirmed || stopDisableAgain
        val needsCancel = !stopLandingConfirmed
        if (!needsDisable && !needsCancel) {
            refreshStopCompletion()
            return
        }
        // 先标记两个请求，防止同步回调提前解锁。编号隔离同一任务内的超时重试。
        val disableId = if (needsDisable) stopDisableRequest.begin(now) else null
        val cancelId = if (needsCancel) stopCancelRequest.begin(now) else null
        stopDisableAgain = false
        lastStopRequestMs = now
        stopReleaseAttempts++
        recordLandingDiagnostic("降落清理", "CLEANUP_REQUEST attempt=$stopReleaseAttempts generation=$generation " +
            "disableId=$disableId cancelId=$cancelId needsDisable=$needsDisable needsCancel=$needsCancel")
        if (cancelId != null) {
            sdkDiagnostic("KeyStopAutoLanding", cancelId, now, generation, "REQUEST")
            runCatching {
                KeyManager.getInstance().performAction(KeyTools.createKey(FlightControllerKey.KeyStopAutoLanding), null,
                    object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                        override fun onSuccess(value: EmptyMsg?) {
                            sdkDiagnostic("KeyStopAutoLanding", cancelId, now, generation, "ACK_OK")
                            synchronized(this@LandingController) {
                                if (generation != missionGeneration || !stopCancelRequest.complete(cancelId)) return
                                stopLandingConfirmed = true
                                refreshStopCompletion()
                            }
                        }
                        override fun onFailure(error: IDJIError) {
                            sdkDiagnostic("KeyStopAutoLanding", cancelId, now, generation, "ACK_FAIL", error)
                            synchronized(this@LandingController) {
                                if (generation != missionGeneration || !stopCancelRequest.complete(cancelId)) return
                                Log.w(TAG, "取消自动降落失败: ${error.description()}")
                                refreshStopCompletion()
                                if (stopping) onError?.invoke("取消降落未确认，请人工接管；回 N 挡后可点击降落重试释放")
                            }
                        }
                    })
            }.onFailure {
                recordLandingDiagnostic("降落SDK", "EXCEPTION KeyStopAutoLanding request=$cancelId error=${it.message}")
                stopCancelRequest.complete(cancelId)
                onError?.invoke("无法取消自动降落，请使用遥控器接管")
            }
        }
        if (disableId == null) {
            refreshStopCompletion()
            return
        }
        // 高级模式设置失败不能阻止后续关闭虚拟摇杆请求。
        sdkDiagnostic("advancedMode=false(cleanup)", disableId, now, generation, "REQUEST")
        runCatching { VirtualStickManager.getInstance().setVirtualStickAdvancedModeEnabled(false) }
            .onFailure { Log.w(TAG, "关闭高级模式异常，仍尝试释放虚拟摇杆", it) }
            runCatching {
                sdkDiagnostic("disableVirtualStick(cleanup)", disableId, now, generation, "REQUEST")
                VirtualStickManager.getInstance().disableVirtualStick(object : CommonCallbacks.CompletionCallback {
                    override fun onSuccess() {
                        sdkDiagnostic("disableVirtualStick(cleanup)", disableId, now, generation, "ACK_OK")
                        synchronized(this@LandingController) {
                            if (generation != missionGeneration || !stopDisableRequest.complete(disableId)) return
                            stopStickConfirmed = true
                            refreshStopCompletion()
                        }
                    }
                    override fun onFailure(error: IDJIError) {
                        sdkDiagnostic("disableVirtualStick(cleanup)", disableId, now, generation, "ACK_FAIL", error)
                        synchronized(this@LandingController) {
                            if (generation != missionGeneration || !stopDisableRequest.complete(disableId)) return
                            Log.w(TAG, "摇杆释放接口失败: [${error.errorCode()}] ${error.description()}")
                            refreshStopCompletion()
                            if (stopping) onError?.invoke("控制权释放尚未确认，请人工接管；回 N 挡后可点击降落重试释放")
                        }
                    }
                })
            }.onFailure {
                recordLandingDiagnostic("降落SDK", "EXCEPTION disableVirtualStick request=$disableId error=${it.message}")
                stopDisableRequest.complete(disableId)
                refreshStopCompletion()
                if (stopping) onError?.invoke("控制权释放异常，请人工接管；回 N 挡后可点击降落重试释放")
            }
    }

    fun release() {
        stopMission("Controller Released")
        runCatching { KeyManager.getInstance().cancelListen(KeyTools.createKey(FlightControllerKey.KeyFlightMode), this) }
        runCatching { KeyManager.getInstance().cancelListen(KeyTools.createKey(FlightControllerKey.KeyRemoteControllerFlightMode), this) }
        runCatching { VirtualStickManager.getInstance().removeVirtualStickStateListener(stickStateListener) }
        controlHandler.removeCallbacksAndMessages(null)
        controlThread.quitSafely()
    }

    private fun setTaskState(newState: TaskState) {
        taskStateRef.set(newState)
        OperationLogger.state("视觉降落", when (newState) {
            TaskState.INACTIVE -> "任务空闲"
            TaskState.LANDING_PREP -> "启动已受理，准备相机和控制权"
            TaskState.LANDING -> "虚拟摇杆已接管，等待下视就绪并识别机巢"
        })
        onTaskStateChanged?.invoke(newState)
    }

    private fun dispatchError(msg: String) {
        OperationLogger.error("视觉降落", msg)
        stopMission(msg)
        onError?.invoke(msg)
    }

    @Synchronized
    private fun finishStartResult(accepted: Boolean) {
        val callback = pendingStartResult
        pendingStartResult = null
        callback?.invoke(accepted)
    }

    private fun isRemoteNMode(): Boolean =
        runCatching {
            val mode = KeyManager.getInstance().getValue(KeyTools.createKey(FlightControllerKey.KeyRemoteControllerFlightMode))
            observedRemoteMode = mode
            mode == RemoteControllerFlightMode.P
        }.getOrDefault(false)

    private fun isNormalFlightMode(name: String): Boolean =
        name == "NORMAL" || name == "GPS_NORMAL" || name == "POSITION_CTRL"

    private fun isAllowedFlightMode(name: String): Boolean {
        return isNormalFlightMode(name) ||
                name == "JOYSTICK" || name == "VIRTUAL_STICK"
    }

    private fun sendZeroVelocity(reason: String = "显式零速请求") {
        traceZeroRequests++
        diagnosticLimited("zero-command") { "ZERO_COMMAND reason=$reason vsActive=$isVirtualStickActive" }
        cmdPitch = 0.0; cmdRoll = 0.0; cmdYaw = 0.0; cmdThrottle = 0.0
        if (!isVirtualStickActive) return
        runCatching {
            VirtualStickManager.getInstance().sendVirtualStickAdvancedParam(VirtualStickFlightControlParam().apply {
                rollPitchControlMode = RollPitchControlMode.VELOCITY
                yawControlMode = YawControlMode.ANGULAR_VELOCITY
                verticalControlMode = VerticalControlMode.VELOCITY
                rollPitchCoordinateSystem = FlightCoordinateSystem.BODY
                roll = 0.0; pitch = 0.0; yaw = 0.0; verticalThrottle = 0.0
            })
            lastCmdSendTime = SystemClock.elapsedRealtime()
        }.onFailure {
            traceSendFailures++
            Log.w(TAG, "零速度请求未成功，继续释放控制权", it)
            diagnosticLimited("send-failure") { "SEND_FAILURE zeroCommand error=${it.javaClass.simpleName}:${it.message}" }
        }
    }

    private fun resetControlState() {
        alignmentGate.reset()
        legacyHoverGate.reset()
        legacyHoverStartedMs = 0L
        legacyProgress.reset()
        frameRate.reset()
        holdYawLogMs = 0L
        downwardCameraReady = false
        gimbalStableSinceMs = 0L
        searchStartedMs = 0L
        authorityConfirmed = false
        alignYawStartTimeMs = 0L
        cmdPitch = 0.0; cmdRoll = 0.0; cmdYaw = 0.0; cmdThrottle = 0.0
        visionRef.set(VisionMeasurement())
        visionDiagnosticRef.set(null)
        visionInputRef.set(null)
        lastSearchGateLogMs = 0L
        consumedVisionInvalidation = visionInvalidation.get()
        validVisionFrameCount = 0
        lastValidVisionTimeMs = 0L
        enterLandingStateTimeMs = 0L
        ultrasonicInvalidFrameCount = 0
        handoffStableSinceMs = 0L
        lastFinalStatusLogMs = 0L
        finalLandingAccepted = false
        confirmationRequest.invalidate()
        finalReleaseRequest.invalidate()
        finalStartRequest.invalidate()
        finalCompleteSinceMs = 0L
        motorsWaitStartedMs = 0L
        finalWarningSent = false
        motorWarningSent = false
        confirmationAttempts = 0
        confirmationRequestedMs = 0L
        observedAutoLanding = false
        autoLandingMissingSinceMs = 0L
        lastLandingStatusLogMs = 0L
        lastTelemetryMs = 0L
        descentWatchdog.reset()
        lowAltStallSinceMs = 0L
        lowAltStallDepth = Double.NaN
    }

    private fun triggerFinalLanding(reason: String = "已到机巢交接间隙并稳定对中") {
        if (taskStateRef.get() != TaskState.LANDING || isFinalPhase()) return
        Log.i(TAG, "交给 DJI 自动降落: $reason")
        OperationLogger.state("视觉降落", "满足交接条件，开始交给 DJI 自动降落：$reason")
        recordLandingDiagnostic("降落交接", "HANDOFF_READY reason=$reason dock=${dockSession.lockedType()} " +
            "aircraft=${aircraftStateRef.get()} vision=${visionRef.get()} legacy=${legacyHoverGate.status} alignmentOpen=${alignmentGate.open}")
        sendZeroVelocity("交接前归零")
        missionState = MissionState.FINAL_LANDING
        finalLandingStartedMs = SystemClock.elapsedRealtime()
        finalLandingAccepted = false
        stopWatchdog()
        val generation = missionGeneration
        val releaseId = finalReleaseRequest.begin(finalLandingStartedMs)
        val releaseAt = finalLandingStartedMs
        sdkDiagnostic("disableVirtualStick(handoff)", releaseId, releaseAt, generation, "REQUEST")
        runCatching {
            sdkDiagnostic("advancedMode=false(handoff)", releaseId, releaseAt, generation, "REQUEST")
            VirtualStickManager.getInstance().setVirtualStickAdvancedModeEnabled(false)
            VirtualStickManager.getInstance().disableVirtualStick(object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    sdkDiagnostic("disableVirtualStick(handoff)", releaseId, releaseAt, generation, "ACK_OK")
                    controlHandler.post {
                        synchronized(this@LandingController) {
                            if (generation != missionGeneration || missionState != MissionState.FINAL_LANDING ||
                                !finalReleaseRequest.complete(releaseId)) return@post
                            isVirtualStickActive = false
                            startDjiAutoLanding(generation)
                        }
                    }
                }
                override fun onFailure(error: IDJIError) {
                    sdkDiagnostic("disableVirtualStick(handoff)", releaseId, releaseAt, generation, "ACK_FAIL", error)
                    controlHandler.post {
                        synchronized(this@LandingController) {
                            if (generation == missionGeneration && finalReleaseRequest.complete(releaseId))
                                stopMission("虚拟摇杆释放失败: ${error.description()}")
                        }
                    }
                }
            })
        }.onFailure {
            recordLandingDiagnostic("降落SDK", "EXCEPTION handoff request=$releaseId error=${it.message}")
            stopMission("自动降落交接请求异常: ${it.message}")
        }
    }

    private fun startDjiAutoLanding(generation: Int) {
        val startAt = SystemClock.elapsedRealtime()
        val startId = finalStartRequest.begin(startAt)
        sdkDiagnostic("KeyStartAutoLanding", startId, startAt, generation, "REQUEST")
        runCatching {
            KeyManager.getInstance().performAction(
                KeyTools.createKey(FlightControllerKey.KeyStartAutoLanding), null,
                object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                    override fun onSuccess(value: EmptyMsg?) {
                        sdkDiagnostic("KeyStartAutoLanding", startId, startAt, generation, "ACK_OK_NOT_LANDED")
                        controlHandler.post {
                            synchronized(this@LandingController) {
                                if (generation == missionGeneration && isFinalPhase() && finalStartRequest.complete(startId)) {
                                    finalLandingAccepted = true
                                } else if (stopping && generation + 1 == missionGeneration) {
                                    sdkDiagnostic("KeyStartAutoLanding", startId, startAt, generation, "LATE_ACK_CANCEL_REQUIRED")
                                    stopLandingConfirmed = false
                                    requestStopRelease(missionGeneration)
                                }
                            }
                        }
                    }
                    override fun onFailure(error: IDJIError) {
                        sdkDiagnostic("KeyStartAutoLanding", startId, startAt, generation, "ACK_FAIL", error)
                        controlHandler.post {
                            synchronized(this@LandingController) {
                                if (generation == missionGeneration && finalStartRequest.complete(startId))
                                    stopMission("自动降落请求失败: ${error.description()}")
                            }
                        }
                    }
                })
        }.onFailure {
            recordLandingDiagnostic("降落SDK", "EXCEPTION KeyStartAutoLanding request=$startId error=${it.message}")
            stopMission("自动降落请求异常: ${it.message}")
        }
    }

    /** 飞控负责着陆和停桨；完成必须同时满足非飞行和电机关闭。 */
    private fun monitorFinalLanding(now: Long) {
        val km = KeyManager.getInstance()
        val flying = km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsFlying))
        val motorsOn = km.getValue(KeyTools.createKey(FlightControllerKey.KeyAreMotorsOn))
        val inLandingMode = km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsInLandingMode))
        val needsConfirmation = km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsLandingConfirmationNeeded))
        traceFinalStatus = "flying=$flying motorsOn=$motorsOn landingMode=$inLandingMode needsConfirmation=$needsConfirmation " +
            "accepted=$finalLandingAccepted elapsedMs=${now - finalLandingStartedMs} confirmAttempts=$confirmationAttempts " +
            "touchdownStableMs=${if (finalCompleteSinceMs > 0) now - finalCompleteSinceMs else 0}"
        diagnosticLimited("final-state", now) { "DJI_FINAL $traceFinalStatus" }
        if (now - lastTelemetryMs >= TELEMETRY_INTERVAL) {
            lastTelemetryMs = now
            val blocking = when {
                !finalLandingAccepted -> "等待控制权释放/自动降落应答"
                flying == false -> "等待飞控确认停桨"
                needsConfirmation == true -> "飞控要求确认降落（已请求 $confirmationAttempts 次）"
                flying == null || motorsOn == null -> "等待飞控着陆状态"
                else -> "飞控自动降落中"
            }
            onLandingTelemetry?.invoke(LandingTelemetry("飞控降落", Double.NaN, Double.NaN,
                Double.NaN, false, 0.0, 0.0, blocking))
        }
        if (now - lastFinalStatusLogMs >= 1000L) {
            lastFinalStatusLogMs = now
            Log.i(TAG, "最终状态: phase=$missionState flying=$flying motorsOn=$motorsOn landing=$inLandingMode confirm=$needsConfirmation attempts=$confirmationAttempts ultraM=${aircraftStateRef.get().ultrasonicHeight}")
        }

        if (finalLandingAccepted && flying == false && motorsOn == false) {
            if (finalCompleteSinceMs == 0L) {
                recordLandingDiagnostic("降落完成", "TOUCHDOWN_AND_MOTORS_OFF 开始连续1秒确认")
                finalCompleteSinceMs = now
            }
            if (now - finalCompleteSinceMs >= 1000L) {
                stopMission("已确认着陆机巢且电机停转", completed = true)
                onLandingSucceed?.invoke()
            }
            return
        }
        finalCompleteSinceMs = 0L

        if (!finalLandingAccepted) {
            if (finalReleaseRequest.expire(now) || finalStartRequest.expire(now))
                stopMission("自动降落交接未获得应答，请人工接管")
            return
        }
        if (now - finalLandingStartedMs >= DualMarkerLandingConfig.FINAL_STATUS_TIMEOUT_MS) {
            stopMission("最终着陆/停桨状态超过 90 秒未确认，交回人工控制")
            return
        }
        if (flying == false) {
            missionState = MissionState.WAIT_MOTORS_OFF
            if (motorsWaitStartedMs == 0L) motorsWaitStartedMs = now
            if (!motorWarningSent && now - motorsWaitStartedMs >= DualMarkerLandingConfig.MOTOR_OFF_WARNING_MS) {
                motorWarningSent = true
                recordLandingDiagnostic("降落警告", "MOTORS_OFF_UNCONFIRMED waitMs=${now - motorsWaitStartedMs} $traceFinalStatus")
                onError?.invoke("已报告触地但尚未确认停桨，请检查机巢接触状态并人工接管；不会按超时强制关电机")
            }
            // 触地不代表确认流程已结束，仍允许处理飞控明确提出的确认请求。
        } else if (flying == true) {
            missionState = MissionState.FINAL_LANDING
            motorsWaitStartedMs = 0L
        }
        if (!finalWarningSent && now - finalLandingStartedMs > DualMarkerLandingConfig.FINAL_STATUS_WARNING_MS) {
            finalWarningSent = true
            recordLandingDiagnostic("降落警告", "FINAL_STATUS_WARNING $traceFinalStatus")
            onError?.invoke("最终着陆/停桨超过 30 秒，请检查飞机状态；最多监视 90 秒后交回人工")
        }

        if (inLandingMode == true) {
            observedAutoLanding = true
            autoLandingMissingSinceMs = 0L
        } else if (inLandingMode == false && flying == true && needsConfirmation != true) {
            if (autoLandingMissingSinceMs == 0L) autoLandingMissingSinceMs = now
            val grace = if (observedAutoLanding) 1500L else DualMarkerLandingConfig.FINAL_COMMAND_TIMEOUT_MS
            if (now - autoLandingMissingSinceMs >= grace) {
                stopMission("飞控未进入或已退出自动降落，停止自动重试，请人工接管")
                return
            }
        } else {
            autoLandingMissingSinceMs = 0L
        }
        if (confirmationRequest.expire(now)) {
            Log.w(TAG, "确认降落第 $confirmationAttempts 次应答超时，重新读取飞控确认状态")
            recordLandingDiagnostic("降落SDK", "TIMEOUT KeyConfirmLanding attempt=$confirmationAttempts")
        }
        if (confirmationRequest.pending) return
        if (needsConfirmation != true || now - confirmationRequestedMs < DualMarkerLandingConfig.FINAL_CONFIRM_RETRY_MS) return
        if (confirmationAttempts >= DualMarkerLandingConfig.MAX_CONFIRM_ATTEMPTS) {
            if (now - confirmationRequestedMs < LandingSafetyPolicy.COMMAND_TIMEOUT_MS) return
            stopMission("飞控仍要求确认降落，自动确认已达 3 次上限，请人工接管")
            return
        }
        val requestId = confirmationRequest.begin(now)
        confirmationRequestedMs = now
        confirmationAttempts++
        val attempt = confirmationAttempts
        val generation = missionGeneration
        sdkDiagnostic("KeyConfirmLanding", requestId, now, generation, "REQUEST_attempt$attempt")
        km.performAction(KeyTools.createKey(FlightControllerKey.KeyConfirmLanding), null,
            object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                override fun onSuccess(value: EmptyMsg?) {
                    sdkDiagnostic("KeyConfirmLanding", requestId, now, generation, "ACK_OK_attempt$attempt")
                    controlHandler.post {
                        synchronized(this@LandingController) {
                            if (generation == missionGeneration && isFinalPhase() && confirmationRequest.complete(requestId)) {
                                Log.i(TAG, "确认降落请求已接受，第 $attempt 次；继续等待实际着陆和停桨")
                            }
                        }
                    }
                }
                override fun onFailure(error: IDJIError) {
                    sdkDiagnostic("KeyConfirmLanding", requestId, now, generation, "ACK_FAIL_attempt$attempt", error)
                    controlHandler.post {
                        synchronized(this@LandingController) {
                            if (generation == missionGeneration && isFinalPhase() && confirmationRequest.complete(requestId)) {
                                Log.w(TAG, "确认降落失败，第 $attempt 次: ${error.description()}")
                            }
                        }
                    }
                }
            })
    }

    private fun processLegacyHoverLanding(now: Long, vision: VisionMeasurement, aircraft: AircraftState,
                                          forwardM: Double, rightM: Double, isNewFrame: Boolean): Boolean {
        cmdThrottle = 0.0
        if (legacyHoverStartedMs == 0L) legacyHoverStartedMs = now
        val depth = vision.depthZ
        // 旧板不再限定码距窗口、也不再自动降高：只要对中满足（3 cm / 2°）就按稳定判据交接。
        val radial = hypot(forwardM, rightM)
        if (legacyProgress.timedOut(now, radial, vision.yawDeg)) {
            stopMission("旧板悬停对中30秒无明显收敛或总计超过60秒，径向 ${"%.1f".format(radial * 100)} cm，航向 ${"%.1f".format(vision.yawDeg)}°，交回人工")
            return true
        }
        val motionReady = LegacyHoverLandingPolicy.motionReady(aircraft.velX, aircraft.velY,
            aircraft.velZ, aircraft.pitch, aircraft.roll)
        // 运动状态每个控制周期检查，观测只按新帧统计，旧帧不能触发交接。
        legacyHoverGate.onMotionState(now, motionReady)
        val poseReady = vision.legacyQuality?.handoffReady == true
        val ready = isNewFrame && legacyHoverGate.update(now, vision.timestamp, forwardM, rightM,
            vision.yawDeg, depth, motionReady, poseReady)
        if (ready) {
            triggerFinalLanding("旧板${vision.legacyQuality?.markerIds?.size ?: 0}码定位已稳定对中，码距 ${"%.2f".format(depth)} m，一次交给 DJI 自动降落")
            return true
        }
        if (now - lastTelemetryMs >= TELEMETRY_INTERVAL) {
            lastTelemetryMs = now
            val blocking = when {
                radial > LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M -> "水平纠偏中"
                abs(vision.yawDeg) >= LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG -> "航向纠偏中"
                !motionReady -> "等待实际速度和姿态稳定"
                !poseReady -> legacyHoverGate.status.blocking
                else -> legacyHoverGate.status.blocking
            }
            val evidence = legacyHoverGate.status
            Log.i(TAG, "LEGACY_HOVER depth=$depth radialCm=${radial * 100} yaw=${vision.yawDeg} vertical=0 " +
                "inliers=${evidence.inlierFrames} spanMs=${evidence.spanMs} ratio=${evidence.inlierRatio} blocking=$blocking")
            onLandingTelemetry?.invoke(LandingTelemetry("旧板悬停对中",
                LandingDockGeometry.clearanceM(LandingDockType.LEGACY_MULTI, depth), radial * 100,
                vision.yawDeg, radial <= LegacyHoverLandingPolicy.MAX_RADIAL_ERROR_M &&
                    abs(vision.yawDeg) < LegacyHoverLandingPolicy.MAX_YAW_ERROR_DEG,
                0.0, frameRate.hz(), blocking))
        }
        return false
    }

    @Synchronized
    private fun executeLandingStateMachine() {
        if (taskStateRef.get() != TaskState.LANDING) return
        val state = aircraftStateRef.get()
        val now = SystemClock.elapsedRealtime()
        traceCycles++
        if (traceLastCycleMs > 0L) traceMaxCycleGapMs = maxOf(traceMaxCycleGapMs, now - traceLastCycleMs)
        traceLastCycleMs = now
        traceRuntime(now, state)

        val km = KeyManager.getInstance()
        if (km.getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) != true) {
            stopMission("飞机连接丢失"); return
        }
        if (!isRemoteNMode()) {
            stopMission("遥控器切出 N 挡或挡位状态不可用"); return
        }
        val modeNow = km.getValue(KeyTools.createKey(FlightControllerKey.KeyFlightMode))?.name.orEmpty()
        val allowed = isAllowedFlightMode(modeNow) || (isFinalPhase() &&
            (modeNow == "AUTO_LANDING" || modeNow == "LANDING"))
        if (!allowed) { stopMission("切出 N 档或模式不可用 ($modeNow)"); return }
        if (isFinalPhase()) { monitorFinalLanding(now); return }
        if (!isWideCameraSelected()) {
            stopMission("视觉降落镜头已切换或状态未知，请切回广角后重新启动"); return
        }
        if (now - landingStartTimeMs > MISSION_TIMEOUT_MS) {
            stopMission("视觉降落任务超时，交回人工控制"); return
        }
        if (!state.isFlying) { stopMission("视觉交接前飞行状态终止，请检查是否触地及电机状态"); return }
        if (!state.yaw.isFinite() || !state.pitch.isFinite() || !state.roll.isFinite() ||
            !state.velX.isFinite() || !state.velY.isFinite() || !state.velZ.isFinite()) {
            stopMission("姿态或速度数据无效"); return
        }
        if (abs(state.pitch) > TILT_LIMIT_DEG || abs(state.roll) > TILT_LIMIT_DEG) { stopMission("姿态越界(防侧翻)"); return }
        if (!isVirtualStickActive) { stopMission("虚拟摇杆未激活"); return }
        val authority = stickObservation.get()
        val actualAuthorityValid = authority.timestamp >= authorityRequestedMs &&
            LandingSafetyPolicy.authorityValid(authority.enabled, authority.advanced, authority.msdkOwner)
        if (!actualAuthorityValid) {
            sendZeroVelocity("等待SDK确认高级虚拟摇杆控制权")
            if (authorityConfirmed || now - authorityRequestedMs > LandingSafetyPolicy.AUTHORITY_TIMEOUT_MS)
                stopMission("SDK 未确认或已失去 MSDK 高级虚拟摇杆控制权")
            return
        }
        authorityConfirmed = true
        val cameraDown = LandingSafetyPolicy.gimbalReady(state.gimbalPitch, state.gimbalRoll, state.gimbalRelativeYaw)
        if (!cameraDown) {
            sendZeroVelocity("等待云台实际姿态到位")
            gimbalStableSinceMs = 0L
            if (downwardCameraReady || now - gimbalPrepareStartedMs > LandingSafetyPolicy.GIMBAL_TIMEOUT_MS)
                stopMission("云台未稳定到达下视角度或下视姿态已失效")
            return
        }
        if (!downwardCameraReady) {
            sendZeroVelocity("等待云台连续稳定${LandingSafetyPolicy.GIMBAL_STABLE_MS}ms")
            if (gimbalStableSinceMs == 0L) gimbalStableSinceMs = now
            if (now - gimbalStableSinceMs < LandingSafetyPolicy.GIMBAL_STABLE_MS) return
            downwardCameraReady = true
            searchStartedMs = now
            Log.i(TAG, "SDK 已确认云台稳定下视，开始识别机巢类型")
            recordLandingDiagnostic("降落入口", "GIMBAL_READY 下视已稳定，开始识别；" +
                "旧板至少${LegacyMarkerLandingConfig.MIN_VISIBLE_MARKERS}个可靠已知码即可纠偏，新版仍需双码；" +
                "旧板首个有效帧锁定，新版类型确认${LandingDockSession.REQUIRED_FRAMES}帧，跨度${LandingDockSession.MIN_CONFIRM_MS}ms，" +
                "帧间隔上限${LandingDockSession.MAX_FRAME_GAP_MS}ms，控制测量上限${VISION_HOLD_MS}ms")
        }

        val curMode = lastKnownFlightMode
        if (curMode.isNotEmpty() && !isAllowedFlightMode(curMode)) {
            stopMission("飞手切挡接管 ($curMode)")
            return
        }

        val lockedType = dockSession.lockedType()
        if (lockedType != null && announcedDockType != lockedType) {
            announcedDockType = lockedType
            Log.i(TAG, "本次降落锁定${lockedType.label}，任务结束前禁止切换")
            OperationLogger.state("视觉降落", "本次机巢类型锁定：${lockedType.label}")
            onDockTypeLocked?.invoke(lockedType)
            onMessage?.invoke("已锁定${lockedType.label}")
        }
        if (missionState != MissionState.SEARCHING && lockedType == null) {
            stopMission("尚未确认机巢类型，禁止进入下降流程"); return
        }
        val v = visionRef.get()
        val validMeasurement = lockedType != null && v.dockType == lockedType && dockSession.accepts(v.sessionId, lockedType) &&
                v.targetId != -1 && v.errX.isFinite() && v.errY.isFinite() &&
                v.depthZ.isFinite() && v.depthZ > 0.05 && v.yawDeg.isFinite()
        val invalidation = visionInvalidation.get()
        traceInvalidations += (invalidation - consumedVisionInvalidation).coerceAtLeast(0L)
        val continuityBroken = invalidation != consumedVisionInvalidation ||
            !LandingVisionPolicy.isFresh(now, v.timestamp, validMeasurement, LandingVisionPolicy.MAX_FRAME_GAP_MS)
        if (continuityBroken) {
            validVisionFrameCount = 0
            alignmentGate.reset()
            if (lockedType == LandingDockType.LEGACY_MULTI && missionState == MissionState.LANDING) {
                legacyHoverGate.onVisionGap(now, invalidation - consumedVisionInvalidation)
            } else {
                legacyHoverGate.reset("识别中断，重新等待稳定")
            }
            handoffStableSinceMs = 0L
        }
        consumedVisionInvalidation = invalidation
        val isFrameValid = LandingVisionPolicy.isFresh(now, v.timestamp, validMeasurement, VISION_HOLD_MS)
        val isNewFrame = isFrameValid && v.timestamp > lastValidVisionTimeMs
        if (isNewFrame) {
            traceFreshMeasurements++
            validVisionFrameCount = LandingVisionPolicy.nextStableFrameCount(
                validVisionFrameCount, lastValidVisionTimeMs, v.timestamp, REQUIRED_STABLE_FRAMES)
            lastValidVisionTimeMs = v.timestamp
            frameRate.record(v.timestamp)
        }
        val neverSeenTarget = lastValidVisionTimeMs == 0L
        if (!isFrameValid) traceWaitCycles++
        // 最近有效帧速率（Hz），决定大角度时是否允许把角速度上限从 20 提到 35 °/s
        val recentFps = frameRate.hz()
        val timeSinceLastValidMs = if (neverSeenTarget) now - searchStartedMs else now - lastValidVisionTimeMs
        logSearchGate(now, validMeasurement, isFrameValid)

        var tPitch = 0.0; var tRoll = 0.0; var tYaw = 0.0; var tThrottle = 0.0

        when {
            missionState == MissionState.SEARCHING && now - searchStartedMs > INITIAL_SEARCH_TIMEOUT_MS -> {
                stopMission("机巢识别/稳定帧确认超过20秒；${recognitionSummary(now)}"); return
            }
            !neverSeenTarget && timeSinceLastValidMs > VISION_STALE_MS -> { stopMission("目标丢失超时"); return }
            !isFrameValid -> {
                if (lockedType == LandingDockType.LEGACY_MULTI && missionState == MissionState.LANDING && legacyProgress.expired(now)) {
                    stopMission("旧板等待新帧期间已达到30秒无收敛或60秒总时限，交回人工")
                    return
                }
                if (!LandingSafetyPolicy.motionSettled(state.velX, state.velY, state.velZ, state.pitch, state.roll))
                    handoffStableSinceMs = 0L
                if (lockedType == LandingDockType.LEGACY_MULTI)
                    legacyHoverGate.onMotionState(now, LegacyHoverLandingPolicy.motionReady(
                        state.velX, state.velY, state.velZ, state.pitch, state.roll))
                if (now - lastTelemetryMs >= TELEMETRY_INTERVAL) {
                    lastTelemetryMs = now
                    val phase = if (missionState == MissionState.SEARCHING) "识别" else "等待新帧"
                    val blocking = if (lockedType == null) recognitionSummary(now) else
                        if (lockedType == LandingDockType.LEGACY_MULTI && missionState == MissionState.LANDING)
                            "等待新鲜测量｜${legacyHoverGate.status.blocking}"
                        else "跟踪帧 $validVisionFrameCount/$REQUIRED_STABLE_FRAMES｜${recognitionSummary(now)}"
                    onLandingTelemetry?.invoke(LandingTelemetry(phase, Double.NaN, Double.NaN,
                        Double.NaN, false, 0.0, recentFps, blocking))
                }
                // 平移/升降仍然立即清零。
                cmdPitch = 0.0; cmdRoll = 0.0; cmdThrottle = 0.0
                // 航向允许"限时保持"：视觉帧率偏低时若每个失效帧都把角速度清 0，
                // 加速度限幅（30 °/s²）会让有效转速掉到命令值的 1/3，180° 转头必然撞超时。
                // 保持 300 ms 的过冲上界只有当次误差的 24%，下一帧立即按新误差回算，不会摆动。
                val turning = missionState == MissionState.ALIGN_YAW || missionState == MissionState.LANDING
                if (turning && LandingSafetyPolicy.shouldHoldYaw(now, lastValidVisionTimeMs)) {
                    tYaw = cmdYaw   // 维持当前角速度，交给末尾的加速度限幅平滑
                    if (now - holdYawLogMs >= 500L) {
                        holdYawLogMs = now
                        Log.d(TAG, "🧭 视觉帧失效，保持 yaw ${"%.1f".format(cmdYaw)}°/s（≤${LandingSafetyPolicy.YAW_HOLD_MS}ms）")
                    }
                } else {
                    cmdYaw = 0.0
                }
            }
            else -> {
                when (missionState) {
                    MissionState.SEARCHING -> {
                        if (LandingVisionPolicy.canStartAlignment(lockedType, validVisionFrameCount, REQUIRED_STABLE_FRAMES)) {
                            if (lockedType == LandingDockType.LEGACY_MULTI) {
                                missionState = MissionState.LANDING
                                legacyHoverGate.reset()
                                legacyHoverStartedMs = now
                                                                                                        legacyProgress.start(now)
                            } else {
                                missionState = MissionState.ALIGN_YAW
                                alignYawStartTimeMs = now
                            }
                            val transition = "SEARCHING -> $missionState dock=$lockedType " +
                                "tracking=$validVisionFrameCount confirmation=${dockSession.confirmationStatus()}"
                            recordLandingDiagnostic("降落阶段", transition)
                        }
                        if (now - lastTelemetryMs >= 500L) {
                            lastTelemetryMs = now
                            onLandingTelemetry?.invoke(
                                LandingTelemetry("识别", Double.NaN, Double.NaN, Double.NaN,
                                    false, 0.0, recentFps, recognitionSummary(now))
                            )
                        }
                    }
                    MissionState.ALIGN_YAW -> {
                        if (now - alignYawStartTimeMs > ALIGN_YAW_TIMEOUT_MS) {
                            stopMission("机巢航向对齐超时")
                            return
                        } else if (abs(v.yawDeg) < LandingSafetyPolicy.ENTER_YAW_ERROR_DEG) {
                            missionState = MissionState.LANDING
                            recordLandingDiagnostic("降落阶段", "ALIGN_YAW -> LANDING yaw=${v.yawDeg} dock=$lockedType")
                            enterLandingStateTimeMs = now
                            descentWatchdog.reset()
                            lowAltStallSinceMs = 0L
                            lowAltStallDepth = Double.NaN
                        } else if (!v.yawDeg.isNaN()) {
                            // 误差 >30° 且视觉帧率 ≥3 fps 时上限放到 35 °/s（C），否则维持 20 °/s。
                            tYaw = LandingSafetyPolicy.alignmentYawRate(v.yawDeg, recentFps)
                        }
                        if (now - lastAlignYawLogTime > 200L) {
                            lastAlignYawLogTime = now
                            Log.d(TAG, "🧭 ALIGN_YAW err=${"%.1f".format(v.yawDeg)}° tYaw=${"%.1f".format(tYaw)}°/s fps=${"%.1f".format(recentFps)}")
                        }
                        if (now - lastTelemetryMs >= 500L) {
                            lastTelemetryMs = now
                            onLandingTelemetry?.invoke(
                                LandingTelemetry("航向对齐", Double.NaN, Double.NaN, v.yawDeg,
                                    false, 0.0, recentFps, "航向对齐中")
                            )
                        }
                    }
                    MissionState.LANDING -> {
                        // 持续修正板面航向误差，下降门关闭后的 2°~3° 区间也能重新收敛。
                        tYaw = LandingSafetyPolicy.alignmentYawRate(v.yawDeg)

                        val errForwardCG = -v.errY + DualMarkerLandingConfig.cameraForwardM!!
                        val errRightCG = v.errX + DualMarkerLandingConfig.cameraRightM!!
                        val radialErr = hypot(errForwardCG, errRightCG)
                        var pPitch = KP_XY * errRightCG
                        var pRoll = KP_XY * errForwardCG
                        val vel2d = hypot(pPitch, pRoll)
                        if (vel2d > MAX_XY_VEL) {
                            val scale = MAX_XY_VEL / vel2d
                            pPitch *= scale; pRoll *= scale
                        }
                        tPitch = pPitch; tRoll = pRoll

                        // 统一使用相机到板面的视觉深度，不能与地面超声高度混用。
                        val depth = v.depthZ
                        val stable = validVisionFrameCount >= REQUIRED_STABLE_FRAMES
                        if (lockedType == LandingDockType.LEGACY_MULTI) {
                            val quality = v.legacyQuality
                            val cap = quality?.horizontalSpeedCap ?: 0.0
                            val speed = hypot(tPitch, tRoll)
                            if (speed > cap && speed > 0.0) {
                                tPitch *= cap / speed; tRoll *= cap / speed
                            }
                            val yawCap = quality?.yawRateCap ?: 0.0
                            tYaw = tYaw.coerceIn(-yawCap, yawCap)
                            // 质量下降时立即收窄旧板指令上限，不能靠减速斜坡继续高速使用单码。
                            val previousSpeed = hypot(cmdPitch, cmdRoll)
                            if (previousSpeed > cap && previousSpeed > 0.0) {
                                cmdPitch *= cap / previousSpeed; cmdRoll *= cap / previousSpeed
                            }
                            cmdYaw = cmdYaw.coerceIn(-yawCap, yawCap)
                            tThrottle = 0.0
                            if (processLegacyHoverLanding(now, v, state, errForwardCG, errRightCG, isNewFrame)) return
                        } else {
                            val limits = LandingLimits.forDock(lockedType!!)
                            val aligned = alignmentGate.update(radialErr, v.yawDeg, stable, limits)
                            val settled = LandingSafetyPolicy.motionSettled(state.velX, state.velY, state.velZ, state.pitch, state.roll)
                            if (stable && abs(v.yawDeg) >= limits.realignYawDeg) {
                                recordLandingDiagnostic("降落阶段", "REALIGN yaw=${v.yawDeg} limit=${limits.realignYawDeg}")
                                sendZeroVelocity("航向超限，重新对齐")
                                handoffStableSinceMs = 0L
                                missionState = MissionState.ALIGN_YAW
                                alignYawStartTimeMs = now
                                return
                            }
                            val handoffDepth = LandingDockGeometry.handoffDepthM(lockedType!!)
                            val nestClearance = LandingDockGeometry.clearanceM(lockedType, depth)
                            val watchdogAction = descentWatchdog.update(now, depth)
                            diagnosticLimited("new-gate", now) {
                                "NEW_GATE depth=$depth handoffDepth=$handoffDepth clearance=$nestClearance " +
                                    "radial=$radialErr yaw=${v.yawDeg} limits=$limits " +
                                    "aligned=$aligned stable=$stable frames=$validVisionFrameCount/$REQUIRED_STABLE_FRAMES settled=$settled " +
                                    "watchdog=$watchdogAction ${descentWatchdog.diagnostics(now, depth)} " +
                                    "handoffStableMs=${if (handoffStableSinceMs > 0L) now - handoffStableSinceMs else 0L} " +
                                    "fallbackMs=${if (lowAltStallSinceMs > 0L) now - lowAltStallSinceMs else 0L} fallbackDepth=$lowAltStallDepth"
                            }
                            when (watchdogAction) {
                                LandingDescentWatchdog.Action.RETRY -> {
                                    alignmentGate.reset()
                                    validVisionFrameCount = 0
                                    handoffStableSinceMs = 0L
                                    recordLandingDiagnostic("降落阶段", "DESCENT_RETRY depth=$depth watchdog=$watchdogAction")
                                    sendZeroVelocity("下降无进展，重置对中与稳定帧")
                                    Log.w(TAG, "下降 10 s 无进展，重置对中门与稳定帧计数后重试")
                                    onMessage?.invoke("⚠️ 下降 10 秒无进展，已重置对中条件重试")
                                    return
                                }
                                LandingDescentWatchdog.Action.STOP -> {
                                    stopMission("下降长时间无进展（对中/识别异常，间隙 ${"%.2f".format(nestClearance)} m），交回人工")
                                    return
                                }
                                LandingDescentWatchdog.Action.CONTINUE -> Unit
                            }
                            // 低空兜底：交接高度上方 15 cm 内、偏差在限幅内、已稳定，但 3.5 s 无 2 cm 进展
                            // → 带偏差交给 DJI。限幅按机巢类型取（新版 4 cm/3°、旧版 10 cm/8°）。
                            val fallbackAllowed = depth > handoffDepth &&
                                LandingSafetyPolicy.lowAltitudeFallbackAllowed(
                                    nestClearance,
                                    DualMarkerLandingConfig.handoffClearanceM!!,
                                    radialErr,
                                    v.yawDeg,
                                    aligned,
                                    stable,
                                    settled,
                                    limits.fallbackRadialM,
                                    limits.fallbackYawDeg
                                )
                            if (fallbackAllowed && isNewFrame) {
                                if (lowAltStallSinceMs == 0L ||
                                    lowAltStallDepth - depth >= LandingSafetyPolicy.FALLBACK_MIN_PROGRESS_M) {
                                    lowAltStallSinceMs = now
                                    lowAltStallDepth = depth
                                } else if (now - lowAltStallSinceMs >= LandingSafetyPolicy.FALLBACK_WINDOW_MS) {
                                    val radialCm = "%.1f".format(radialErr * 100)
                                    val yawDeg = "%.1f".format(v.yawDeg)
                                    onMessage?.invoke("⚠️ 带偏差交接：径向 $radialCm cm / 航向 $yawDeg°")
                                    triggerFinalLanding(
                                        "低空 3.5 s 无进展且偏差在限幅内（径向 $radialCm cm、航向 $yawDeg°），带偏差交接"
                                    )
                                    return
                                }
                            } else if (!fallbackAllowed) {
                                lowAltStallSinceMs = 0L
                            }
                            if (aligned && settled && LandingVisionPolicy.canHandoff(depth, handoffDepth, radialErr, v.yawDeg, stable, limits)) {
                                if (handoffStableSinceMs == 0L) handoffStableSinceMs = now
                                if (isNewFrame && now - handoffStableSinceMs >= LandingSafetyPolicy.HANDOFF_STABLE_MS) {
                                    triggerFinalLanding()
                                    return
                                }
                            } else {
                                handoffStableSinceMs = 0L
                            }
                            // 达到交接高度但未对中时只修正水平位置，不继续盲降。
                            // 分两档：对中良好用正常速度；偏离 5 cm 以外但仍在门内（≤12 cm/8°）时
                            // 慢速蠕降，做到"只要没偏太多就继续降"，同时给纠偏留时间。
                            if (aligned && stable && depth > handoffDepth) {
                                val creep = limits.creepEnabled &&
                                    (radialErr > limits.normalRadialM || abs(v.yawDeg) >= limits.normalYawDeg)
                                val vMax = if (creep) DESCENT_CREEP_MAX else DESCENT_VEL_MAX
                                val vMin = if (creep) DESCENT_CREEP_MIN else DESCENT_VEL_MIN
                                val desiredVelZ = -((depth - handoffDepth) * DESCENT_K)
                                    .coerceIn(vMin, vMax)
                                val currentVelZUp = -state.velZ
                                tThrottle = (desiredVelZ + KP_Z_VEL * (desiredVelZ - currentVelZUp))
                                    .coerceIn(MAX_DESCEND_VEL, 0.0)
                            } else {
                                cmdThrottle = 0.0
                            }
                            // 每 500 ms 打印一次下降状态：用来区分"在下但慢"和"门关着在悬停纠偏"。
                            if (now - lastLandingStatusLogMs >= 500L) {
                                lastLandingStatusLogMs = now
                                val blocking = when {
                                    !isFrameValid -> "识别丢帧"
                                    !stable -> "稳定帧不足($validVisionFrameCount/$REQUIRED_STABLE_FRAMES)"
                                    !aligned -> "未对中"
                                    depth <= handoffDepth -> "已到交接高度等稳定"
                                    else -> "下降中"
                                }
                                Log.i(
                                    TAG,
                                    "LANDING depth=${"%.2f".format(depth)}m " +
                                        "clearance=${"%.2f".format(nestClearance)}m " +
                                        "radial=${"%.1f".format(radialErr * 100.0)}cm " +
                                        "yaw=${"%.1f".format(v.yawDeg)}° aligned=$aligned " +
                                        "thr=${"%.2f".format(tThrottle)}m/s fps=${"%.1f".format(recentFps)} " +
                                        "blocking=$blocking"
                                )
                                lastTelemetryMs = now
                                onLandingTelemetry?.invoke(
                                    LandingTelemetry(
                                        phase = "下降",
                                        clearanceM = nestClearance,
                                        radialCm = radialErr * 100.0,
                                        yawDeg = v.yawDeg,
                                        aligned = aligned,
                                        throttle = tThrottle,
                                        fps = recentFps,
                                        blocking = blocking
                                    )
                                )
                            }
                        }
                    }
                    else -> {}
                }
            }
        }

        cmdPitch    = accelLimit(cmdPitch, tPitch, MAX_XY_ACCEL)
        cmdRoll     = accelLimit(cmdRoll, tRoll, MAX_XY_ACCEL)
        cmdYaw      = accelLimit(cmdYaw, tYaw, MAX_YAW_ACCEL)
        cmdThrottle = accelLimit(cmdThrottle, tThrottle, MAX_Z_ACCEL)
        if (lockedType == LandingDockType.LEGACY_MULTI) {
            val limited = LegacyControlLimits.horizontal(cmdPitch, cmdRoll, v.legacyQuality?.horizontalSpeedCap ?: 0.0)
            cmdPitch = limited.first; cmdRoll = limited.second
        }
        diagnosticLimited("control", now) {
            val forward = -v.errY + (DualMarkerLandingConfig.cameraForwardM ?: Double.NaN)
            val right = v.errX + (DualMarkerLandingConfig.cameraRightM ?: Double.NaN)
            "CONTROL frameAt=${v.timestamp} frameAgeMs=${if (v.timestamp > 0) now - v.timestamp else -1L} " +
                "valid=$isFrameValid new=$isNewFrame stableFrames=$validVisionFrameCount " +
                "raw=(x=${v.errX},y=${v.errY},depth=${v.depthZ},yaw=${v.yawDeg}) " +
                "corrected=(forward=$forward,right=$right,radial=${hypot(forward,right)}) " +
                "target=(pitch=$tPitch,roll=$tRoll,yaw=$tYaw,z=$tThrottle) " +
                "sent=(pitch=$cmdPitch,roll=$cmdRoll,yaw=$cmdYaw,z=$cmdThrottle) " +
                "actualVelocity=(${state.velX},${state.velY},${state.velZ}) alignmentOpen=${alignmentGate.open} " +
                "handoffStableMs=${if (handoffStableSinceMs > 0) now - handoffStableSinceMs else 0} " +
                "loops=$traceCycles maxLoopGapMs=$traceMaxCycleGapMs"
        }
        if (lockedType == LandingDockType.LEGACY_MULTI) diagnosticLimited("legacy-window", now) {
            "LEGACY_WINDOW status=${legacyHoverGate.status} elapsedMs=${if (legacyHoverStartedMs > 0) now - legacyHoverStartedMs else 0}"
        }

        val param = VirtualStickFlightControlParam().apply {
            rollPitchControlMode = RollPitchControlMode.VELOCITY
            yawControlMode = YawControlMode.ANGULAR_VELOCITY
            verticalControlMode = VerticalControlMode.VELOCITY
            rollPitchCoordinateSystem = FlightCoordinateSystem.BODY
            roll = cmdRoll; pitch = cmdPitch; yaw = cmdYaw; verticalThrottle = cmdThrottle
        }
        runCatching {
            VirtualStickManager.getInstance().sendVirtualStickAdvancedParam(param)
            lastCmdSendTime = SystemClock.elapsedRealtime()
        }.onFailure {
            traceSendFailures++
            diagnosticLimited("send-failure") { "SEND_FAILURE advancedParam error=${it.javaClass.simpleName}:${it.message}" }
        }
    }

    private fun accelLimit(current: Double, target: Double, maxAccel: Double): Double {
        val maxDelta = maxAccel * DT
        return current + (target - current).coerceIn(-maxDelta, maxDelta)
    }

    private fun pollFlightStatusSync() {
        runCatching {
            val km = KeyManager.getInstance()
            val prev = aircraftStateRef.get()
            val isFlying = km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsFlying)) ?: prev.isFlying
            val alt = km.getValue(KeyTools.createKey(FlightControllerKey.KeyAltitude))?.toDouble() ?: prev.altitude
            // DJI KeyUltrasonicHeight 单位为分米；仅作遥测，不用它推断回波命中了巢顶还是地面。
            val ultra = km.getValue(KeyTools.createKey(FlightControllerKey.KeyUltrasonicHeight))?.toDouble()?.div(10.0)
            val att = km.getValue(KeyTools.createKey(FlightControllerKey.KeyAircraftAttitude))
            val vel = km.getValue(KeyTools.createKey(FlightControllerKey.KeyAircraftVelocity))
            val gimbal = km.getValue(KeyTools.createKey(GimbalKey.KeyGimbalAttitude, currentCameraIndex))
            val relativeYaw = km.getValue(KeyTools.createKey(GimbalKey.KeyYawRelativeToAircraftHeading, currentCameraIndex))
            val mode = km.getValue(KeyTools.createKey(FlightControllerKey.KeyFlightMode))?.name
            if (!mode.isNullOrEmpty()) lastKnownFlightMode = mode

            // 维护超声波无效帧计数器
            if (ultra == null || ultra <= 0.0) {
                ultrasonicInvalidFrameCount = min(ultrasonicInvalidFrameCount + 1, 20)
            } else {
                ultrasonicInvalidFrameCount = 0
            }

            aircraftStateRef.set(AircraftState(
                isFlying = isFlying, altitude = alt,
                ultrasonicHeight = if (ultra != null && ultra > 0.0) ultra else Double.NaN,
                pitch = att?.pitch ?: Double.NaN, roll = att?.roll ?: Double.NaN,
                yaw = att?.yaw ?: Double.NaN, velX = vel?.x ?: Double.NaN,
                velY = vel?.y ?: Double.NaN, velZ = vel?.z ?: Double.NaN,
                gimbalPitch = gimbal?.pitch ?: Double.NaN, gimbalRoll = gimbal?.roll ?: Double.NaN,
                gimbalRelativeYaw = relativeYaw ?: Double.NaN,
                sampledAt = SystemClock.elapsedRealtime()
            ))
        }.onFailure {
            // 整次读取失败时也不能把上一轮姿态/速度当作仍然有效。
            aircraftStateRef.updateAndGet { previous -> previous.copy(yaw = Double.NaN, velX = Double.NaN,
                velY = Double.NaN, velZ = Double.NaN, gimbalPitch = Double.NaN) }
            Log.w(TAG, "飞行遥测读取失败", it)
            if (isControlBusy()) diagnosticLimited("telemetry-error") { "TELEMETRY_READ_FAIL ${it.javaClass.simpleName}:${it.message}" }
        }
    }

    private fun pollTelemetryToUI() {
        val km = KeyManager.getInstance()
        val vel = km.getValue(KeyTools.createKey(FlightControllerKey.KeyAircraftVelocity))
        if (vel is Velocity3D) onSpeedUpdate?.invoke(vel.x, vel.y, vel.z)

        val pct = km.getValue(KeyTools.createKey(BatteryKey.KeyChargeRemainingInPercent))
        if (pct is Int) onBatteryUpdate?.invoke(pct)
        if (isControlBusy()) diagnosticLimited("battery", intervalMs = 5000L) { "BATTERY percentage=$pct" }

        val yaw = aircraftStateRef.get().yaw
        if (!yaw.isNaN()) {
            val now = SystemClock.elapsedRealtime()
            if (!lastUiYawDeg.isNaN() && lastUiYawTime > 0) {
                val dt = (now - lastUiYawTime) / 1000.0
                if (dt > 0.0) {
                    var delta = yaw - lastUiYawDeg
                    if (delta > 180.0) delta -= 360.0 else if (delta < -180.0) delta += 360.0
                    onYawRateUpdate?.invoke(delta / dt)
                }
            }
            lastUiYawDeg = yaw; lastUiYawTime = now
        }
    }

    private fun startWatchdog() {
        stopWatchdog()
        lastCmdSendTime = SystemClock.elapsedRealtime()
        watchdogTimer = Timer("FlightWatchdog").also { t ->
            t.scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    if (taskStateRef.get() == TaskState.LANDING) {
                        val delay = SystemClock.elapsedRealtime() - lastCmdSendTime
                        if (delay > 2500L) {
                            recordLandingDiagnostic("降落看门狗", "WATCHDOG_TIMEOUT commandGapMs=$delay maxLoopGapMs=$traceMaxCycleGapMs")
                            stopMission("通信阻塞超时 ($delay ms)")
                        }
                    }
                }
            }, 200, 100)
        }
    }

    private fun stopWatchdog() { watchdogTimer?.cancel(); watchdogTimer = null }

    private fun isWideCameraSelected(): Boolean = runCatching {
        val source = KeyManager.getInstance().getValue(
            KeyTools.createKey(CameraKey.KeyCameraVideoStreamSource, currentCameraIndex)
        )
        observedCameraSource = source
        source == CameraVideoStreamSourceType.WIDE_CAMERA
    }.getOrDefault(false)

    private fun rotateGimbal(pitchDeg: Double) {
        val requestedAt = SystemClock.elapsedRealtime()
        val generation = missionGeneration
        recordLandingDiagnostic("降落SDK", "GIMBAL_MODE_REQUEST camera=$currentCameraIndex mode=YAW_FOLLOW")
        runCatching { KeyManager.getInstance().setValue(KeyTools.createKey(GimbalKey.KeyGimbalMode, currentCameraIndex), GimbalMode.YAW_FOLLOW, null) }
            .onFailure { recordLandingDiagnostic("降落SDK", "GIMBAL_MODE_EXCEPTION error=${it.javaClass.simpleName}:${it.message}") }
        val rotation = GimbalAngleRotation().apply {
            mode = GimbalAngleRotationMode.ABSOLUTE_ANGLE
            // M4T 支持 -90°。沿用 -87° 会给朝下模型引入随高度变化的前后偏差。
            pitch = pitchDeg.coerceIn(-90.0, 70.0)
            duration = 1.0
        }
        sdkDiagnostic("KeyRotateByAngle", requestedAt, requestedAt, generation,
            "REQUEST pitch=${rotation.pitch} duration=${rotation.duration} camera=$currentCameraIndex")
        runCatching { KeyManager.getInstance().performAction(KeyTools.createKey(GimbalKey.KeyRotateByAngle, currentCameraIndex), rotation,
            object : CommonCallbacks.CompletionCallbackWithParam<EmptyMsg> {
                override fun onSuccess(value: EmptyMsg?) {
                    sdkDiagnostic("KeyRotateByAngle", requestedAt, requestedAt, generation, "ACK_OK_NOT_AT_TARGET")
                    // 接受请求不等于到位，由实际角度检查确认。
                }
                override fun onFailure(error: IDJIError) {
                    sdkDiagnostic("KeyRotateByAngle", requestedAt, requestedAt, generation, "ACK_FAIL", error)
                    controlHandler.post {
                        if (generation == missionGeneration) dispatchError("下视云台请求失败: ${error.description()}")
                    }
                }
            }) }.onFailure {
                recordLandingDiagnostic("降落SDK", "GIMBAL_ROTATE_EXCEPTION requestGen=$generation error=${it.javaClass.simpleName}:${it.message}")
                dispatchError("无法请求云台下视: ${it.message}")
            }
    }
}
