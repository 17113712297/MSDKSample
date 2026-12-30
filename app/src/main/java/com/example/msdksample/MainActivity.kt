package com.example.msdksample

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.graphics.Rect
import android.text.InputType
import com.example.msdksample.logs.OperationLogger
import com.example.msdksample.logs.OperationLogDialog
import com.example.msdksample.health.MotorTemperatureMonitor
import com.example.msdksample.health.MotorTemperaturePolicy
import com.example.msdksample.ui.CruiseSpeedPanel
import com.example.msdksample.ui.LidarRecordingPanel
import com.example.msdksample.ui.FlightMenuController
import com.example.msdksample.ui.MarkerUsageState
import com.example.msdksample.ui.OperationWorkspaceController
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.msdksample.devicereport.DeviceStatusReportManager
import com.example.msdksample.transfer.MediaAutoClearScheduler
import com.example.msdksample.transfer.VideoTransferManager
import dji.sdk.keyvalue.key.CameraKey
import dji.sdk.keyvalue.key.BatteryKey
import dji.sdk.keyvalue.key.DJIKey
import dji.sdk.keyvalue.key.FlightControllerKey
import dji.sdk.keyvalue.key.GimbalKey
import dji.sdk.keyvalue.key.KeyTools
import dji.sdk.keyvalue.key.ProductKey
import dji.sdk.keyvalue.value.camera.CameraVideoStreamSourceType
import dji.sdk.keyvalue.value.common.Attitude
import dji.sdk.keyvalue.value.common.CameraLensType
import dji.sdk.keyvalue.value.common.ComponentIndexType
import dji.sdk.keyvalue.value.common.Velocity3D
import dji.sdk.keyvalue.value.flightcontroller.LowBatteryRTHInfo
import dji.v5.common.callback.CommonCallbacks
import dji.v5.common.error.IDJIError
import dji.v5.manager.KeyManager
import dji.v5.manager.datacenter.MediaDataCenter
import dji.v5.manager.interfaces.ICameraStreamManager
import dji.v5.ux.cameracore.widget.cameracapture.recordvideo.RecordVideoWidget
import dji.v5.ux.cameracore.widget.cameracapture.shootphoto.ShootPhotoWidget
import dji.v5.ux.cameracore.widget.cameracontrols.photovideoswitch.PhotoVideoSwitchWidget
import dji.v5.ux.core.util.DataProcessor
import dji.v5.ux.core.widget.fpv.FPVStreamSourceListener
import dji.v5.ux.core.widget.fpv.FPVWidget
import dji.v5.ux.visualcamera.zoom.FocalZoomWidget
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.disposables.CompositeDisposable
import org.opencv.android.OpenCVLoader
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private val obstacleNoticePopup by lazy { com.example.msdksample.ui.ObstacleNoticePopup(this) }

    companion object {
        const val TAG = "DBG_CAM"
        const val TAG_SDK = "DBG_SDK"
        const val REATTACH_DELAY = 3_000L
        const val POLL_INTERVAL = 500L

        /** 媒体传输提示条的停留时间：最后一条消息之后 3 秒自动消失 */
        const val TRANSIENT_STATUS_DURATION_MS = 3_000L

        /** 调试包仿真广播 action（release 包不注册接收器） */
        const val DEBUG_SIM_ACTION = "com.example.msdksample.DEBUG_SIM"
    }

    private lateinit var fpvWidget: FPVWidget
    private lateinit var shootPhotoWidget: ShootPhotoWidget
    private lateinit var recordVideoWidget: RecordVideoWidget
    private lateinit var focalZoomWidget: FocalZoomWidget
    private lateinit var photoVideoSwitchWidget: PhotoVideoSwitchWidget

    private lateinit var btnLensWide: Button
    private lateinit var btnLensZoom: Button
    private lateinit var btnLensThermal: Button
    private lateinit var btnLiveStreamPanel: Button
    private lateinit var btnLiveStreamAction: Button

    private var btnAutoLanding: Button? = null
    private var btnTakeoff: Button? = null

    // ── 任务控制（暂停 / 继续 / 返航）──────────────────────
    private lateinit var btnMissionPause: Button
    private lateinit var btnMissionResume: Button
    private lateinit var btnMissionReturn: Button
    private val missionCtrl = MissionController()
    private var previewDialog: AlertDialog? = null
    private var rthDialog: AlertDialog? = null
    private var rthAudio: MediaPlayer? = null
    private var rthRequestAt=0L
    private var rthSampleRequestAt=0L
    @Volatile private var rthUiActive=false

    private lateinit var xSpeedText: TextView
    private lateinit var ySpeedText: TextView
    private lateinit var zSpeedText: TextView
    private lateinit var yawRateText: TextView
    private lateinit var remainingTimeText: TextView
    private lateinit var taskStatusText: TextView
    private lateinit var landingStatusText: TextView
    private lateinit var gimbalText: TextView
    private lateinit var missionStatusText: TextView
    private lateinit var motorTemperatureText: TextView
    private lateinit var transientStatusLayout: LinearLayout
    private lateinit var transientStatusText: TextView
    private var transientStatusHideRunnable: Runnable? = null
    /** 设置页与工具页的“媒体自动上传”开关，任一变化时互相同步 */
    private val mediaUploadSwitches = mutableListOf<androidx.appcompat.widget.SwitchCompat>()
    private var syncingMediaUploadSwitch = false
    private lateinit var functionMenu: FlightMenuController
    private lateinit var operationWorkspace: OperationWorkspaceController
    private var collectionWorkspaceActive = false
    /** 本轮采点内车顶起点/终点各只记录一次，起点必须先于终点。弹窗与主画面共用这一份状态。 */
    private val collectMarkers = MarkerUsageState()
    private var collectDialog: AlertDialog? = null
    private var motorTemperatureMonitor: MotorTemperatureMonitor? = null
    private lateinit var liveStreamLayout: LinearLayout
    private lateinit var liveStreamAddressText: TextView
    private lateinit var liveStreamStatusText: TextView
    private lateinit var liveStreamAddressInput: EditText
    private lateinit var btnLiveStreamSave: Button

    // ── ★ 速度控制面板 ─────────────────────────────────────────
    private lateinit var velocityPanel: VelocityControlPanel
    private lateinit var btnVelStartStop: Button
    private lateinit var btnVelZero: Button
    private lateinit var btnVelYawMinus: Button
    private lateinit var btnVelYawPlus: Button
    private lateinit var btnVelXMinus: Button
    private lateinit var btnVelXPlus: Button
    private lateinit var btnVelYMinus: Button
    private lateinit var btnVelYPlus: Button
    private lateinit var btnVelZMinus: Button
    private lateinit var btnVelZPlus: Button
    private lateinit var txtVelStatus: TextView

    private var currentCameraIndex: ComponentIndexType = ComponentIndexType.LEFT_OR_MAIN

    // ── FPV 视频源兜底 ──────────────────────────────────────────
    // onAvailableCameraUpdated 只在"相机可用性变化"时回调一次。重装 App 后是冷启动，
    // 飞机早已连接，SDK 可能在 Activity 注册监听之前就发完这次回调 → FPVWidget 的视频源
    // 一直停在 UNKNOWN，表现为"遥控器连着、遥测正常，但画面全黑"。
    private val fpvSourceHandler = Handler(Looper.getMainLooper())
    private var fpvSourceConfirmed = false
    private var fpvFallbackLensApplied = false

    private val cameraSourceProcessor = DataProcessor.create(
        Pair(ComponentIndexType.UNKNOWN, CameraLensType.UNKNOWN)
    )
    private var compositeDisposable: CompositeDisposable? = null

    private var lastYawDeg = Double.NaN
    private var lastYawTimeMs = 0L
    private val waypointCtrl = DroneControlService.waypointController

    private lateinit var modeController: ModeController
    private lateinit var btnModeMapping: Button
    private lateinit var btnModeCollect: Button
    private lateinit var btnModeCruise: Button
    private lateinit var btnModeSettings: Button

    private var testCameraController: CameraController? = null
    private var visionController: VisionController? = null
    private lateinit var liveStreamController: LiveStreamController
    private lateinit var deviceStatusReportManager: DeviceStatusReportManager
    private lateinit var videoTransferManager: VideoTransferManager
    private var autoClearScheduler: MediaAutoClearScheduler? = null
    private lateinit var photoStore: WaypointPhotoStore
    private var photoCapturer: WaypointPhotoCapturer? = null
    private var photoCameraController: CameraController? = null
    private lateinit var landingController: LandingController
    private lateinit var preflightController: PreflightController
    private var operationLogDialog: OperationLogDialog? = null
    private var lastLoggedStreamState: Triple<Boolean, Boolean, Boolean>? = null
    private var sdkTapTarget: View? = null
    private var sdkTapLabel: String? = null
    private var sdkTapX = 0f
    private var sdkTapY = 0f
    private val visionOperations = VisionOperationGate()
    private data class VisionFrame(val bytes: ByteArray, val width: Int, val height: Int,
                                   val capturedAt: Long, val landingId: Long?, val checkId: Long?)
    private val visionFrames = LatestFrameProcessor<VisionFrame>(
        { processVisionFrame(it) }, { error ->
            Log.e(TAG, "视觉工作线程异常", error)
            if (::landingController.isInitialized) landingController.noteFrameEvent(LandingFrameEvent.WORKER_ERROR,
                detail = "${error.javaClass.simpleName}:${error.message}")
        })
    @Volatile private var currentTargetId = -1
    @Volatile private var previousLandingState: TaskState = TaskState.INACTIVE

    private var isLiveStreamPanelVisible = false
    private var renderedLiveStreamAddress: String? = null
    private var recordingMonitorKey: DJIKey<Boolean>? = null
    private var lastRecordingState: Boolean? = null

    private val pollHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (previewDialog != null && !canPreviewReturn()) previewDialog?.dismiss()
            pollVelocity()
            pollYawRate()
            pollGimbal()
            pollRemainingFlightTime()
            pollHandler.postDelayed(this, POLL_INTERVAL)
        }
    }

    private val availableCameraUpdatedListener =
        object : ICameraStreamManager.AvailableCameraUpdatedListener {
            override fun onAvailableCameraUpdated(list: MutableList<ComponentIndexType>) {
                Log.d(TAG, "onAvailableCameraUpdated: $list")
                runOnUiThread {
                    if (list.isNullOrEmpty()) return@runOnUiThread
                    // 记录全部可用相机部件，清理媒体文件时逐个遍历
                    VideoTransferManager.knownCameraIndexes = list.toList()
                    val source = if (list.contains(ComponentIndexType.LEFT_OR_MAIN)) {
                        ComponentIndexType.LEFT_OR_MAIN
                    } else {
                        list[0]
                    }

                    currentCameraIndex = source
                    fpvWidget.updateVideoSource(source)
                    if (::liveStreamController.isInitialized) {
                        liveStreamController.updateLiveStreamCameraSource(source)
                    }
                    registerRecordingStateListener()
                    if (::landingController.isInitialized) {
                        landingController.currentCameraIndex = source
                    }
                    if (::preflightController.isInitialized) {
                        preflightController.currentCameraIndex = source
                    }
                }
            }

            override fun onCameraStreamEnableUpdate(map: MutableMap<ComponentIndexType, Boolean>) {
                Log.d(TAG, "onCameraStreamEnableUpdate: $map")
                if (map[currentCameraIndex] == false) {
                    Log.w(TAG, "当前相机流被关闭，500 ms 后重新绑定 FPV 源")
                    fpvSourceHandler.postDelayed({
                        fpvSourceConfirmed = false
                        ensureFpvSource("stream-disabled")
                    }, 500L)
                }
            }
        }

    /**
     * 兜底设置 FPV 视频源。
     *
     * 正常情况下由 [availableCameraUpdatedListener] 回调设置；但该回调是一次性的，
     * 冷启动（尤其是重装后）可能赶在监听注册之前就发完，此时需要主动补一次。
     * 已通过 StreamSource 回调确认过源时直接返回，不影响正常流程。
     */
    private fun ensureFpvSource(reason: String) {
        if (!::fpvWidget.isInitialized) return
        if (fpvSourceConfirmed) return
        val source = currentCameraIndex.takeIf { it != ComponentIndexType.UNKNOWN }
            ?: ComponentIndexType.LEFT_OR_MAIN
        Log.i(TAG, "ensureFpvSource($reason) -> $source")
        fpvWidget.updateVideoSource(source)
    }

    /**
     * 启动后按 1 s / 3 s / 6 s 补设 FPV 源；一旦收到 StreamSource 回调就停止。
     * 最后一次仍未确认时强制切一次广角（等价于操作员手动点"广角"），这是已知最有效的自救。
     */
    private fun scheduleFpvSourceRetries() {
        fpvSourceHandler.removeCallbacksAndMessages(null)
        val retries = longArrayOf(1_000L, 3_000L, 6_000L)
        retries.forEachIndexed { index, delay ->
            fpvSourceHandler.postDelayed({
                if (fpvSourceConfirmed) return@postDelayed
                ensureFpvSource("retry#$index")
                if (index == retries.lastIndex && !fpvSourceConfirmed && !fpvFallbackLensApplied) {
                    // 没连飞机时不要发镜头指令，否则会弹一条"切换失败"的 Toast
                    val connected = runCatching {
                        KeyManager.getInstance().getValue(KeyTools.createKey(ProductKey.KeyConnection))
                    }.getOrNull() == true
                    if (connected) {
                        fpvFallbackLensApplied = true
                        Log.w(TAG, "FPV 源 6 s 未确认，强制切一次广角")
                        switchLens(CameraVideoStreamSourceType.WIDE_CAMERA)
                    } else {
                        Log.i(TAG, "FPV 源未确认且飞机未连接，跳过强制切广角")
                    }
                }
            }, delay)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Thread {
            val ok = OpenCVLoader.initDebug()
            Log.i(TAG, "OpenCV init: $ok")
        }.start()

        setContentView(R.layout.activity_main)
        initUIWidgets()
        functionMenu = FlightMenuController(this,
            onPauseMission = { if (missionCtrl.canPause) missionCtrl.pause() },
            onAbortLanding = {
                if (::landingController.isInitialized && landingController.getTaskState() != TaskState.INACTIVE) {
                    landingController.stopMission("用户快捷中止降落")
                    runCatching { testCameraController?.stopVideoStream() }
                }
            },
            onStopVelocity = {
                if (::velocityPanel.isInitialized && velocityPanel.getState() == VelocityControlPanel.PanelState.ACTIVE) {
                    velocityPanel.requestStop()
                    velocityPanel.updateStartButtonState(btnVelStartStop)
                }
            })
        operationWorkspace = OperationWorkspaceController(this,
            markerState = collectMarkers,
            onRecord = { waypointCtrl.recordWaypoint() },
            onStartMarker = { recordStartMarker() },
            onEndMarker = { recordEndMarker() },
            onSave = { saveCollectedWaypoints() },
            onClear = { confirmClearWaypoints() },
            onGenerateMap = { modeController.collectGen2D() },
            onGeneratePixels = { modeController.collectGenPixel() },
            onFinish = { confirmFinishCollect() })
        motorTemperatureMonitor = MotorTemperatureMonitor(::renderMotorTemperature)
        OperationLogger.state("界面", "主飞行页面打开")
        findViewById<Button>(R.id.btnOperationLogs).setLoggedClickListener {
            functionMenu.close()
            operationLogDialog?.dismiss()
            operationLogDialog = OperationLogDialog(this).also { it.show() }
        }
        // ★ 工具面板：媒体自动上传开关 + 补传失败媒体 + 一键清理无人机 SD 卡与遥控器媒体
        bindMediaUploadSwitch(findViewById(R.id.swToolsAutoUpload))
        findViewById<Button>(R.id.btnRetryFailedUpload).setLoggedClickListener {
            functionMenu.close()
            confirmRetryFailedUploads()
        }
        findViewById<Button>(R.id.btnClearMediaFiles).setLoggedClickListener {
            functionMenu.close()
            confirmClearMediaFiles()
        }
        // ★ 定时清理：设定间隔天数后由调度器按周期自动执行删除
        bindAutoClearControls()
        modeController = ModeController()
        waypointCtrl.gimbalIndexProvider = { currentCameraIndex }
        waypointCtrl.logCallback = { showTransientStatus(it) }
        waypointCtrl.onStateChanged = {
            renderCollectionWorkspace()
            modeController.onCollectStateChanged?.invoke(modeController.collectState)
        }
        DroneControlService.modeController = modeController
        setupModeController()

        // ★ 任务控制（暂停 / 继续 / 返航）
        DroneControlService.missionController = missionCtrl
        setupMissionButtons()

        try {
            liveStreamController = LiveStreamController(this)
            deviceStatusReportManager = DeviceStatusReportManager {
                liveStreamController.getConfiguredStreamAddress()
            }

            // ★ 航点抓拍：独立相机实例抓取三帧图传画面
            photoStore = WaypointPhotoStore(this)
            photoCameraController = CameraController(currentCameraIndex)
            photoCapturer = WaypointPhotoCapturer(
                store = photoStore,
                cameraProvider = { photoCameraController },
                enabledProvider = { MediaTransferPreferences.isAutoUploadEnabled(this) },
                gimbalIndexProvider = { currentCameraIndex }
            ).also { capturer ->
                capturer.onStatus = { message -> showTransientStatus(message) }
                capturer.onCaptured = { file ->
                    OperationLogger.state("航点抓拍", "已存图 ${file.name}")
                }
            }

            videoTransferManager = VideoTransferManager(
                context = applicationContext,
                streamAddressProvider = { liveStreamController.getConfiguredStreamAddress() },
                cameraIndexProvider = { currentCameraIndex },
                photoStore = photoStore,
                enabledProvider = { MediaTransferPreferences.isAutoUploadEnabled(this) }
            )
            videoTransferManager.statusCallback = { message -> showTransientStatus(message) }
            videoTransferManager.onTransferFinished = { success, summary ->
                OperationLogger.result("视频传输", success, summary)
                val reason = if (success) {
                    "media transfer finished: $summary"
                } else {
                    "media transfer failed: $summary"
                }
                liveStreamController.recoverAfterMediaTransfer(reason)
            }
            // ★ 定时清理：每 N 天自动删一次媒体文件，删除动作直接复用“清除媒体文件”的流程
            autoClearScheduler = MediaAutoClearScheduler(
                context = this,
                clearRunner = { completion ->
                    // 定时清理保留待补传文件和待上传照片，只清 SD 卡与已上传的本地副本
                    videoTransferManager.clearAllMediaFiles(keepFailedUploads = true) { success, summary ->
                        completion(success, summary)
                    }
                },
                mediaBusyProvider = { VideoTransferManager.isMediaBusy() },
                recordingProvider = { isCameraRecordingSafely() },
                onStatus = { message ->
                    runOnUiThread {
                        showTransientStatus(message)
                        OperationLogger.state("定时清理", message)
                        renderAutoClearStatus()
                    }
                }
            ).also { it.start() }
            setupLiveStreamController()
            deviceStatusReportManager.start()
            landingController = LandingController(visionOperations)
            preflightController = PreflightController(visionOperations)
            setupControllerCallbacks()
            DroneControlService.preflightController = preflightController
            DroneControlService.landingController = landingController

            // ★ 注入相机流启停闭包（供 DroneControlService 在 PSDK 触发时调用）
            DroneControlService.onStartCameraStream = {
                runOnUiThread {
                    ensureVisionSystemReady()
                    visionController?.resetTracking()
                    testCameraController?.startVideoStream()
                }
            }
            DroneControlService.onResetVisionTracking = {
                visionController?.resetTracking()
            }
            DroneControlService.onStopCameraStream = {
                runCatching { testCameraController?.stopVideoStream() }
            }

            // ★ 机载上报航点到位（0x79）→ 抓三帧图传画面，停录后随视频一起上传
            DroneControlService.onWaypointArrived = { request ->
                val capturer = photoCapturer
                if (capturer == null) {
                    DroneControlService.sendFrame(DroneCommProtocol.encodeWaypointActionDone(request.sequence))
                } else {
                    capturer.onWaypointArrived(request) {
                        DroneControlService.sendFrame(DroneCommProtocol.encodeWaypointActionDone(request.sequence))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Controller init failed", e)
            showErrorOnUI("控制器初始化失败，请确保飞机已连接")
        }

        // ★ 仅调试包：通过 adb 广播仿真"到点抓拍 / 开录 / 停录"，用于无飞行器时验证链路
        registerDebugSimulationReceiver()

        fpvWidget.isCameraSourceNameVisible = false
        fpvWidget.isCameraSourceSideVisible = false
        fpvWidget.setOnFPVStreamSourceListener(object : FPVStreamSourceListener {
            override fun onStreamSourceUpdated(pos: ComponentIndexType, lens: CameraLensType) {
                Log.d(TAG, "onStreamSourceUpdated: pos=$pos lens=$lens")
                if (pos != ComponentIndexType.UNKNOWN && lens != CameraLensType.UNKNOWN) {
                    // 视频源已真正建立，停止兜底重试
                    fpvSourceConfirmed = true
                    fpvSourceHandler.removeCallbacksAndMessages(null)
                }
                cameraSourceProcessor.onNext(Pair(pos, lens))
            }
        })

        MediaDataCenter.getInstance()
            .getCameraStreamManager()
            .addAvailableCameraUpdatedListener(availableCameraUpdatedListener)

        // 冷启动兜底：注册监听后立刻设一次默认源，并按 1/3/6 秒重试（回调可能已提前发完）
        ensureFpvSource("startup")
        scheduleFpvSourceRetries()

        setupLensButtons()
        setupLiveStreamButton()

        btnAutoLanding?.setLoggedClickListener { onLandingClicked() }
        btnTakeoff?.setLoggedClickListener { onTakeoffClicked() }

        btnModeMapping.setLoggedClickListener { functionMenu.close(); showMappingDialog() }
        btnModeCollect.setLoggedClickListener { functionMenu.close(); showCollectDialog() }
        btnModeCruise.setLoggedClickListener { functionMenu.close(); showCruiseDialog() }
        findViewById<Button>(R.id.btnModeLidar).setLoggedClickListener { functionMenu.close(); showLidarDialog() }
        btnModeSettings.setLoggedClickListener { functionMenu.close(); showSettingsDialog() }

        // ═══════════════════════════════════════════════════════
        // ★ 速度控制面板初始化
        // ═══════════════════════════════════════════════════════
        setupVelocityPanel()

        window.decorView.postDelayed({ reattachStatusWidgets() }, REATTACH_DELAY)
        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, DroneControlService::class.java))
        }
        runCatching { VideoUploadCommandService.start(this) }.onFailure { error ->
            Log.e(TAG, "视频上传服务启动失败", error)
            showErrorOnUI("视频上传服务启动失败：${error.message ?: "请查看日志"}")
        }
    }

    override fun onResume() {
        super.onResume()
        rthUiActive=true
        DroneControlService.onReturnPreview = ::showReturnPreview
        obstacleNoticePopup.showWhileForeground()
        motorTemperatureMonitor?.start()
        // 从权限弹窗/后台回来时补一次视频源（权限确认晚于 Activity 创建的情况）
        ensureFpvSource("resume")
        if (!fpvSourceConfirmed) scheduleFpvSourceRetries()
        if (::liveStreamController.isInitialized) {
            liveStreamController.updateLiveStreamCameraSource(currentCameraIndex)
            liveStreamController.bind()
        }
        registerRecordingStateListener()
        // 回到前台时刷新一次定时清理状态，避免面板长时间显示旧的剩余天数
        renderAutoClearStatus()

        compositeDisposable = CompositeDisposable()
        compositeDisposable?.add(
            cameraSourceProcessor.toFlowable()
                .throttleLast(500, TimeUnit.MILLISECONDS)
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(
                    { (pos, lens) ->
                        if (pos != ComponentIndexType.UNKNOWN) {
                            // FPV 回调里的 lens 有时滞后/不准，优先用相机 Key 的真实镜头选择，
                            // 否则"切到变焦但滑条不出现"（lens 仍报广角）会一直复现。
                            val authoritative = readLensFromKey()
                            applyCameraLensUi(
                                pos,
                                if (authoritative != null) lensForStream(authoritative) else lens
                            )
                            // 抓帧用的相机实例跟随当前相机源，否则切镜头后抓到的是旧镜头画面
                            photoCameraController?.updateCameraIndex(pos)
                        }
                    },
                    { e -> Log.e(TAG, "cameraSource error: ${e.message}") }
                )
        )
        pollHandler.post(pollRunnable)
    }

    override fun onPause() {
        super.onPause()
        rthUiActive=false
        DroneControlService.onReturnPreview = null
        previewDialog?.dismiss()
        rthAudio?.release()
        rthAudio=null
        rthSampleRequestAt=SystemClock.elapsedRealtime()
        rthDialog?.dismiss()
        missionCtrl.returnBudget.invalidate()
        obstacleNoticePopup.hideWhileBackground()
        OperationLogger.state("界面", "主飞行页面退出前台")
        motorTemperatureMonitor?.stop()
        if (::landingController.isInitialized) landingController.stopMission("界面退出前台，中止视觉降落")
        if (::preflightController.isInitialized) preflightController.cancel("界面退出前台，中止预检")
        pollHandler.removeCallbacks(pollRunnable)
        compositeDisposable?.dispose()
        compositeDisposable = null
    }

    // ═══════════════════════════════════════════════════════
    // ★ 仅调试包：仿真入口（便于无飞行器时走通链路）
    //   adb shell am broadcast -a com.example.msdksample.DEBUG_SIM \
    //       --es cmd wp_arrived --ei stop 3 --ei index 5 -p com.example.msdksample
    //   adb shell am broadcast -a com.example.msdksample.DEBUG_SIM \
    //       --es cmd record_start -p com.example.msdksample
    // ═══════════════════════════════════════════════════════
    private var debugSimReceiver: BroadcastReceiver? = null

    private fun registerDebugSimulationReceiver() {
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return
        if (debugSimReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                when (intent.getStringExtra("cmd")) {
                    "wp_arrived" -> {
                        val stop = intent.getIntExtra("stop", 1)
                        val index = intent.getIntExtra("index", 1)
                        Log.i(TAG, "DEBUG_SIM 航点到位 stop=$stop index=$index")
                        OperationLogger.operation("仿真", "航点到位 stop=$stop index=$index")
                        val callback = DroneControlService.onWaypointArrived
                        if (callback == null) {
                            Log.w(TAG, "DEBUG_SIM onWaypointArrived 未注入")
                        } else {
                            callback.invoke(DroneCommProtocol.WpArrivedPayload(stop, index))
                        }
                    }
                    "record_start" -> {
                        Log.i(TAG, "DEBUG_SIM 开录：先切录像模式 ctrl=${photoCameraController != null}")
                        photoCameraController?.setMode(false) { ok, msg ->
                            Log.i(TAG, "DEBUG_SIM 切模式 ok=$ok msg=$msg")
                            Handler(Looper.getMainLooper()).postDelayed({
                                photoCameraController?.startRecord { ok2, msg2 ->
                                    Log.i(TAG, "DEBUG_SIM 开录结果 ok=$ok2 msg=$msg2")
                                }
                            }, 900)
                        }
                    }
                    "record_stop" -> {
                        Log.i(TAG, "DEBUG_SIM 停录")
                        photoCameraController?.stopRecord { ok, msg ->
                            Log.i(TAG, "DEBUG_SIM 停录结果 ok=$ok msg=$msg")
                        }
                    }
                    else -> Log.w(TAG, "DEBUG_SIM 未知指令: ${intent.getStringExtra("cmd")}")
                }
            }
        }
        debugSimReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(DEBUG_SIM_ACTION),
            ContextCompat.RECEIVER_EXPORTED
        )
        Log.i(TAG, "DEBUG_SIM 广播已注册，action=$DEBUG_SIM_ACTION")
    }

    override fun onDestroy() {
        super.onDestroy()
        debugSimReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugSimReceiver = null
        collectDialog?.dismiss()
        collectDialog = null
        waypointCtrl.onStateChanged = null
        waypointCtrl.logCallback = null
        waypointCtrl.gimbalIndexProvider = { ComponentIndexType.LEFT_OR_MAIN }
        if (::modeController.isInitialized) modeController.release()
        operationLogDialog?.dismiss()
        operationLogDialog = null
        motorTemperatureMonitor?.stop()
        fpvSourceHandler.removeCallbacksAndMessages(null)
        MediaDataCenter.getInstance()
            .getCameraStreamManager()
            .removeAvailableCameraUpdatedListener(availableCameraUpdatedListener)
        if (::liveStreamController.isInitialized) {
            liveStreamController.release()
        }
        if (::deviceStatusReportManager.isInitialized) {
            deviceStatusReportManager.stop()
        }
        unregisterRecordingStateListener()
        autoClearScheduler?.release()
        autoClearScheduler = null
        if (::videoTransferManager.isInitialized) {
            videoTransferManager.statusCallback = null
            videoTransferManager.onTransferFinished = null
            videoTransferManager.release()
        }
        DroneControlService.onEnqueueLatestVideoTransfer = null
        DroneControlService.onStartCameraStream = null
        DroneControlService.onStopCameraStream = null
        DroneControlService.onResetVisionTracking = null
        DroneControlService.onWaypointArrived = null
        photoCapturer?.release()
        photoCapturer = null
        transientStatusHideRunnable?.let { pollHandler.removeCallbacks(it) }
        transientStatusHideRunnable = null
        if (::modeController.isInitialized && DroneControlService.modeController === modeController) {
            DroneControlService.modeController = null
        }
        if (DroneControlService.missionController === missionCtrl) {
            missionCtrl.onStateChanged = null
            missionCtrl.onLogMessage = null
            DroneControlService.missionController = null
        }
        if (::landingController.isInitialized && DroneControlService.landingController === landingController) {
            DroneControlService.landingController = null
        }
        if (::preflightController.isInitialized && DroneControlService.preflightController === preflightController) {
            DroneControlService.preflightController = null
        }
        visionFrames.close()
        if (::landingController.isInitialized) landingController.release()
        if (::preflightController.isInitialized) preflightController.release()
        visionController?.release()
        runCatching { testCameraController?.stopVideoStream() }

        // ★ 释放速度控制面板
        if (::velocityPanel.isInitialized) velocityPanel.release()
    }

    private fun pollVelocity() {
        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(FlightControllerKey.KeyAircraftVelocity),
                object : CommonCallbacks.CompletionCallbackWithParam<Velocity3D> {
                    override fun onSuccess(value: Velocity3D?) {
                        value ?: return
                        runOnUiThread {
                            xSpeedText.text = "%+.2f".format(value.x)
                            ySpeedText.text = "%+.2f".format(value.y)
                            zSpeedText.text = "%+.2f".format(value.z)
                        }
                    }

                    override fun onFailure(error: IDJIError) = Unit
                }
            )
        } catch (_: Exception) {
        }
    }

    /** 云台俯仰角常显（下视时应接近 -90°）。 */
    private fun pollGimbal() {
        try {
            val att = KeyManager.getInstance().getValue(
                KeyTools.createKey(GimbalKey.KeyGimbalAttitude, currentCameraIndex)
            )
            runOnUiThread {
                gimbalText.text = if (att == null) "云台 --" else "云台 P%+.1f°".format(att.pitch)
            }
        } catch (_: Exception) {
        }
    }

    private fun pollYawRate() {
        if (::preflightController.isInitialized && preflightController.isChecking) return

        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(FlightControllerKey.KeyAircraftAttitude),
                object : CommonCallbacks.CompletionCallbackWithParam<Attitude> {
                    override fun onSuccess(value: Attitude?) {
                        value ?: return
                        val nowMs = System.currentTimeMillis()
                        val yawNow = value.yaw
                        if (!lastYawDeg.isNaN() && lastYawTimeMs > 0) {
                            val dtSec = (nowMs - lastYawTimeMs) / 1000.0
                            if (dtSec > 0.05) {
                                var delta = yawNow - lastYawDeg
                                if (delta > 180.0) delta -= 360.0
                                if (delta < -180.0) delta += 360.0
                                runOnUiThread {
                                    yawRateText.text = "%+.1f".format(delta / dtSec)
                                }
                            }
                        }
                        lastYawDeg = yawNow
                        lastYawTimeMs = nowMs
                    }

                    override fun onFailure(error: IDJIError) = Unit
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun pollRemainingFlightTime() {
        val requestedAt=SystemClock.elapsedRealtime()
        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(FlightControllerKey.KeyLowBatteryRTHInfo),
                object : CommonCallbacks.CompletionCallbackWithParam<LowBatteryRTHInfo> {
                    override fun onSuccess(value: LowBatteryRTHInfo?) {
                        runOnUiThread { sampleReturnBattery(value,requestedAt) }
                        value ?: return
                        val sec = value.remainingFlightTime
                        runOnUiThread {
                            remainingTimeText.text =
                                if (sec > 0) "%d:%02d".format(sec / 60, sec % 60) else "--:--"
                        }
                    }

                    override fun onFailure(error: IDJIError) { runOnUiThread { sampleReturnBattery(null,requestedAt) } }
                }
            )
        } catch (_: Exception) {
            sampleReturnBattery(null,requestedAt)
        }
    }

    /**
     * 媒体传输瞬态提示：拉取 SD 卡 / 上传照片 / 上传视频期间显示，
     * 每来一条新消息就重置计时，最后一条消息之后 3 秒自动消失。
     */
    private fun showTransientStatus(message: String) {
        if (message.isBlank()) return
        runOnUiThread {
            if (!::transientStatusLayout.isInitialized) return@runOnUiThread
            transientStatusText.text = message
            transientStatusLayout.visibility = View.VISIBLE
            transientStatusHideRunnable?.let { pollHandler.removeCallbacks(it) }
            val hide = Runnable {
                if (::transientStatusLayout.isInitialized) {
                    transientStatusLayout.visibility = View.GONE
                }
                transientStatusHideRunnable = null
            }
            transientStatusHideRunnable = hide
            pollHandler.postDelayed(hide, TRANSIENT_STATUS_DURATION_MS)
        }
    }

    private fun setupControllerCallbacks() {
        landingController.onPreparationStarted = {
            val sessionId = landingController.dockSession.activeId()
            runOnUiThread {
                if (sessionId != null && landingController.dockSession.activeId() == sessionId) {
                    landingController.noteExternalEvent("CAMERA_PREP", "UI线程开始初始化/清跟踪/注册帧监听", true)
                    ensureVisionSystemReady()
                    visionController?.resetTracking()
                    testCameraController?.startVideoStream()
                } else {
                    landingController.noteExternalEvent("CAMERA_PREP_IGNORED", "排队回调session=${sessionId}已过期", true)
                }
            }
        }
        landingController.onDockTypeLocked = { type ->
            runOnUiThread {
                if (landingController.getTaskState() == TaskState.LANDING &&
                    landingController.dockSession.lockedType() == type) {
                    btnAutoLanding?.text = if (type == LandingDockType.NEW_DUAL) "新版机巢\n中止降落" else "旧版机巢\n中止降落"
                    taskStatusText.text = "视觉降落：已锁定${type.label}"
                }
            }
        }
        landingController.onLandingSucceed = {
            runOnUiThread {
                taskStatusText.text = "降落完成"
                taskStatusText.setTextColor(0xFF5DE4AE.toInt())
                landingStatusText.visibility = View.VISIBLE
                landingStatusText.text = "降落完成"
                landingStatusText.setTextColor(0xFF5DE4AE.toInt())
            }
            DroneControlService.sendFrame(DroneCommProtocol.encodeSimple(DroneCommProtocol.CMD_ACK_LAND_COMPLETE))
        }
        // 降落实时指标：间隙/径向误差/航向/对齐/油门/帧率/阻挡项，常显在状态栏
        landingController.onLandingTelemetry = { t -> runOnUiThread { renderLandingTelemetry(t) } }
        // 中止原因常驻显示（不再只靠几秒的 Toast）
        landingController.onMissionStopped = { reason ->
            runOnUiThread {
                landingStatusText.visibility = View.VISIBLE
                landingStatusText.setTextColor(0xFFFF949D.toInt())
                landingStatusText.text = "降落已中止：$reason"
            }
        }
        landingController.onTaskStateChanged = { state ->
            runOnUiThread {
                functionMenu.setLandingActive(state != TaskState.INACTIVE)
                when (state) {
                    TaskState.INACTIVE -> {
                        taskStatusText.text = "视觉降落已结束"
                        btnAutoLanding?.text = "视觉降落"
                        btnAutoLanding?.setDashboardColor(0xFFD32F2F.toInt())
                        btnAutoLanding?.isEnabled = true
                        btnTakeoff?.isEnabled = true
                    }

                    TaskState.LANDING_PREP -> {
                        taskStatusText.text = "正在准备视觉降落"
                        taskStatusText.setTextColor(0xFFD5E3F4.toInt())
                        previousLandingState = TaskState.LANDING_PREP
                        btnAutoLanding?.text = "准备中..."
                        btnAutoLanding?.setDashboardColor(0xFFFF9800.toInt())
                        btnAutoLanding?.isEnabled = false
                        btnTakeoff?.isEnabled = false
                    }

                    TaskState.LANDING -> {
                        btnAutoLanding?.text = "识别机巢\n点击中止"
                        btnAutoLanding?.setDashboardColor(0xFF4CAF50.toInt())
                        btnAutoLanding?.isEnabled = true
                        btnTakeoff?.isEnabled = false
                        clearErrorOnUI()
                        taskStatusText.text = "视觉降落：正在识别机巢"
                        previousLandingState = TaskState.LANDING
                    }
                }
            }
            if (state == TaskState.INACTIVE && previousLandingState != TaskState.INACTIVE) {
                previousLandingState = TaskState.INACTIVE
                // 退出或中止后关闭视觉流；仅确认落地才发送完成通知。
                DroneControlService.onStopCameraStream?.invoke()
            }
        }

        landingController.onError = { msg ->
            runOnUiThread { showErrorOnUI(msg) }
        }
        landingController.onMessage = { msg ->
            runOnUiThread {
                taskStatusText.text = msg
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }

        preflightController.onCheckStarted = {
            runOnUiThread {
                if (!preflightController.isChecking) return@runOnUiThread
                ensureVisionSystemReady()
                visionController?.resetTracking()
                testCameraController?.startVideoStream()
                btnTakeoff?.isEnabled = false
                btnTakeoff?.text = "正在检查..."
                Toast.makeText(this, "正在进行起飞前安全检查...", Toast.LENGTH_SHORT).show()
                clearErrorOnUI()
                taskStatusText.text = "正在进行起飞前检查"
            }
        }

        preflightController.onCheckPassed = {
            runOnUiThread {
                btnTakeoff?.isEnabled = true
                btnTakeoff?.text = "检查通过"
                taskStatusText.text = "检查完毕，可以起飞"
                taskStatusText.setTextColor(0xFF5DE4AE.toInt())
                Toast.makeText(this, "安全检查通过", Toast.LENGTH_LONG).show()
            }
            // ★ 自检结束后关闭视频流
            DroneControlService.onStopCameraStream?.invoke()
            runCatching {
                val frame = DroneCommProtocol.encodeSimple(
                    DroneCommProtocol.CMD_ACK_CHECK_PASSED
                )
                DroneControlService.sendFrame(frame)
            }
        }

        preflightController.onCheckFailed = { reason ->
            runOnUiThread {
                btnTakeoff?.isEnabled = true
                btnTakeoff?.text = "重新检查"
                showErrorOnUI(reason)
            }
            // ★ 自检结束后关闭视频流
            DroneControlService.onStopCameraStream?.invoke()
            runCatching {
                val reasonCode: Byte = when {
                    reason.contains("夹爪", ignoreCase = true) ||
                        reason.contains("grip", ignoreCase = true) ||
                        reason.contains("遮挡", ignoreCase = true) ->
                        DroneCommProtocol.CHECK_FAIL_REASON_GRIP_NOT_DETECTED

                    reason.contains("cv", ignoreCase = true) ||
                        reason.contains("vision", ignoreCase = true) ||
                        reason.contains("视觉", ignoreCase = true) ->
                        DroneCommProtocol.CHECK_FAIL_REASON_CV_ERROR

                    reason.contains("云台", ignoreCase = true) ||
                        reason.contains("gimbal", ignoreCase = true) ->
                        DroneCommProtocol.CHECK_FAIL_REASON_GIMBAL_ERROR

                    else -> DroneCommProtocol.CHECK_FAIL_REASON_UNKNOWN
                }
                val frame = DroneCommProtocol.encodePayload(
                    DroneCommProtocol.CMD_ACK_CHECK_FAILED,
                    byteArrayOf(reasonCode)
                )
                DroneControlService.sendFrame(frame)
            }
        }
    }

    private fun ensureVisionSystemReady() {
        if (testCameraController != null) return

        try {
            testCameraController = CameraController(currentCameraIndex)
            testCameraController?.streamDiagnostic = { event -> landingController.noteExternalEvent("CAMERA_STREAM", event, true) }
            visionController = VisionController(landingController.dockSession)

            visionController?.onTargetLocked = { result ->
                currentTargetId = result.targetId
                landingController.updateVisionData(result)
            }
            visionController?.onTargetLost = {
                currentTargetId = -1
                landingController.invalidateVisionData()
            }
            visionController?.onDiagnostics = { value -> landingController.updateVisionDiagnostics(value) }

            testCameraController?.frameCallback = frame@{ data, offset, length, width, height ->
                val capturedAt = SystemClock.elapsedRealtime()
                landingController.noteFrameEvent(LandingFrameEvent.CALLBACK, capturedAt, width, height,
                    droppedTotal = visionFrames.droppedFrames)
                val landingId = landingController.dockSession.activeId().takeIf { landingController.canProcessVision() }
                val checkId = preflightController.activeCheckId()
                if (landingId == null && checkId == null) {
                    landingController.noteFrameEvent(LandingFrameEvent.NOT_READY, capturedAt,
                        detail = "phaseNotReady canProcess=${landingController.canProcessVision()}")
                    return@frame
                }
                val pixels = width.toLong() * height
                if (width <= 0 || height <= 0 || offset < 0 || pixels > Int.MAX_VALUE ||
                    pixels > length || offset.toLong() + pixels > data.size) {
                    landingController.noteFrameEvent(LandingFrameEvent.INVALID_Y, capturedAt,
                        detail = "offset=$offset length=$length buffer=${data.size} dimensions=${width}x$height")
                    return@frame
                }
                if (landingId != null) landingController.noteVisionInput(landingId, capturedAt, width, height)
                // SDK 缓冲区可能被复用，只复制 Y 平面；最多保留一张待处理帧。
                visionFrames.submit(VisionFrame(data.copyOfRange(offset, offset + pixels.toInt()),
                    width, height, capturedAt, landingId, checkId))
                if (landingId != null) landingController.noteFrameEvent(LandingFrameEvent.SUBMITTED,
                    capturedAt = capturedAt, droppedTotal = visionFrames.droppedFrames)
            }
            Log.i(TAG, "视觉流分发初始化完成")
        } catch (e: Throwable) {
            Log.e(TAG, "视觉模块初始化失败", e)
            runOnUiThread {
                Toast.makeText(this, "视觉模块初始化失败，请检查 Logcat", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onLandingClicked() {
        if (!::landingController.isInitialized) {
            Toast.makeText(this, "控制器未就绪，请重新连接飞机后重启 APP", Toast.LENGTH_SHORT).show()
            return
        }

        if (landingController.getTaskState() == TaskState.INACTIVE) {
            landingController.startVisionLanding()
        } else {
            landingController.stopMission("用户手动中止")
            runCatching { testCameraController?.stopVideoStream() }
        }
    }

    private fun onTakeoffClicked() {
        if (!::landingController.isInitialized || !::preflightController.isInitialized) {
            Toast.makeText(this, "控制器未就绪，请重新连接飞机后重启 APP", Toast.LENGTH_SHORT).show()
            return
        }
        if (landingController.isControlBusy()) {
            Toast.makeText(this, "降落或控制权清理进行中，无法进行预检", Toast.LENGTH_SHORT).show()
            return
        }
        if (!preflightController.startCheck()) {
            Toast.makeText(this, "相机/云台任务尚未结束，请稍后重试预检", Toast.LENGTH_SHORT).show()
        }
    }

    private fun processVisionFrame(frame: VisionFrame) {
        val startedAt = SystemClock.elapsedRealtime()
        if (frame.landingId != null) landingController.noteFrameEvent(LandingFrameEvent.WORKER_START,
            startedAt, capturedAt = frame.capturedAt, droppedTotal = visionFrames.droppedFrames)
        val landing = frame.landingId != null && landingController.canProcessVision() &&
            landingController.dockSession.activeId() == frame.landingId
        val checking = frame.checkId != null && preflightController.activeCheckId() == frame.checkId
        if ((!landing && !checking) || SystemClock.elapsedRealtime() - frame.capturedAt > LandingController.VISION_HOLD_MS) {
            if (frame.landingId != null) landingController.noteFrameEvent(
                if (landingController.dockSession.activeId() != frame.landingId) LandingFrameEvent.WRONG_SESSION else LandingFrameEvent.WORKER_SKIPPED,
                capturedAt = frame.capturedAt,
                detail = "frameSession=${frame.landingId} landing=$landing checking=$checking ageMs=${startedAt - frame.capturedAt}")
            return
        }
        currentTargetId = -1
        visionController?.processFrame(frame.bytes, 0, frame.bytes.size, frame.width, frame.height,
            frame.capturedAt, if (landing) frame.landingId else null)
        if (checking) preflightController.processFrame(frame.bytes, 0, frame.width, frame.height,
            currentTargetId != -1, frame.checkId!!, frame.capturedAt)
        if (landing) landingController.noteFrameEvent(LandingFrameEvent.WORKER_DONE,
            capturedAt = frame.capturedAt, droppedTotal = visionFrames.droppedFrames,
            detail = "workerMs=${SystemClock.elapsedRealtime() - startedAt}")
    }

    private fun initUIWidgets() {
        fpvWidget = findViewById(R.id.fpvWidget)
        shootPhotoWidget = findViewById(R.id.shootPhotoWidget)
        recordVideoWidget = findViewById(R.id.recordVideoWidget)
        focalZoomWidget = findViewById(R.id.focalZoomWidget)
        photoVideoSwitchWidget = findViewById(R.id.photoVideoSwitchWidget)

        btnLensWide = findViewById(R.id.btnLensWide)
        btnLensZoom = findViewById(R.id.btnLensZoom)
        btnLensThermal = findViewById(R.id.btnLensThermal)
        btnLiveStreamPanel = findViewById(R.id.btnLiveStreamPanel)
        btnLiveStreamAction = findViewById(R.id.btnLiveStreamAction)

        xSpeedText = findViewById(R.id.xSpeedText)
        ySpeedText = findViewById(R.id.ySpeedText)
        zSpeedText = findViewById(R.id.zSpeedText)
        yawRateText = findViewById(R.id.yawRateText)
        remainingTimeText = findViewById(R.id.remainingTimeText)
        taskStatusText = findViewById(R.id.taskStatusText)
        missionStatusText = findViewById(R.id.missionStatusText)
        landingStatusText = findViewById(R.id.landingStatusText)
        gimbalText = findViewById(R.id.gimbalText)
        motorTemperatureText = findViewById(R.id.motorTemperatureText)
        transientStatusLayout = findViewById(R.id.transientStatusLayout)
        transientStatusText = findViewById(R.id.transientStatusText)
        liveStreamLayout = findViewById(R.id.liveStreamLayout)
        liveStreamAddressText = findViewById(R.id.liveStreamAddressText)
        liveStreamStatusText = findViewById(R.id.liveStreamStatusText)
        liveStreamAddressInput = findViewById(R.id.liveStreamAddressInput)
        btnLiveStreamSave = findViewById(R.id.btnLiveStreamSave)

        btnAutoLanding = findViewById(R.id.btnAutoLanding)
        btnTakeoff = findViewById(R.id.btnTakeoff)

        btnMissionPause = findViewById(R.id.btnMissionPause)
        btnMissionResume = findViewById(R.id.btnMissionResume)
        btnMissionReturn = findViewById(R.id.btnMissionReturn)

        btnModeMapping = findViewById(R.id.btnModeMapping)
        btnModeCollect = findViewById(R.id.btnModeCollect)
        btnModeCruise = findViewById(R.id.btnModeCruise)
        btnModeSettings = findViewById(R.id.btnModeSettings)

        // ═══════════════════════════════════════════════════════
        // ★ 速度控制面板按钮绑定
        // ═══════════════════════════════════════════════════════
        btnVelStartStop = findViewById(R.id.btnVelStartStop)
        btnVelZero      = findViewById(R.id.btnVelZero)
        btnVelYawMinus  = findViewById(R.id.btnVelYawMinus)
        btnVelYawPlus   = findViewById(R.id.btnVelYawPlus)
        btnVelXMinus    = findViewById(R.id.btnVelXMinus)
        btnVelXPlus     = findViewById(R.id.btnVelXPlus)
        btnVelYMinus    = findViewById(R.id.btnVelYMinus)
        btnVelYPlus     = findViewById(R.id.btnVelYPlus)
        btnVelZMinus    = findViewById(R.id.btnVelZMinus)
        btnVelZPlus     = findViewById(R.id.btnVelZPlus)
        txtVelStatus    = findViewById(R.id.txtVelStatus)
    }

    // ═══════════════════════════════════════════════════════
    // ★ 速度控制面板
    // ═══════════════════════════════════════════════════════
    private fun setupVelocityPanel() {
        velocityPanel = VelocityControlPanel()

        // Toast 回调
        velocityPanel.toastCallback = { msg ->
            OperationLogger.state("手动速度", msg)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        // 面板状态变更 → 更新按钮外观
        velocityPanel.onPanelStateChanged = { _ ->
            runOnUiThread {
                // SDK 回调可能晚于自动停止，按当前实际状态绘制，避免旧 ACTIVE 恢复已结束的面板。
                val state = velocityPanel.getState()
                OperationLogger.state("手动速度", if (state == VelocityControlPanel.PanelState.ACTIVE) "速度控制已启动" else "速度控制已停止")
                operationWorkspace.setVelocityActive(state == VelocityControlPanel.PanelState.ACTIVE)
                functionMenu.setVelocityActive(state == VelocityControlPanel.PanelState.ACTIVE)
                if (state == VelocityControlPanel.PanelState.ACTIVE) functionMenu.close()
                when (state) {
                    VelocityControlPanel.PanelState.IDLE -> {
                        btnVelStartStop.text = "启动速度控制"
                        btnVelStartStop.setDashboardColor(
                            if (velocityPanel.isInNMode()) 0xFF4CAF50.toInt()
                            else 0xFF555555.toInt()
                        )
                        btnVelStartStop.isEnabled = velocityPanel.isInNMode()
                        btnVelZero.isEnabled = false
                        btnVelZero.setDashboardColor(0xFF555555.toInt())
                        setVelButtonsEnabled(false)
                        txtVelStatus.text = if (velocityPanel.isInNMode()) "N挡就绪" else "等待N挡..."
                        txtVelStatus.setTextColor(
                            if (velocityPanel.isInNMode()) 0xFF888888.toInt()
                            else 0xFFFF9800.toInt()
                        )
                    }
                    VelocityControlPanel.PanelState.ACTIVE -> {
                        btnVelStartStop.text = "关闭速度控制"
                        btnVelStartStop.setDashboardColor(0xFFD32F2F.toInt())
                        btnVelStartStop.isEnabled = true
                        btnVelZero.isEnabled = true
                        btnVelZero.setDashboardColor(0xFFFF9800.toInt())
                        setVelButtonsEnabled(true)
                        txtVelStatus.text = "● 控制中"
                        txtVelStatus.setTextColor(0xFF4CAF50.toInt())
                    }
                }
            }
        }

        velocityPanel.onVelocityChanged = { _, _, _ ->
            runOnUiThread {
                val target = velocityPanel.getTargetVelocity()
                operationWorkspace.updateVelocityTargets(target.x, target.y, target.z, target.yaw)
            }
        }

        // N 挡可用性变更 → 更新启动按钮及状态文字
        velocityPanel.onNModeAvailabilityChanged = { available ->
            runOnUiThread {
                if (velocityPanel.getState() == VelocityControlPanel.PanelState.IDLE) {
                    velocityPanel.updateStartButtonState(btnVelStartStop)
                    val modeName = velocityPanel.getCurrentFlightModeName()
                    txtVelStatus.text = if (available) "N挡就绪"
                        else "等待N挡... [$modeName]"
                    txtVelStatus.setTextColor(
                        if (available) 0xFF888888.toInt() else 0xFFFF9800.toInt()
                    )
                }
            }
        }

        // ★ 回调全部设置完毕后，再注册监听（触发初始飞行模式查询）
        velocityPanel.registerFlightModeListener()

        // ── 按钮点击事件绑定 ──────────────────────────────────────

        btnVelStartStop.setLoggedClickListener {
            if (operationWorkspace.velocityControlsOnMain) velocityPanel.requestStop()
            else velocityPanel.toggleStartStop()
            velocityPanel.updateStartButtonState(btnVelStartStop)
        }

        btnVelZero.setLoggedClickListener {
            if (velocityPanel.getState() == VelocityControlPanel.PanelState.ACTIVE) {
                velocityPanel.zeroVelocity()
                Toast.makeText(this, "速度已归零 → 悬停", Toast.LENGTH_SHORT).show()
            }
        }

        // Yaw 偏航 +/-
        btnVelYawPlus.setLoggedClickListener  { velocityPanel.adjustYaw(+1f) }
        btnVelYawMinus.setLoggedClickListener { velocityPanel.adjustYaw(-1f) }

        // X 轴速度 +/-
        btnVelXPlus.setLoggedClickListener  { velocityPanel.adjustVelocity('X', +1f) }
        btnVelXMinus.setLoggedClickListener { velocityPanel.adjustVelocity('X', -1f) }

        // Y 轴速度 +/-
        btnVelYPlus.setLoggedClickListener  { velocityPanel.adjustVelocity('Y', +1f) }
        btnVelYMinus.setLoggedClickListener { velocityPanel.adjustVelocity('Y', -1f) }

        // Z 轴速度 +/-
        btnVelZPlus.setLoggedClickListener  { velocityPanel.adjustVelocity('Z', +1f) }
        btnVelZMinus.setLoggedClickListener { velocityPanel.adjustVelocity('Z', -1f) }

        // 初始状态：所有速度按钮禁用
        setVelButtonsEnabled(false)
        btnVelZero.isEnabled = false
        btnVelZero.setDashboardColor(0xFF555555.toInt())
        velocityPanel.updateStartButtonState(btnVelStartStop)

        Log.i(TAG, "✅ 速度控制面板初始化完成")
    }

    private fun Button.setDashboardColor(color: Int) {
        backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun setVelButtonsEnabled(enabled: Boolean) {
        listOf(btnVelYawPlus, btnVelYawMinus,
               btnVelXPlus, btnVelXMinus,
               btnVelYPlus, btnVelYMinus,
               btnVelZPlus, btnVelZMinus).forEach { btn ->
            btn.isEnabled = enabled
            if (!enabled) btn.setDashboardColor(0xFF555555.toInt())
        }
        if (enabled) {
            btnVelYawPlus.setDashboardColor(0xFF9C27B0.toInt())
            btnVelYawMinus.setDashboardColor(0xFF9C27B0.toInt())
            btnVelXPlus.setDashboardColor(0xFF1976D2.toInt())
            btnVelXMinus.setDashboardColor(0xFF1976D2.toInt())
            btnVelYPlus.setDashboardColor(0xFF388E3C.toInt())
            btnVelYMinus.setDashboardColor(0xFF388E3C.toInt())
            btnVelZPlus.setDashboardColor(0xFFF57C00.toInt())
            btnVelZMinus.setDashboardColor(0xFFF57C00.toInt())
        }
    }

    private fun showErrorOnUI(msg: String) {
        OperationLogger.error("界面提示", msg)
        taskStatusText.text = msg
        taskStatusText.setTextColor(0xFFFF727C.toInt())
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun clearErrorOnUI() {
        taskStatusText.setTextColor(0xFFD5E3F4.toInt())
        taskStatusText.text = "等待操作"
    }

    private fun renderMotorTemperature(status: MotorTemperaturePolicy.Status) {
        motorTemperatureText.text = status.label
        motorTemperatureText.setTextColor(when (status) {
            MotorTemperaturePolicy.Status.NORMAL -> 0xFF5DE4AE.toInt()
            MotorTemperaturePolicy.Status.HIGH -> 0xFFFF727C.toInt()
            MotorTemperaturePolicy.Status.UNKNOWN -> 0xFFDAB979.toInt()
            MotorTemperaturePolicy.Status.DISCONNECTED -> 0xFF93A4B8.toInt()
        })
    }

    private fun reattachStatusWidgets() {
        Log.d(TAG_SDK, "重新挂载顶栏 Widget...")
        listOf(
            R.id.systemStatusWidget,
            R.id.flightModeWidget,
            R.id.gpsSignalWidget,
            R.id.rcSignalWidget,
            R.id.videoSignalWidget,
            R.id.batteryWidget
        ).forEach { id ->
            findViewById<View>(id)?.let { reattachView(it) }
        }
        Log.d(TAG_SDK, "完成")
    }

    private fun reattachView(view: View) {
        val parent = view.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(view)
        val lp = view.layoutParams
        parent.removeView(view)
        parent.addView(view, index, lp)
    }

    private fun setupLensButtons() {
        btnLensWide.setLoggedClickListener { switchLens(CameraVideoStreamSourceType.WIDE_CAMERA) }
        btnLensZoom.setLoggedClickListener { switchLens(CameraVideoStreamSourceType.ZOOM_CAMERA) }
        btnLensThermal.setLoggedClickListener { switchLens(CameraVideoStreamSourceType.INFRARED_CAMERA) }
    }

    // ═══════════════════════════════════════════════════════
    // ★ 任务控制：暂停 / 继续 / 返航
    // ═══════════════════════════════════════════════════════
    // Polls actual aircraft battery, never the remote controller's battery or a
    // default zero. SDK landing reserve is separate from the indoor path model.
    private fun sampleReturnBattery(value: LowBatteryRTHInfo?, requestedAt: Long) {
        val issueAt=SystemClock.elapsedRealtime()
        if (!rthUiActive || issueAt<requestedAt || issueAt-requestedAt>1500L ||
            requestedAt<rthSampleRequestAt) return
        rthSampleRequestAt=requestedAt
        val landing=value?.batteryPercentNeededToLand
        val protection=when(value?.lowBatteryRTHStatus?.name) {
            "IDLE" -> ReturnBudgetState.Protection.IDLE
            "COUNTING_DOWN", "EXECUTED", "CANCELLED" -> ReturnBudgetState.Protection.ACTIVE
            else -> ReturnBudgetState.Protection.UNKNOWN
        }
        fun record(pct: Int?) {
            runOnUiThread {
                val now=SystemClock.elapsedRealtime()
                if (!rthUiActive || requestedAt!=rthSampleRequestAt || now-requestedAt>1500L) return@runOnUiThread
                val connected=runCatching { KeyManager.getInstance().getValue(KeyTools.createKey(ProductKey.KeyConnection))==true }.getOrDefault(false)
                missionCtrl.returnBudget.observeBattery(now,pct,landing,protection,connected)
            }
        }
        try {
            KeyManager.getInstance().getValue(
                KeyTools.createKey(BatteryKey.KeyChargeRemainingInPercent),
                object : CommonCallbacks.CompletionCallbackWithParam<Int> {
                    override fun onSuccess(value: Int?) { record(value) }
                    override fun onFailure(error: IDJIError) { record(null) }
                })
        } catch (_: Exception) { record(null) }
    }

    private fun returnBudgetMessage(d: ReturnBudgetState.Decision): String {
        val details=mutableListOf<String>()
        d.route?.let { r ->
            details.add(String.format(Locale.CHINA,"执行航线总长 %.1f m · 航线进度 %.1f m · 未飞 %.1f m",r.totalMm/1000.0,r.progressMm/1000.0,r.remainingMm/1000.0))
            if (r.qualified) details.add(String.format(Locale.CHINA,"预计逆航线返程 %.1f m",r.returnMm/1000.0))
        }
        if (d.startPct!=null) details.add("任务起始电量 ${d.startPct}%")
        if (d.currentPct!=null) details.add("当前电量 ${d.currentPct}%")
        if (d.neededPct!=null) {
            details.add(String.format(Locale.CHINA,"预计所需含预留 %.0f%%",d.neededPct))
        }
        return details.joinToString("\n")
    }

    private fun handleReturnBudgetClick() {
        if (!rthUiActive || !missionCtrl.canReturn) return
        if (rthDialog?.isShowing==true) return
        val now=SystemClock.elapsedRealtime()
        if (rthRequestAt>0L && now-rthRequestAt<5000L) {
            Toast.makeText(this,"返航请求已发起，等待机载状态确认",Toast.LENGTH_SHORT).show()
            return
        }
        val budget=missionCtrl.returnBudget
        val decision=budget.estimate(now)
        val guard=budget.guard()
        fun issue(automatic: Boolean) {
            val latest=budget.estimate(SystemClock.elapsedRealtime())
            val connection=runCatching { KeyManager.getInstance().getValue(KeyTools.createKey(ProductKey.KeyConnection)) }.getOrNull()
            if (connection==false || (automatic && connection!=true) || !rthUiActive || !missionCtrl.canReturn || missionCtrl.state!=guard.mission ||
                !budget.sameGuard(guard) || latest.kind==ReturnBudgetState.Kind.PROTECTED ||
                (automatic && latest.kind!=ReturnBudgetState.Kind.SUFFICIENT) ||
                (!automatic && decision.kind!=ReturnBudgetState.Kind.UNKNOWN && latest.kind==ReturnBudgetState.Kind.UNKNOWN)) {
                Toast.makeText(this,"任务、电量或数据已变化，请重新点击返航核查",Toast.LENGTH_LONG).show()
                return
            }
            val t=SystemClock.elapsedRealtime()
            if (rthRequestAt>0L && t-rthRequestAt<5000L) return
            rthRequestAt=t
            OperationLogger.operation("确认返航（电量估算：${latest.kind}）")
            // The original method and both existing controller gates remain the
            // only route to this operator-requested action.
            missionCtrl.goReturn()
            if (automatic) showRthDialog(latest.kind, returnDialog(latest, false).create())
            else showTransientStatus("已发起返航请求，等待机载状态确认")
        }

        when (decision.kind) {
            ReturnBudgetState.Kind.SUFFICIENT -> issue(true)
            ReturnBudgetState.Kind.PROTECTED -> showRthDialog(decision.kind, returnDialog(decision, false).create())
            ReturnBudgetState.Kind.INSUFFICIENT, ReturnBudgetState.Kind.UNKNOWN -> {
                val dialog = returnDialog(decision, false)
                    .setPositiveButton("继续返航") { _, _ -> issue(false) }
                    .setNegativeButton("不返航") { _, _ -> OperationLogger.operation("取消返航") }
                showRthDialog(decision.kind, dialog.create())
            }
        }
    }

    // 仅共享显示内容。正式返航回调只在 handleReturnBudgetClick 内绑定。
    private fun returnDialog(d: ReturnBudgetState.Decision, preview: Boolean): AlertDialog.Builder {
        val title = when (d.kind) {
            ReturnBudgetState.Kind.SUFFICIENT -> "预计电量充足"
            ReturnBudgetState.Kind.INSUFFICIENT -> "预计电量不足以返航"
            ReturnBudgetState.Kind.UNKNOWN -> "无法可靠估算电量"
            ReturnBudgetState.Kind.PROTECTED -> "飞控低电量保护提示"
        }
        val details = returnBudgetMessage(d)
        val message = when (d.kind) {
            ReturnBudgetState.Kind.SUFFICIENT -> if (preview) details else "$details\n已发起原返航请求，等待机载状态确认。"
            ReturnBudgetState.Kind.PROTECTED -> "飞控已报告低电量保护，请按飞控提示处理。此弹窗不会覆盖飞控保护。\n$details"
            else -> "$details\n是否使用原返航功能？"
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (preview) "【模拟】$title" else title)
            .setMessage(if (preview) "演示数据，所有按钮均不发送飞行指令。\n$message" else message)
        return if (d.kind == ReturnBudgetState.Kind.UNKNOWN || d.kind == ReturnBudgetState.Kind.INSUFFICIENT)
            builder.setPositiveButton("继续返航", null).setNegativeButton("不返航", null)
        else builder.setPositiveButton("知道了", null)
    }

    private fun canPreviewReturn(): Boolean = rthUiActive && rthDialog == null && runCatching {
        val km = KeyManager.getInstance()
        km.getValue(KeyTools.createKey(FlightControllerKey.KeyConnection)) == true &&
            ReturnPreview.allowed(km.getValue(KeyTools.createKey(FlightControllerKey.KeyIsFlying)),
                km.getValue(KeyTools.createKey(FlightControllerKey.KeyAreMotorsOn)))
    }.getOrDefault(false)

    private fun showReturnPreview(preview: ReturnPreview) {
        if (!canPreviewReturn()) {
            Log.w(TAG, "忽略返航模拟：请确认飞控连接、飞机已落地、电机停转且没有正式返航弹窗")
            return
        }
        previewDialog?.dismiss()
        val sample = preview.decision()
        val dialog = if (sample != null) returnDialog(sample, true).create()
            else AlertDialog.Builder(this)
                .setTitle("【模拟】任务：返航中 · 航点 3/10")
                .setMessage("仅演示返航状态，未发送飞行指令。")
                .setPositiveButton("知道了", null).create()
        previewDialog = dialog
        dialog.setOnDismissListener {
            if (previewDialog === dialog) {
                previewDialog = null
                if (rthDialog == null) {
                    rthAudio?.release()
                    rthAudio = null
                }
            }
        }
        dialog.show()
        playReturnAudio(sample?.kind)
    }

    private fun showRthDialog(kind: ReturnBudgetState.Kind, dialog: AlertDialog) {
        rthDialog=dialog
        dialog.setOnDismissListener { if (rthDialog===dialog) rthDialog=null }
        dialog.show()
        playReturnAudio(kind)
    }

    private fun playReturnAudio(kind: ReturnBudgetState.Kind?) {
        val sound = when (kind) {
            null -> R.raw.rth_preview_returning
            ReturnBudgetState.Kind.SUFFICIENT -> R.raw.rth_sufficient
            ReturnBudgetState.Kind.INSUFFICIENT -> R.raw.rth_insufficient
            ReturnBudgetState.Kind.UNKNOWN -> R.raw.rth_unknown
            ReturnBudgetState.Kind.PROTECTED -> R.raw.rth_protected
        }
        // 机载确认可能立即关闭弹窗，允许本次播报播放完毕。
        rthAudio?.release()
        rthAudio = null
        try {
            val player = MediaPlayer.create(this, sound) ?: return
            rthAudio = player
            player.setOnCompletionListener {
                if (rthAudio === it) {
                    rthAudio = null
                    it.release()
                }
            }
            player.start()
        } catch (e: RuntimeException) {
            rthAudio?.release()
            rthAudio = null
            Log.w(TAG, "无法播放返航电量提示", e)
        }
    }

    private fun setupMissionButtons() {
        missionCtrl.onStateChanged = { state, index, total ->
            runOnUiThread {
                renderMissionState()
                if (!missionCtrl.canReturn) rthDialog?.dismiss()
                if (state==DroneCommProtocol.MissionState.RETURN && rthRequestAt>0L) {
                    rthRequestAt=0L
                    rthDialog?.dismiss()
                    showTransientStatus("已收到机载返航状态，正在返航")
                }
            }
        }
        missionCtrl.onLogMessage = { msg ->
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }

        btnMissionPause.setLoggedClickListener {
            missionCtrl.pause()
        }

        btnMissionResume.setLoggedClickListener {
            missionCtrl.resume()
        }

        btnMissionReturn.setLoggedClickListener { handleReturnBudgetClick() }

        // 初始状态未知：三个按钮全部可用，等机载首帧状态上报后再按状态置灰
        renderMissionState()
    }

    /**
     * 根据机载状态机上报刷新按钮可用性。
     *
     * 语义与 indooruav_core 状态机保持一致：
     *   Cruise   → 可暂停；继续/返航置灰
     *   Paused   → 可继续、可返航；暂停置灰
     *   Return   → 三个都置灰（返航是终止流程）
     *   Land 等  → 三个都置灰
     */
    private fun renderMissionState() {
        btnMissionPause.isEnabled = missionCtrl.canPause
        functionMenu.setMissionCanPause(missionCtrl.canPause)
        missionStatusText.text = "任务：${missionCtrl.stateName}" +
            if (missionCtrl.wpTotal > 0) " · 航点 ${missionCtrl.wpIndex}/${missionCtrl.wpTotal}" else ""
        btnMissionResume.isEnabled = missionCtrl.canResume
        btnMissionReturn.isEnabled = missionCtrl.canReturn
        Log.d(
            TAG,
            "mission state=${missionCtrl.stateName} wp=${missionCtrl.wpIndex}/${missionCtrl.wpTotal}"
        )
    }

    /**
     * 降落实时指标常显在底部状态栏第三行。
     *
     * 目的：现场不用连电脑看日志，就能判断"卡住"到底是
     * 没对中（对齐=否）、丢帧（fps 很低）、还是到交接高度等稳定。
     */
    private fun renderLandingTelemetry(t: LandingController.LandingTelemetry) {
        val clearance = if (t.clearanceM.isFinite()) "%.2f m".format(t.clearanceM) else "--"
        val radial = if (t.radialCm.isFinite()) "%.1f cm".format(t.radialCm) else "--"
        val yaw = if (t.yawDeg.isFinite()) "%.1f°".format(t.yawDeg) else "--"
        landingStatusText.visibility = View.VISIBLE
        landingStatusText.setTextColor(0xFF7FD8C4.toInt())
        landingStatusText.text = buildString {
            // 阻挡原因放最前面：万一被截断，也要先看到"为什么没降"。
            append("降落").append(t.phase).append("｜").append(t.blocking)
            append("｜间隙 ").append(clearance)
            append("｜径向 ").append(radial)
            append("｜yaw ").append(yaw)
            append("｜对齐").append(if (t.aligned) "是" else "否")
            append("｜油门 ").append("%.2f".format(t.throttle))
            append("｜fps ").append("%.1f".format(t.fps))
        }
    }

    private fun setupLiveStreamController() {
        liveStreamController.onStateChanged = { state ->
            val key = Triple(state.isStreaming, state.isBusy, state.isError)
            if (key != lastLoggedStreamState) {
                lastLoggedStreamState = key
                OperationLogger.state("直播", state.streamStatusText)
            }
            runOnUiThread { renderLiveStreamState(state) }
        }
        liveStreamController.updateLiveStreamCameraSource(currentCameraIndex)
        val address = liveStreamController.getConfiguredStreamAddress()
        liveStreamAddressText.text = address
        liveStreamAddressInput.setText(address)
        renderedLiveStreamAddress = address
        liveStreamController.bind()
    }

    private fun registerRecordingStateListener() {
        unregisterRecordingStateListener()
        val key = KeyTools.createKey(CameraKey.KeyIsRecording, currentCameraIndex)
        recordingMonitorKey = key
        lastRecordingState = KeyManager.getInstance().getValue(key)
        Log.i(TAG, "Register recording listener on camera index=$currentCameraIndex initial=$lastRecordingState")
        runCatching {
            KeyManager.getInstance().listen(key, this, true) { oldValue, newValue ->
                val current = newValue ?: oldValue ?: false
                val previous = lastRecordingState
                if (current != previous) OperationLogger.state("相机", if (current) "SDK 报告录像中" else "SDK 报告未录像")
                Log.d(TAG, "Recording state update old=$oldValue new=$newValue previous=$previous current=$current")
                if (previous == true && current == false && ::videoTransferManager.isInitialized) {
                    Log.i(TAG, "Recording transitioned to stopped, enqueue latest video transfer")
                    videoTransferManager.enqueueLatestVideoTransferAfterRecordStop()
                }
                lastRecordingState = current
            }
        }.onFailure {
            Log.w(TAG, "Failed to register recording listener: ${it.message}")
        }
    }

    private fun unregisterRecordingStateListener() {
        val key = recordingMonitorKey ?: return
        Log.i(TAG, "Unregister recording listener")
        runCatching { KeyManager.getInstance().cancelListen(key, this) }
        recordingMonitorKey = null
        lastRecordingState = null
    }

    private fun setupLiveStreamButton() {
        btnLiveStreamPanel.setLoggedClickListener {
            toggleLiveStreamPanel()
        }
        btnLiveStreamSave.setLoggedClickListener {
            val address = liveStreamAddressInput.text?.toString().orEmpty()
            liveStreamController.updateConfiguredStreamAddress(address)
            if (::deviceStatusReportManager.isInitialized) {
                deviceStatusReportManager.reportNow()
            }
            Toast.makeText(this, "推流地址已保存", Toast.LENGTH_SHORT).show()
        }
        btnLiveStreamAction.setLoggedClickListener {
            if (!::liveStreamController.isInitialized) {
                Toast.makeText(this, "直播模块尚未初始化", Toast.LENGTH_SHORT).show()
                return@setLoggedClickListener
            }
            if (liveStreamController.isStreamRequested()) {
                liveStreamController.stopLiveStream()
            } else {
                liveStreamController.updateConfiguredStreamAddress(
                    liveStreamAddressInput.text?.toString().orEmpty()
                )
                if (::deviceStatusReportManager.isInitialized) {
                    deviceStatusReportManager.reportNow()
                }
                liveStreamController.startRtmpLiveStream()
            }
        }
    }

    private fun renderLiveStreamState(state: LiveStreamUiState) {
        liveStreamAddressText.text = if (state.streamAddress.isBlank()) "--" else state.streamAddress
        if (renderedLiveStreamAddress != state.streamAddress) {
            renderedLiveStreamAddress = state.streamAddress
            liveStreamAddressInput.setText(state.streamAddress)
            liveStreamAddressInput.setSelection(liveStreamAddressInput.text?.length ?: 0)
        }
        liveStreamStatusText.text = state.streamStatusText
        liveStreamStatusText.setTextColor(
            when {
                state.isError -> 0xFFD32F2F.toInt()
                state.isStreaming -> 0xFF4CAF50.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        )
        btnLiveStreamAction.isEnabled = state.isRequested || !state.isBusy
        btnLiveStreamSave.isEnabled = !state.isBusy
        btnLiveStreamAction.text = when {
            !state.isRequested && state.isBusy -> "正在停止..."
            state.isStreaming -> "停止 RTMP 推流"
            state.isRequested -> "取消自动推流"
            else -> "开始 RTMP 推流"
        }
        btnLiveStreamAction.backgroundTintList = ColorStateList.valueOf(
            if (state.isRequested) 0xFFC62828.toInt() else 0xFF2E7D32.toInt()
        )
        btnLiveStreamSave.backgroundTintList = ColorStateList.valueOf(0xFF1565C0.toInt())
    }

    private fun toggleLiveStreamPanel() {
        isLiveStreamPanelVisible = !isLiveStreamPanelVisible
        liveStreamLayout.visibility = if (isLiveStreamPanelVisible) View.VISIBLE else View.GONE
        btnLiveStreamPanel.text = if (isLiveStreamPanelVisible) "收起直播设置" else "展开直播设置"
        btnLiveStreamPanel.backgroundTintList = ColorStateList.valueOf(
            if (isLiveStreamPanelVisible) 0xFF1976D2.toInt() else 0xFF455A64.toInt()
        )
    }

    private fun switchLens(target: CameraVideoStreamSourceType) {
        Log.d(TAG, "切换镜头 -> $target")
        KeyManager.getInstance().setValue(
            KeyTools.createKey(CameraKey.KeyCameraVideoStreamSource, currentCameraIndex),
            target,
            object : CommonCallbacks.CompletionCallback {
                override fun onSuccess() {
                    Log.d(TAG, "切换成功 -> $target")
                    OperationLogger.result("镜头", true, "镜头已切换：$target")
                    DroneControlService.updateCurrentLens(streamTypeToCode(target))
                    // 立刻按用户意图刷新 UI（不等 FPV 回调），否则变焦滑条可能一直不出现。
                    runOnUiThread { applyCameraLensUi(currentCameraIndex, lensForStream(target)) }
                    // 800 ms 后再按相机 Key 的真实值对一次，避免 SDK 推迟生效导致状态不一致。
                    pollHandler.postDelayed({ refreshCameraLensUi("switch+800ms") }, 800L)
                    if (::liveStreamController.isInitialized) {
                        liveStreamController.updateLiveStreamCameraSource(currentCameraIndex)
                    }
                }

                override fun onFailure(error: IDJIError) {
                    Log.e(TAG, "切换失败: ${error.description()}")
                    OperationLogger.result("镜头", false, "镜头切换失败：${error.description()}")
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "切换失败: ${error.description()}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }

    private fun updateLensButtonState(lensType: CameraLensType) {
        val active = 0xFF1976D2.toInt()
        val inactive = 0xFF555555.toInt()
        btnLensWide.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (lensType == CameraLensType.CAMERA_LENS_WIDE) active else inactive
        )
        btnLensZoom.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (lensType == CameraLensType.CAMERA_LENS_ZOOM) active else inactive
        )
        btnLensThermal.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (lensType == CameraLensType.CAMERA_LENS_THERMAL) active else inactive
        )
    }

    private fun updateViewVisibility(lensType: CameraLensType) {
        val showZoom =
            lensType == CameraLensType.CAMERA_LENS_ZOOM || lensType == CameraLensType.CAMERA_LENS_THERMAL
        focalZoomWidget.visibility = if (showZoom) View.VISIBLE else View.GONE
    }

    private fun updateAllWidgetSource(pos: ComponentIndexType, lens: CameraLensType) {
        shootPhotoWidget.updateCameraSource(pos, lens)
        recordVideoWidget.updateCameraSource(pos, lens)
        focalZoomWidget.updateCameraSource(pos, lens)
        photoVideoSwitchWidget.updateCameraSource(pos, lens)
    }

    /** 从相机 Key 读出当前真实的镜头选择；比 FPV 回调里的 lens 更权威。 */
    private fun readLensFromKey(): CameraVideoStreamSourceType? = runCatching {
        KeyManager.getInstance().getValue(
            KeyTools.createKey(CameraKey.KeyCameraVideoStreamSource, currentCameraIndex)
        )
    }.getOrNull()

    private fun lensForStream(t: CameraVideoStreamSourceType?): CameraLensType = when (t) {
        CameraVideoStreamSourceType.ZOOM_CAMERA -> CameraLensType.CAMERA_LENS_ZOOM
        CameraVideoStreamSourceType.INFRARED_CAMERA -> CameraLensType.CAMERA_LENS_THERMAL
        else -> CameraLensType.CAMERA_LENS_WIDE
    }

    /** 镜头相关的 UI（变焦滑条可见性、拍摄控件源、镜头按钮高亮）统一从这里刷。 */
    private fun applyCameraLensUi(pos: ComponentIndexType, lens: CameraLensType) {
        updateViewVisibility(lens)
        updateAllWidgetSource(pos, lens)
        updateLensButtonState(lens)
        DroneControlService.updateCurrentLens(lensTypeToCode(lens))
    }

    private fun refreshCameraLensUi(reason: String) {
        val src = readLensFromKey()
        val lens = lensForStream(src)
        Log.i(TAG, "refreshCameraLensUi($reason): src=$src lens=$lens")
        runOnUiThread { applyCameraLensUi(currentCameraIndex, lens) }
    }

    private fun lensTypeToCode(lens: CameraLensType): Byte = when (lens) {
        CameraLensType.CAMERA_LENS_ZOOM -> DroneCommProtocol.CAM_LENS_ZOOM
        CameraLensType.CAMERA_LENS_THERMAL -> DroneCommProtocol.CAM_LENS_INFRARED
        else -> DroneCommProtocol.CAM_LENS_WIDE
    }

    private fun streamTypeToCode(t: CameraVideoStreamSourceType): Byte = when (t) {
        CameraVideoStreamSourceType.ZOOM_CAMERA -> DroneCommProtocol.CAM_LENS_ZOOM
        CameraVideoStreamSourceType.INFRARED_CAMERA -> DroneCommProtocol.CAM_LENS_INFRARED
        else -> DroneCommProtocol.CAM_LENS_WIDE
    }
    private fun setupModeController() {
        modeController.onCollectSessionChanged = { runOnUiThread { renderCollectionWorkspace() } }
        renderCollectionWorkspace()
        modeController.onMappingStateChanged = { state ->
            runOnUiThread {
                when (state) {
                    ModeController.MappingState.IDLE -> Log.i(TAG, "建图状态: 空闲")
                    ModeController.MappingState.RUNNING -> Log.i(TAG, "建图状态: 运行中")
                    ModeController.MappingState.SAVED -> Log.i(TAG, "建图状态: 已保存")
                    else -> {}
                }
            }
        }

        modeController.onCollectStateChanged = { state ->
            runOnUiThread {
                when (state) {
                    ModeController.CollectState.IDLE -> Log.i(TAG, "采点状态: 空闲")
                    ModeController.CollectState.RUNNING -> Log.i(TAG, "采点状态: 采点中")
                    ModeController.CollectState.MAP_2D_DONE -> Log.i(TAG, "采点状态: 2D已生成")
                    ModeController.CollectState.PIXEL_DONE -> Log.i(TAG, "采点状态: 像素已生成")
                    else -> {}
                }
            }
        }

        modeController.onCruiseStateChanged = { state ->
            runOnUiThread {
                when (state) {
                    ModeController.CruiseState.IDLE -> Log.i(TAG, "巡航状态: 空闲")
                    ModeController.CruiseState.MAP_SET -> Log.i(TAG, "巡航状态: 地图已设置")
                    ModeController.CruiseState.WP_SET -> Log.i(TAG, "巡航状态: 航线已设置")
                    ModeController.CruiseState.READY -> Log.i(TAG, "巡航状态: 已起飞")
                    else -> {}
                }
            }
        }

        modeController.onLogMessage = { msg ->
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 车顶起点：本轮只能记一次，起点已用则拒绝。 */
    private fun recordStartMarker(): Boolean {
        if (!collectMarkers.markStart()) {
            showTransientStatus("本轮已记录车顶起点，不能重复标记")
            return false
        }
        waypointCtrl.recordMarkedWaypoint(1)
        return true
    }

    /** 车顶终点：必须已记录起点，且本轮只记一次。 */
    private fun recordEndMarker(): Boolean {
        if (!collectMarkers.markEnd()) {
            showTransientStatus(
                if (!collectMarkers.startUsed) "请先记录车顶起点，再标记车顶终点"
                else "本轮已记录车顶终点，不能重复标记"
            )
            return false
        }
        waypointCtrl.recordMarkedWaypoint(2)
        return true
    }

    private fun renderCollectionWorkspace() {
        val active = modeController.isCollecting
        // 航点互斥锁已移除：isCommandBlocked 恒为 false，保留变量只为兼容既有 UI 装配。
        val blocked = waypointCtrl.isCommandBlocked || modeController.generating != null
        val stopping = modeController.collectStopPending
        val status = waypointCtrl.statusMessage.ifEmpty {
            when (modeController.collectState) {
                ModeController.CollectState.IDLE -> "采点未开始"
                ModeController.CollectState.RUNNING -> "正在采点"
                ModeController.CollectState.MAP_2D_DONE -> "采点中 · 2D 地图已生成"
                ModeController.CollectState.PIXEL_DONE -> "采点中 · 像素坐标已生成"
            }
        }
        operationWorkspace.setCollectionState(active, stopping, blocked, modeController.canFinishCollect,
            modeController.canGeneratePixels, generationStatus() ?: status)
        if (active && !collectionWorkspaceActive) {
            collectionWorkspaceActive = true
            collectMarkers.reset()
            collectDialog?.dismiss()
            functionMenu.close()
            OperationLogger.state("采点界面", "机载确认开始采点，已展开主画面操作区")
        } else if (!active && collectionWorkspaceActive) {
            collectionWorkspaceActive = false
            collectMarkers.reset()
            OperationLogger.state("采点界面", "机载确认结束采点，已收起主画面操作区")
        }
    }

    private fun confirmClearWaypoints() {
        if (waypointCtrl.isCommandBlocked) {
            showTransientStatus(waypointCtrl.statusMessage)
            return
        }
        AlertDialog.Builder(this).setTitle("清空全部航点？")
            .setMessage("将清空记录器内存中的全部航点，已保存的航线文件不受影响。此操作无法撤销。")
            .setPositiveButton("清空") { _, _ ->
                OperationLogger.operation("确认清空全部航点")
                if (::modeController.isInitialized && modeController.collectStopPending) {
                    Toast.makeText(this, "正在结束采点，请等待机载确认", Toast.LENGTH_SHORT).show()
                } else waypointCtrl.clearWaypoints()
            }
            .setNegativeButton("取消") { _, _ -> OperationLogger.operation("取消清空航点") }
            .show()
    }

    private fun saveCollectedWaypoints() {
        modeController.invalidateCollectFiles()
        waypointCtrl.saveWaypoints()
    }

    private fun generationStatus() = when (modeController.generating) {
        CollectSessionState.Phase.MAP_2D_DONE -> "正在生成 2D 地图…"
        CollectSessionState.Phase.PIXEL_DONE -> "正在生成像素坐标…"
        else -> null
    }

    private fun confirmFinishCollect() {
        if (!modeController.canFinishCollect) return
        if (waypointCtrl.isCommandBlocked) {
            showTransientStatus(waypointCtrl.statusMessage)
            return
        }
        val incomplete = modeController.collectState != ModeController.CollectState.PIXEL_DONE
        val warning = if (incomplete) "尚未完成 2D 地图或像素坐标生成，是否确认结束采点？\n\n" else ""
        AlertDialog.Builder(this).setTitle("结束本次采点？")
            .setMessage(warning + "将停止雷达、定位和航点采集。请先保存需要保留的航线；结束操作不会自动保存航线。")
            .setPositiveButton(if (incomplete) "确认结束" else "结束采点") { _, _ ->
                OperationLogger.operation("确认结束采点")
                modeController.collectStop(allowIncomplete = incomplete)
            }
            .setNegativeButton(if (incomplete) "取消" else "继续采点") { _, _ -> OperationLogger.operation("取消结束采点") }
            .show()
    }

    private fun showMappingDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_mapping, null)
        dialogView.setTag(R.id.operation_log_scope, "建图")
        val etMapName = dialogView.findViewById<EditText>(R.id.etMappingMapName)
        val btnStart = dialogView.findViewById<Button>(R.id.btnMappingStart)
        val btnSave = dialogView.findViewById<Button>(R.id.btnMappingSave)
        val btnStop = dialogView.findViewById<Button>(R.id.btnMappingStop)
        val btnClose = dialogView.findViewById<Button>(R.id.btnMappingClose)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvMappingStatus)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        // 状态更新
        val updateUi = { state: ModeController.MappingState ->
            runOnUiThread {
                when (state) {
                    ModeController.MappingState.IDLE -> {
                        btnStart.isEnabled = true
                        btnSave.isEnabled = false
                        btnStop.isEnabled = false
                        tvStatus.text = "● 就绪"
                        tvStatus.setTextColor(0xFFAAAAAA.toInt())
                    }
                    ModeController.MappingState.RUNNING -> {
                        btnStart.isEnabled = false
                        btnSave.isEnabled = true
                        btnStop.isEnabled = true
                        tvStatus.text = "● 建图中..."
                        tvStatus.setTextColor(0xFF4CAF50.toInt())
                    }
                    ModeController.MappingState.SAVED -> {
                        btnStart.isEnabled = false
                        btnSave.isEnabled = true
                        btnStop.isEnabled = true
                        tvStatus.text = "● 已保存"
                        tvStatus.setTextColor(0xFF1976D2.toInt())
                    }
                    else -> {}
                }
            }
        }

        // 监听状态变更
        modeController.onMappingStateChanged = { state ->
            updateUi(state)
        }

        // 初始状态
        updateUi(modeController.mappingState)

        btnStart.setLoggedClickListener {
            val name = etMapName.text.toString().trim()
            if (name.isNotEmpty()) {
                modeController.mappingSetName(name)
            }
            modeController.mappingStart()
        }

        btnSave.setLoggedClickListener {
            val name = etMapName.text.toString().trim()
            modeController.mappingSaveMap(name)
        }

        btnStop.setLoggedClickListener {
            modeController.mappingStop()
            updateUi(ModeController.MappingState.IDLE)
        }

        btnClose.setLoggedClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            // 恢复全局回调
            modeController.onMappingStateChanged = { state ->
                runOnUiThread {
                    when (state) {
                        ModeController.MappingState.IDLE -> Log.i(TAG, "建图状态: 空闲")
                        ModeController.MappingState.RUNNING -> Log.i(TAG, "建图状态: 运行中")
                        ModeController.MappingState.SAVED -> Log.i(TAG, "建图状态: 已保存")
                        else -> {}
                    }
                }
            }
        }

        dialog.show()
    }

    /**
     * 对话框标题：加载中显示"加载中…（第 x 页）"，到过末页后显示"共 N 条 · 第 x/y 页"。
     *
     * 为什么总数不是一开始就有：分页协议里没有 total 字段，
     * 只有翻到末页（next=0xFFFF）才能确定总数和总页数。
     */
    private fun buildListTitle(label: String, s: FileListPager.State): String {
        val page = s.pageIndex + 1
        val loadingPage = (s.loadingPageIndex ?: s.pageIndex) + 1
        return when {
            s.isLoading -> "$label · 加载中…（第 $loadingPage 页）"
            s.error != null -> "$label · ${s.error}"
            s.legacy -> "$label · 共 ${s.loadedCount} 条（机载不支持分页）"
            s.totalCount != null -> "$label · 共 ${s.totalCount} 条 · 第 $page/${s.pageCount ?: page} 页"
            else -> "$label · 第 $page 页 · 已加载 ${s.loadedCount} 条"
        }
    }

    /** 页码行：第 x/y 页 · 本页 k 条 · 第 a–b 条 */
    private fun buildPageInfo(s: FileListPager.State): String = when {
        s.isLoading -> "加载中…"
        s.error != null -> "加载失败，点「下一页」或「刷新」重试"
        s.items.isEmpty() -> "（空）"
        s.totalCount != null ->
            "第 ${s.pageIndex + 1}/${s.pageCount ?: (s.pageIndex + 1)} 页 · " +
                "本页 ${s.items.size} 条 · 共 ${s.totalCount} 条"
        else -> "第 ${s.pageIndex + 1} 页 · 本页 ${s.items.size} 条 · " +
            "第 ${s.pageStart + 1}–${s.pageStart + s.items.size} 条"
    }

    private fun showModeDialog(dialog: AlertDialog) {
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            decorView.setPadding(0, 0, 0, 0)
            val metrics = resources.displayMetrics
            val width = (380 * metrics.density).toInt().coerceAtMost(metrics.widthPixels)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showCollectDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_collect, null)
        dialogView.setTag(R.id.operation_log_scope, "采点")
        val spMap = dialogView.findViewById<Spinner>(R.id.spCollectMap)
        val etWpName = dialogView.findViewById<EditText>(R.id.etCollectWpName)
        val btnRefreshMap = dialogView.findViewById<Button>(R.id.btnCollectRefreshMap)
        val btnApplyMap = dialogView.findViewById<Button>(R.id.btnCollectApplyMap)
        val btnApplyWpName = dialogView.findViewById<Button>(R.id.btnCollectApplyWpName)
        val btnStart = dialogView.findViewById<Button>(R.id.btnCollectStart)
        val btnRecord = dialogView.findViewById<Button>(R.id.btnCollectRecord)
        val btnStartMarker = dialogView.findViewById<Button>(R.id.btnCollectStartMarker)
        val btnEndMarker = dialogView.findViewById<Button>(R.id.btnCollectEndMarker)
        val btnSave = dialogView.findViewById<Button>(R.id.btnCollectSave)
        val btnGen2D = dialogView.findViewById<Button>(R.id.btnCollectGen2D)
        val btnGenPixel = dialogView.findViewById<Button>(R.id.btnCollectGenPixel)
        val btnStop = dialogView.findViewById<Button>(R.id.btnCollectStop)
        val btnClose = dialogView.findViewById<Button>(R.id.btnCollectClose)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvCollectStatus)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tvCollectTitle)
        val tvPageInfo = dialogView.findViewById<TextView>(R.id.tvCollectPageInfo)
        val btnPrevPage = dialogView.findViewById<Button>(R.id.btnCollectPrevPage)
        val btnNextPage = dialogView.findViewById<Button>(R.id.btnCollectNextPage)
        val btnAllPages = dialogView.findViewById<Button>(R.id.btnCollectAllPages)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        collectDialog = dialog

        // 地图 Spinner 适配器
        val mapAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf<String>()).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spMap.adapter = mapAdapter

        // 分页状态 → 标题 / 页码 / 按钮 / Spinner
        fun renderPage(state: FileListPager.State) {
            runOnUiThread {
                mapAdapter.clear()
                mapAdapter.addAll(state.items)
                mapAdapter.notifyDataSetChanged()
                if (state.items.isNotEmpty()) spMap.setSelection(0)
                tvTitle.text = buildListTitle("采点模式", state)
                tvPageInfo.text = buildPageInfo(state)
                btnPrevPage.isEnabled = state.hasPrev && !state.isLoading
                btnNextPage.isEnabled = state.hasNext && !state.isLoading
                btnAllPages.isEnabled = state.hasNext && !state.isLoading
            }
        }

        // 状态更新回调
        val updateUi = { state: ModeController.CollectState ->
            runOnUiThread {
                when (state) {
                    ModeController.CollectState.IDLE -> {
                        btnStart.isEnabled = true
                        btnRecord.isEnabled = false
                        btnSave.isEnabled = false
                        btnGen2D.isEnabled = false
                        tvStatus.text = "● 就绪"
                        tvStatus.setTextColor(0xFFAAAAAA.toInt())
                    }
                    ModeController.CollectState.RUNNING -> {
                        btnStart.isEnabled = false
                        btnRecord.isEnabled = true
                        btnSave.isEnabled = true
                        btnGen2D.isEnabled = true
                        tvStatus.text = "● 采点中..."
                        tvStatus.setTextColor(0xFF4CAF50.toInt())
                    }
                    ModeController.CollectState.MAP_2D_DONE -> {
                        // 保持可用，可重复操作
                        btnStart.isEnabled = false
                        btnRecord.isEnabled = true
                        btnSave.isEnabled = true
                        btnGen2D.isEnabled = true
                        tvStatus.text = "● 2D地图已生成"
                        tvStatus.setTextColor(0xFF1976D2.toInt())
                    }
                    ModeController.CollectState.PIXEL_DONE -> {
                        // 保持可用，可重复操作
                        btnStart.isEnabled = false
                        btnRecord.isEnabled = true
                        btnSave.isEnabled = true
                        btnGen2D.isEnabled = true
                        tvStatus.text = "● 像素坐标已生成"
                        tvStatus.setTextColor(0xFF1976D2.toInt())
                    }
                }
                btnGenPixel.isEnabled = modeController.canGeneratePixels
                btnStop.isEnabled = modeController.canFinishCollect
            }
        }

        // 车顶起点/终点与主画面快捷面板共用 collectMarkers，保证两套 UI 的可用状态一致。
        fun applyDialogMarkerButtons() {
            val base = btnRecord.isEnabled && !modeController.collectStopPending
            btnStartMarker.isEnabled = base && collectMarkers.startAllowed
            btnEndMarker.isEnabled = base && collectMarkers.endAllowed
        }
        modeController.onCollectStateChanged = { state ->
            updateUi(state)
            runOnUiThread {
                if (waypointCtrl.isCommandBlocked) {
                    listOf(btnStart, btnRecord, btnStartMarker, btnEndMarker, btnSave, btnGen2D, btnGenPixel, btnStop,
                        btnApplyMap, btnApplyWpName).forEach { it.isEnabled = false }
                    tvStatus.text = waypointCtrl.statusMessage
                } else if (state == ModeController.CollectState.RUNNING && waypointCtrl.statusMessage.isNotEmpty()) {
                    tvStatus.text = waypointCtrl.statusMessage
                }
                if (modeController.collectStopPending || modeController.generating != null) {
                    listOf(btnRecord, btnStartMarker, btnEndMarker, btnSave, btnGen2D, btnGenPixel, btnStop, btnApplyMap, btnApplyWpName).forEach { it.isEnabled = false }
                    tvStatus.text = generationStatus() ?: "正在结束，等待机载确认…"
                } else {
                    btnApplyMap.isEnabled = !waypointCtrl.isCommandBlocked
                    btnApplyWpName.isEnabled = !waypointCtrl.isCommandBlocked
                }
                applyDialogMarkerButtons()
            }
        }
        modeController.onCollectStateChanged?.invoke(modeController.collectState)

        // 文件列表：手动翻页（每页一次请求，回退走缓存）
        modeController.onFileListPageState = { state -> renderPage(state) }
        btnPrevPage.setLoggedClickListener { modeController.prevPage() }
        btnNextPage.setLoggedClickListener { modeController.nextPage() }
        btnAllPages.setLoggedClickListener { modeController.loadAllPages() }

        // 初始加载第 1 页
        modeController.listMaps()

        // ── 按钮事件 ─────────────────────────────────────────
        btnRefreshMap.setLoggedClickListener { modeController.listMaps() }

        btnApplyMap.setLoggedClickListener {
            val mapFile = spMap.selectedItem?.toString() ?: return@setLoggedClickListener
            modeController.collectSetMap(mapFile)
        }

        fun waypointFilename(): String? {
            val filename = collectWaypointFilename(etWpName.text.toString())
            if (filename == null) {
                etWpName.error = "请输入有效的航点名称，不能包含路径或过长"
                etWpName.requestFocus()
            } else {
                etWpName.setText(filename.removeSuffix(".yaml"))
            }
            return filename
        }

        btnApplyWpName.setLoggedClickListener {
            waypointFilename()?.let { modeController.collectSetWpName(it) }
        }

        btnStart.setLoggedClickListener {
            if (waypointCtrl.isCommandBlocked) {
                showTransientStatus(waypointCtrl.statusMessage)
                return@setLoggedClickListener
            }
            val mapFile = spMap.selectedItem?.toString()
            val wpName = waypointFilename() ?: return@setLoggedClickListener
            if (mapFile != null) modeController.collectSetMap(mapFile)
            modeController.collectSetWpName(wpName)
            modeController.collectStart()
            tvStatus.text = "请求开始采点，等待机载确认…"
        }

        btnRecord.setLoggedClickListener { waypointCtrl.recordWaypoint() }
        btnStartMarker.setLoggedClickListener {
            if (recordStartMarker()) applyDialogMarkerButtons()
        }
        btnEndMarker.setLoggedClickListener {
            if (recordEndMarker()) applyDialogMarkerButtons()
        }
        btnSave.setLoggedClickListener { saveCollectedWaypoints() }
        btnGen2D.setLoggedClickListener { modeController.collectGen2D() }
        btnGenPixel.setLoggedClickListener { modeController.collectGenPixel() }
        btnStop.setLoggedClickListener {
            confirmFinishCollect()
        }

        btnClose.setLoggedClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            if (collectDialog === dialog) collectDialog = null
            modeController.onFileListPageState = null
            modeController.onCollectStateChanged = { state ->
                runOnUiThread {
                    when (state) {
                        ModeController.CollectState.IDLE -> Log.i(TAG, "采点状态: 空闲")
                        ModeController.CollectState.RUNNING -> Log.i(TAG, "采点状态: 采点中")
                        ModeController.CollectState.MAP_2D_DONE -> Log.i(TAG, "采点状态: 2D已生成")
                        ModeController.CollectState.PIXEL_DONE -> Log.i(TAG, "采点状态: 像素已生成")
                        else -> {}
                    }
                }
            }
        }

        showModeDialog(dialog)
    }

    private fun showLidarDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_lidar_recording, null)
        view.setTag(R.id.operation_log_scope, "雷达录制")
        val dialog = AlertDialog.Builder(this).setView(view).create()
        val panel = LidarRecordingPanel(view, modeController)
        view.findViewById<Button>(R.id.btnLidarClose).setLoggedClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { panel.close() }
        showModeDialog(dialog)
    }

    private fun showCruiseDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_cruise, null)
        val speedPanel = CruiseSpeedPanel(dialogView.findViewById<LinearLayout>(R.id.cruiseSpeedPanel), modeController)
        dialogView.setTag(R.id.operation_log_scope, "巡航")
        val etServer = dialogView.findViewById<EditText>(R.id.etCruiseServer)
        val etGimbalPitch = dialogView.findViewById<EditText>(R.id.etCruiseGimbalPitch)
        val swGlobalPitch = dialogView.findViewById<android.widget.Switch>(R.id.swCruiseGlobalPitch)
        val btnSetGimbalPitch = dialogView.findViewById<Button>(R.id.btnCruiseSetGimbalPitch)
        val spWp = dialogView.findViewById<Spinner>(R.id.spCruiseWp)
        val btnRefreshWp = dialogView.findViewById<Button>(R.id.btnCruiseRefreshWp)
        val btnSelectWp = dialogView.findViewById<Button>(R.id.btnCruiseSelectWp)
        val btnStart = dialogView.findViewById<Button>(R.id.btnCruiseStart)
        val btnClose = dialogView.findViewById<Button>(R.id.btnCruiseClose)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvCruiseStatus)
        val tvTitle = dialogView.findViewById<TextView>(R.id.tvCruiseTitle)
        val tvPageInfo = dialogView.findViewById<TextView>(R.id.tvCruisePageInfo)
        val btnPrevPage = dialogView.findViewById<Button>(R.id.btnCruisePrevPage)
        val btnNextPage = dialogView.findViewById<Button>(R.id.btnCruiseNextPage)
        val btnAllPages = dialogView.findViewById<Button>(R.id.btnCruiseAllPages)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        val wpAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf<String>()).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spWp.adapter = wpAdapter

        fun setStatus(text: String, color: Int = 0xFFAAAAAA.toInt()) {
            runOnUiThread {
                tvStatus.text = text
                tvStatus.setTextColor(color)
            }
        }

        val spClimb = dialogView.findViewById<Spinner>(R.id.spAvoidanceClimb)
        val spRoof = dialogView.findViewById<Spinner>(R.id.spAvoidanceRoof)
        val spDescend = dialogView.findViewById<Spinner>(R.id.spAvoidanceDescend)
        val btnReadAvoidance = dialogView.findViewById<Button>(R.id.btnReadAvoidanceModes)
        val btnSaveAvoidance = dialogView.findViewById<Button>(R.id.btnSaveAvoidanceModes)
        val tvAvoidanceStatus = dialogView.findViewById<TextView>(R.id.tvAvoidanceModesStatus)
        val avoidanceSpinners = listOf(spClimb, spRoof, spDescend)
        avoidanceSpinners.forEachIndexed { index, spinner ->
            val options = if (index == 2) listOf("关闭", "只悬停") else listOf("关闭", "只悬停", "绕行（当前按关闭）")
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, options).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        var cruiseStarting = false
        fun draftAvoidance() = "${spClimb.selectedItemPosition}${spRoof.selectedItemPosition}${spDescend.selectedItemPosition}"
        fun avoidanceDirty() = modeController.avoidanceModes.modes?.let { draftAvoidance() != it } ?: false
        fun renderAvoidance() {
            val state = modeController.avoidanceModes
            val editable = state.modes != null && !state.isBusy && !cruiseStarting
            avoidanceSpinners.forEach { it.isEnabled = editable }
            btnSaveAvoidance.isEnabled = editable
            btnReadAvoidance.isEnabled = !state.isBusy && !cruiseStarting
            btnStart.isEnabled = !cruiseStarting && !state.isBusy && !avoidanceDirty()
            tvAvoidanceStatus.text = when {
                state.status == AvoidanceModesState.Status.READING -> "正在读取机载分段避障配置…"
                state.status == AvoidanceModesState.Status.SAVING -> "正在保存，等待机载回读与确认…"
                state.status == AvoidanceModesState.Status.ERROR -> "未收到有效机载确认，请重试保存或重新读取"
                state.status == AvoidanceModesState.Status.UNAVAILABLE -> "未读到配置（旧机载或连接不可用）；可沿用机载现有配置巡航"
                avoidanceDirty() -> "有未保存的修改，请先保存再开始巡航"
                state.status == AvoidanceModesState.Status.SAVED -> "机载已确认保存，下次巡航生效"
                else -> "已读取机载配置；修改后请先保存"
            }
        }
        // Draft selections must remain intact until an explicit save/read response arrives.
        val selectionChanged = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                renderAvoidance()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        avoidanceSpinners.forEach { it.onItemSelectedListener = selectionChanged }
        modeController.avoidanceModes.modes?.forEachIndexed { index, value -> avoidanceSpinners[index].setSelection(value - '0') }
        modeController.onAvoidanceModesChanged = {
            runOnUiThread {
                val state = modeController.avoidanceModes
                if (state.status == AvoidanceModesState.Status.READY || state.status == AvoidanceModesState.Status.SAVED) {
                    state.modes?.forEachIndexed { index, value -> avoidanceSpinners[index].setSelection(value - '0') }
                }
                renderAvoidance()
            }
        }
        btnReadAvoidance.setLoggedClickListener { modeController.readAvoidanceModes() }
        btnSaveAvoidance.setLoggedClickListener { modeController.saveAvoidanceModes(draftAvoidance()) }
        modeController.readAvoidanceModes()
        renderAvoidance()

        modeController.onCruiseStartFailed = {
            cruiseStarting = false
            renderAvoidance()
            btnStart.text = "开始巡航"
            swGlobalPitch.isEnabled = true
            setStatus("巡航启动失败，请检查日志后重试", 0xFFF44336.toInt())
        }

        fun refreshWaypoints() {
            modeController.listWaypoints()
        }

        // 分页状态 → 标题 / 页码 / 按钮 / Spinner
        fun renderPage(state: FileListPager.State) {
            runOnUiThread {
                wpAdapter.clear()
                wpAdapter.addAll(state.items)
                wpAdapter.notifyDataSetChanged()
                if (state.items.isNotEmpty()) spWp.setSelection(0)
                tvTitle.text = buildListTitle("巡航模式", state)
                tvPageInfo.text = buildPageInfo(state)
                btnPrevPage.isEnabled = state.hasPrev && !state.isLoading
                btnNextPage.isEnabled = state.hasNext && !state.isLoading
                btnAllPages.isEnabled = state.hasNext && !state.isLoading
            }
        }

        // 文件列表：手动翻页
        modeController.onFileListPageState = { state -> renderPage(state) }
        btnPrevPage.setLoggedClickListener { modeController.prevPage() }
        btnNextPage.setLoggedClickListener { modeController.nextPage() }
        btnAllPages.setLoggedClickListener { modeController.loadAllPages() }

        // 初始加载第 1 页
        refreshWaypoints()

        btnRefreshWp.setLoggedClickListener { refreshWaypoints() }

        // 服务器地址变更时发到 mode_manager 存储
        etServer.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val addr = etServer.text.toString().trim()
                if (addr.isNotEmpty()) {
                    modeController.cruiseSetServer(addr)
                }
            }
        }
        // 打开弹窗时先发一次当前地址
        val initialAddr = etServer.text.toString().trim()
        if (initialAddr.isNotEmpty()) {
            modeController.cruiseSetServer(initialAddr)
        }

        // 云台俯仰角 → 点击"应用"按钮后发送到 mode_manager 存储
        btnSetGimbalPitch.setLoggedClickListener {
            val pitch = etGimbalPitch.text.toString().trim()
            if (pitch.isNotEmpty()) {
                modeController.cruiseSetGimbalPitch(pitch)
                setStatus("云台角度已设为 ${pitch}°", 0xFF4CAF50.toInt())
            }
        }

        // 选择航线 → 通过 PSDK 发到 mode_manager，由它调用 airlineInfo API
        btnSelectWp.setLoggedClickListener {
            val wpName = spWp.selectedItem?.toString() ?: return@setLoggedClickListener
            setStatus("正在选择航线...", 0xFFFF9800.toInt())
            modeController.cruiseSelectWp(wpName)
        }

        // 开始巡航 → 通过 PSDK 发到 mode_manager，由它调用 sendCommand API
        btnStart.setLoggedClickListener {
            if (modeController.avoidanceModes.isBusy || avoidanceDirty()) {
                setStatus("请先等待避障配置读取完成，并保存修改后再开始巡航", 0xFFFF9800.toInt())
                return@setLoggedClickListener
            }
            val pitch = etGimbalPitch.text.toString().trim().toFloatOrNull()
            if (pitch == null || !pitch.isFinite() || pitch < -90f || pitch > 35f) {
                setStatus("请输入 -90° 到 35° 的云台俯仰角", 0xFFF44336.toInt())
                return@setLoggedClickListener
            }
            setStatus("正在确认巡航配置...", 0xFFFF9800.toInt())
            cruiseStarting = true
            renderAvoidance()
            btnStart.isEnabled = false
            swGlobalPitch.isEnabled = false
            modeController.cruiseStart(swGlobalPitch.isChecked, pitch)
            btnStart.text = "正在确认配置"
        }

        btnClose.setLoggedClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            speedPanel.close()
            modeController.onCruiseStartFailed = null
            modeController.onAvoidanceModesChanged = null
        }

        showModeDialog(dialog)
    }

    /**
     * 绑定“媒体自动上传”开关。
     *
     * 工具面板里的开关常驻，设置对话框里的开关每次新建；两处注册到同一列表，
     * 任一处切换都会同步另一处并立即落盘，避免两个入口显示不一致。
     */
    private fun bindMediaUploadSwitch(
        sw: androidx.appcompat.widget.SwitchCompat,
        onChanged: ((Boolean) -> Unit)? = null
    ) {
        sw.isChecked = MediaTransferPreferences.isAutoUploadEnabled(this)
        sw.setOnCheckedChangeListener { button, isChecked ->
            if (syncingMediaUploadSwitch) return@setOnCheckedChangeListener
            syncingMediaUploadSwitch = true
            try {
                mediaUploadSwitches.forEach { other ->
                    if (other !== button && other.isChecked != isChecked) other.isChecked = isChecked
                }
            } finally {
                syncingMediaUploadSwitch = false
            }
            applyMediaUploadEnabled(isChecked)
            onChanged?.invoke(isChecked)
        }
        if (mediaUploadSwitches.none { it === sw }) mediaUploadSwitches.add(sw)
    }

    private fun applyMediaUploadEnabled(enabled: Boolean) {
        MediaTransferPreferences.setAutoUploadEnabled(this, enabled)
        OperationLogger.state("设置", "媒体自动上传${if (enabled) "开启" else "关闭"}")
        if (!enabled && ::videoTransferManager.isInitialized) {
            // 关闭时立即清掉已排队的上传任务和待传照片，不用等下一批
            runCatching { videoTransferManager.cancelPendingMediaTransfer() }
                .onFailure { Log.w(TAG, "取消排队媒体传输失败: ${it.message}") }
        }
        showTransientStatus(
            if (enabled) "媒体自动上传已开启" else "媒体自动上传已关闭：视频与图片均不上传"
        )
    }

    /**
     * 定时清理的输入通过独立弹窗完成，状态常驻显示在按钮下方。
     *
     * 这里不关闭侧边面板，用户点完“启用”要能立刻看到下次执行时间。
     */
    private fun bindAutoClearControls() {
        val btnApply = findViewById<Button>(R.id.btnAutoClearApply)
        val btnCancel = findViewById<Button>(R.id.btnAutoClearCancel)

        btnApply.setLoggedClickListener {
            val scheduler = autoClearScheduler
            if (scheduler == null) {
                showTransientStatus("媒体服务未就绪，请稍后再设置")
                return@setLoggedClickListener
            }
            val dialogView = layoutInflater.inflate(R.layout.dialog_auto_clear, null)
            val etDays = dialogView.findViewById<EditText>(R.id.etAutoClearDays)
            if (scheduler.intervalDays() > 0) {
                etDays.setText(scheduler.intervalDays().toString())
                etDays.selectAll()
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("定时清理间隔")
                .setView(dialogView)
                .setNegativeButton("取消", null)
                .setPositiveButton("下一步", null)
                .create()
            etDays.requestFocus()
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val days = etDays.text.toString().trim().toIntOrNull()
                    if (days == null || days !in MediaAutoClearScheduler.MIN_INTERVAL_DAYS..MediaAutoClearScheduler.MAX_INTERVAL_DAYS) {
                        etDays.error = "请输入 ${MediaAutoClearScheduler.MIN_INTERVAL_DAYS}-" +
                            "${MediaAutoClearScheduler.MAX_INTERVAL_DAYS} 之间的天数"
                        return@setOnClickListener
                    }
                    dialog.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("定时清理媒体文件")
                        .setMessage(
                            "从现在起每 $days 天自动删除一次：\n" +
                                "• 无人机 SD 卡上的全部视频和照片\n" +
                                "• 遥控器本地缓存的视频、图片与待补传文件\n\n" +
                                "删除后无法恢复。录像或上传进行中会自动顺延，不会打断作业。\n\n" +
                                "确认启用？"
                        )
                        .setNegativeButton("取消", null)
                        .setPositiveButton("启用") { _, _ ->
                            scheduler.schedule(days)
                            OperationLogger.state("工具", "启用定时清理：每 $days 天一次")
                            renderAutoClearStatus()
                        }
                        .show()
                }
            }
            dialog.show()
        }

        btnCancel.setLoggedClickListener {
            val scheduler = autoClearScheduler ?: return@setLoggedClickListener
            if (!scheduler.isEnabled()) {
                showTransientStatus("定时清理当前未启用")
                return@setLoggedClickListener
            }
            scheduler.cancel()
            OperationLogger.state("工具", "已取消定时清理")
            renderAutoClearStatus()
        }

        renderAutoClearStatus()
    }

    private fun renderAutoClearStatus() {
        val statusView = findViewById<TextView>(R.id.tvAutoClearStatus) ?: return
        statusView.text = autoClearScheduler?.statusText() ?: "未启用"
    }

    /** 定时清理前的录制判断：读取异常时按“录制中”处理，宁可延后也不误删正在录制的文件 */
    private fun isCameraRecordingSafely(): Boolean = runCatching {
        KeyManager.getInstance().getValue(
            KeyTools.createKey(CameraKey.KeyIsRecording, currentCameraIndex)
        ) ?: false
    }.getOrDefault(true)

    /** 手动补传自动上传失败的媒体，二次确认后再执行。 */
    private fun confirmRetryFailedUploads() {
        if (!::videoTransferManager.isInitialized) {
            Toast.makeText(this, "媒体服务未就绪，请连接无人机后重试", Toast.LENGTH_SHORT).show()
            return
        }
        if (VideoTransferManager.isMediaBusy()) {
            Toast.makeText(this, "媒体任务进行中，请稍后再补传", Toast.LENGTH_SHORT).show()
            return
        }
        val pending = runCatching { videoTransferManager.failedUploadSummary() }.getOrNull()
        if (pending == null || pending.count == 0) {
            showTransientStatus("没有上传失败的媒体需要补传")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("补传失败媒体")
            .setMessage(
                "有 ${pending.count} 个上传失败的媒体文件（共 ${formatFileSize(pending.bytes)}）。\n\n" +
                    "将按原本的批次文件名重新上传到前端，成功后自动删除遥控器副本；" +
                    "仍然失败的文件会继续保留，可以再次补传。\n\n" +
                    "确认开始补传？"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("开始补传") { _, _ ->
                OperationLogger.state("工具", "请求补传 ${pending.count} 个失败媒体")
                showTransientStatus("开始补传 ${pending.count} 个失败媒体")
                videoTransferManager.retryFailedUploads { success, summary ->
                    runOnUiThread {
                        showTransientStatus(
                            if (success) "补传完成：$summary" else "补传结束：$summary"
                        )
                        OperationLogger.result("补传失败媒体", success, summary)
                    }
                }
            }
            .show()
    }

    private fun formatFileSize(bytes: Long): String {
        val mega = 1024.0 * 1024.0
        val kilo = 1024.0
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (mega * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / mega)
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / kilo)
            else -> "$bytes B"
        }
    }

    /** 清除无人机 SD 卡与遥控器本地的全部视频、图片，二次确认后再执行。 */
    private fun confirmClearMediaFiles() {
        if (!::videoTransferManager.isInitialized) {
            Toast.makeText(this, "媒体服务未就绪，请连接无人机后重试", Toast.LENGTH_SHORT).show()
            return
        }
        if (VideoTransferManager.isMediaBusy()) {
            Toast.makeText(this, "媒体传输进行中，请等传输结束后再清理", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清除媒体文件")
            .setMessage(
                "将删除：\n" +
                    "• 无人机 SD 卡上的全部视频和照片\n" +
                    "• 遥控器本地缓存的视频与图片\n" +
                    "• 遥控器中已导出的视频\n\n" +
                    "删除后无法恢复，确认继续？"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清除") { _, _ ->
                OperationLogger.state("工具", "请求清除 SD 卡与遥控器媒体文件")
                showTransientStatus("正在清除媒体文件，请稍候")
                videoTransferManager.clearAllMediaFiles { success, summary ->
                    runOnUiThread {
                        showTransientStatus(
                            if (success) "媒体清理完成：$summary" else "媒体清理失败：$summary"
                        )
                        OperationLogger.result("清除媒体文件", success, summary)
                    }
                }
            }
            .show()
    }

    private fun showSettingsDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)
        dialogView.setTag(R.id.operation_log_scope, "设置")
        val etServerIp = dialogView.findViewById<EditText>(R.id.etServerIp)
        val etServerPort = dialogView.findViewById<EditText>(R.id.etServerPort)
        val etRemoteCtrlIp = dialogView.findViewById<EditText>(R.id.etRemoteCtrlIp)
        val etRemoteCtrlPort = dialogView.findViewById<EditText>(R.id.etRemoteCtrlPort)
        val etFtpServerIp = dialogView.findViewById<EditText>(R.id.etFtpServerIp)
        val etFtpServerPort = dialogView.findViewById<EditText>(R.id.etFtpServerPort)
        val etLocalPort = dialogView.findViewById<EditText>(R.id.etLocalPort)
        val btnClose = dialogView.findViewById<Button>(R.id.btnSettingsClose)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvSettingsStatus)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        fun setStatus(text: String, color: Int = 0xFFAAAAAA.toInt()) {
            runOnUiThread {
                tvStatus.text = text
                tvStatus.setTextColor(color)
            }
        }

        // 为每个配置项绑定保存按钮
        fun setupSaveButton(btnId: Int, etId: EditText, key: String) {
            dialogView.findViewById<Button>(btnId).setLoggedClickListener {
                val value = etId.text.toString().trim()
                if (value.isNotEmpty()) {
                    modeController.settingsUpdate(key, value)
                    setStatus("$key 已设为 $value", 0xFF4CAF50.toInt())
                } else {
                    setStatus("输入不能为空", 0xFFFF4444.toInt())
                }
            }
        }

        setupSaveButton(R.id.btnServerIp, etServerIp, "server_ip")
        setupSaveButton(R.id.btnServerPort, etServerPort, "server_port")
        setupSaveButton(R.id.btnRemoteCtrlIp, etRemoteCtrlIp, "remote_controller_ip")
        setupSaveButton(R.id.btnRemoteCtrlPort, etRemoteCtrlPort, "remote_controller_port")
        setupSaveButton(R.id.btnFtpServerIp, etFtpServerIp, "ftp_server_ip")
        setupSaveButton(R.id.btnFtpServerPort, etFtpServerPort, "ftp_server_port")
        setupSaveButton(R.id.btnLocalPort, etLocalPort, "local_port")

        // 配置回读回调：更新所有 EditText
        modeController.onSettingsResponse = { config ->
            runOnUiThread {
                config["server_ip"]?.let { etServerIp.setText(it) }
                config["server_port"]?.let { etServerPort.setText(it) }
                config["remote_controller_ip"]?.let { etRemoteCtrlIp.setText(it) }
                config["remote_controller_port"]?.let { etRemoteCtrlPort.setText(it) }
                config["ftp_server_ip"]?.let { etFtpServerIp.setText(it) }
                config["ftp_server_port"]?.let { etFtpServerPort.setText(it) }
                config["local_port"]?.let { etLocalPort.setText(it) }
                setStatus("✅ 配置已刷新", 0xFF4CAF50.toInt())
            }
        }

        // 媒体自动上传总开关：与工具面板共用同一份配置，切换时两处同步
        val swAutoUpload = dialogView.findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.swAutoUpload)
        bindMediaUploadSwitch(swAutoUpload) { isChecked ->
            setStatus(
                if (isChecked) "媒体自动上传已开启" else "媒体自动上传已关闭：视频与图片均不上传",
                if (isChecked) 0xFF4CAF50.toInt() else 0xFFFFA726.toInt()
            )
        }
        dialog.setOnDismissListener { mediaUploadSwitches.remove(swAutoUpload) }

        btnClose.setLoggedClickListener { dialog.dismiss() }
        dialog.show()
    }

    /** 所有应用自有按钮从同一入口记录，随后执行原有动作，不改变受理/完成语义。 */
    private fun View.setLoggedClickListener(listener: (View) -> Unit) {
        setOnClickListener { clicked ->
            runCatching {
                val idName = runCatching { resources.getResourceEntryName(clicked.id) }.getOrDefault("")
                val specialNames = mapOf(
                    "btnVelXPlus" to "X轴速度增加", "btnVelXMinus" to "X轴速度减少",
                    "btnVelYPlus" to "Y轴速度增加", "btnVelYMinus" to "Y轴速度减少",
                    "btnVelZPlus" to "Z轴速度增加", "btnVelZMinus" to "Z轴速度减少",
                    "btnVelYawPlus" to "偏航速度增加", "btnVelYawMinus" to "偏航速度减少",
                    "btnCollectApplyMap" to "应用地图", "btnCollectApplyWpName" to "应用航点文件名",
                    "btnServerIp" to "保存服务器IP", "btnServerPort" to "保存服务器端口",
                    "btnRemoteCtrlIp" to "保存遥控器IP", "btnRemoteCtrlPort" to "保存遥控器端口",
                    "btnFtpServerIp" to "保存FTP服务器IP", "btnFtpServerPort" to "保存FTP端口",
                    "btnLocalPort" to "保存本地端口"
                )
                val label = specialNames[idName] ?: (clicked as? TextView)?.text?.toString()
                    ?.replace('\n', ' ')?.takeIf { it.isNotBlank() } ?: idName
                var scope: View? = clicked
                while (scope != null && scope.getTag(R.id.operation_log_scope) == null) scope = scope.parent as? View
                val title = scope?.getTag(R.id.operation_log_scope)?.toString()
                val details = if (scope != null) operationInputSnapshot(scope) else if (
                    idName == "btnLiveStreamSave" || idName == "btnLiveStreamAction") {
                    "推流地址=${liveStreamAddressInput.text.toString().take(240)}"
                } else ""
                OperationLogger.operation((title?.let { "$it：" } ?: "") +
                    if (label == "✕" || label == "×") "关闭窗口" else label, details)
            }.onFailure { Log.w(TAG, "按钮操作日志入队失败", it) }
            listener(clicked)
        }
    }

    private fun operationInputSnapshot(root: View): String {
        val values = mutableListOf<String>()
        val labels = mapOf(
            "etMappingMapName" to "地图名", "spCollectMap" to "地图", "etCollectWpName" to "航点名",
            "spCruiseWp" to "航线", "etCruiseGimbalPitch" to "云台俯仰", "etServerIp" to "服务器IP",
            "etServerPort" to "服务器端口", "etRemoteCtrlIp" to "遥控器IP", "etRemoteCtrlPort" to "遥控器端口",
            "etFtpServerIp" to "FTP服务器IP", "etFtpServerPort" to "FTP端口", "etLocalPort" to "本地端口"
        )
        fun visit(view: View) {
            val name = runCatching { resources.getResourceEntryName(view.id) }.getOrDefault("")
            if (view is EditText) {
                val variation = view.inputType and InputType.TYPE_MASK_VARIATION
                val secret = variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) ||
                    (view.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER &&
                        variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                values.add("${labels[name] ?: name}=${if (secret) "[已隐藏]" else view.text.toString().take(240)}")
            } else if (view is Spinner) {
                values.add("${labels[name] ?: name}=${view.selectedItem?.toString().orEmpty().take(240)}")
            } else if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(root)
        return values.joinToString("；").take(1000)
    }

    /** SDK 控件保持原有监听器；这里只观察轻触，不消费事件，也不把点击当作执行成功。 */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::functionMenu.isInitialized) functionMenu.observeTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sdkTapTarget = null; sdkTapLabel = null
                sdkTapX = event.rawX; sdkTapY = event.rawY
                val targets = mutableListOf<Pair<View, String>>()
                if (::shootPhotoWidget.isInitialized) targets.add(shootPhotoWidget to "拍照控件")
                if (::recordVideoWidget.isInitialized) targets.add(recordVideoWidget to "录像控件")
                if (::photoVideoSwitchWidget.isInitialized) targets.add(photoVideoSwitchWidget to "拍照/录像模式控件")
                targets.firstOrNull { (view, _) ->
                    val bounds = Rect()
                    view.isShown && view.isEnabled && view.getGlobalVisibleRect(bounds) && bounds.contains(event.rawX.toInt(), event.rawY.toInt())
                }?.let { (view, name) -> sdkTapTarget = view; sdkTapLabel = name }
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (kotlin.math.hypot((event.rawX - sdkTapX).toDouble(), (event.rawY - sdkTapY).toDouble()) > slop) {
                    sdkTapTarget = null; sdkTapLabel = null
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> { sdkTapTarget = null; sdkTapLabel = null }
            MotionEvent.ACTION_UP -> {
                val view = sdkTapTarget
                val bounds = Rect()
                if (view != null && view.isShown && view.isEnabled && view.getGlobalVisibleRect(bounds) &&
                    bounds.contains(event.rawX.toInt(), event.rawY.toInt()) &&
                    event.eventTime - event.downTime <= ViewConfiguration.getLongPressTimeout()) {
                    OperationLogger.operation(sdkTapLabel ?: "相机控件")
                }
                sdkTapTarget = null; sdkTapLabel = null
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
