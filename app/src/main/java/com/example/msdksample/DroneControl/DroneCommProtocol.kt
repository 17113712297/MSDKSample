package com.example.msdksample

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PSDK ↔ MSDK 低速通道二进制帧协议 (Android/Kotlin 侧)
 *
 * 与 C++ 的 drone_comm_protocol.hpp 保持完全一致。
 *
 * 帧格式：
 *   [0xAA] [CMD 1B] [LEN 1B] [PAYLOAD N B] [XOR 1B]
 *
 * 所有 float 使用 IEEE 754 小端序 (Little-Endian)，与 C++ 一致。
 */
object DroneCommProtocol {

    // ── 帧头 ─────────────────────────────────────────────
    const val FRAME_HEADER: Byte = 0xAA.toByte()
    const val MAX_PAYLOAD_LEN = 251

    // ── 指令类型 ─────────────────────────────────────────
    // 飞控 (Jetson → Android)
    const val CMD_TAKEOFF: Byte           = 0x01
    const val CMD_LAND:    Byte           = 0x02
    const val CMD_HOVER:   Byte           = 0x03
    const val CMD_VEL:     Byte           = 0x04
    // 云台 (Jetson → Android)
    const val CMD_GIMBAL_YAW_FOLLOW: Byte = 0x11
    const val CMD_GIMBAL_ANGLE:      Byte = 0x12
    // 相机 (Jetson → Android)
    const val CMD_CAM_MODE:      Byte     = 0x21
    const val CMD_CAM_SHOOT:     Byte     = 0x22
    const val CMD_CAM_RECORD:    Byte     = 0x23
    const val CMD_CAM_VIDEO_CFG: Byte     = 0x24
    const val CMD_CAM_ZOOM:      Byte     = 0x25
    // 配件 (Jetson → Android)
    const val CMD_AUX_LIGHT: Byte         = 0x31
    // 航点 (Android → Jetson，记录指令携带当前云台 pitch:f32 LE)
    const val CMD_RECORD_WAYPOINT: Byte  = 0x41
    const val CMD_CRUISE_PITCH_POLICY: Byte = 0x78
    const val CMD_SAVE_WAYPOINTS:  Byte  = 0x42
    const val CMD_CLEAR_WAYPOINTS: Byte  = 0x43
    // 应答 (Android → Jetson)
    const val CMD_ACK:     Byte           = 0x80.toByte()

    // ── 完成通知 (Android → Jetson，无载荷) ─────────────────
    //   CMD_ACK (0x80)             表示「指令被接受」，协议层快反馈。
    //   CMD_ACK_*_COMPLETE (0x8x)  表示「物理动作真正完成」，延后发出，
    //                              上层可据此决定能否发下一条动作指令。
    const val CMD_ACK_TAKEOFF_COMPLETE: Byte = 0x81.toByte()
    const val CMD_ACK_LAND_COMPLETE:    Byte = 0x82.toByte()
    const val CMD_ACK_HOVER_COMPLETE:   Byte = 0x83.toByte()

    // ── ACK 状态码 ────────────────────────────────────────
    const val ACK_OK:      Byte = 0x00
    const val ACK_FAIL:    Byte = 0x01
    const val ACK_UNKNOWN: Byte = 0xFF.toByte()

    // ── 云台角度模式 ─────────────────────────────────────
    const val GIMBAL_MODE_ABSOLUTE: Byte = 0x00
    const val GIMBAL_MODE_RELATIVE: Byte = 0x01

    // ── 相机枚举 ─────────────────────────────────────────
    // 相机工作模式
    const val CAM_MODE_PHOTO: Byte = 0x00
    const val CAM_MODE_VIDEO: Byte = 0x01

    // 录像动作
    const val CAM_RECORD_STOP:  Byte = 0x00
    const val CAM_RECORD_START: Byte = 0x01

    // 视频分辨率
    const val CAM_RES_1920X1080: Byte = 0x01
    const val CAM_RES_3840X2160: Byte = 0x02
    const val CAM_RES_2720X1530: Byte = 0x03

    // 视频帧率
    const val CAM_FPS_24: Byte = 0x01
    const val CAM_FPS_25: Byte = 0x02
    const val CAM_FPS_30: Byte = 0x03
    const val CAM_FPS_48: Byte = 0x04
    const val CAM_FPS_50: Byte = 0x05
    const val CAM_FPS_60: Byte = 0x06

    // 镜头
    const val CAM_LENS_WIDE:     Byte = 0x00
    const val CAM_LENS_ZOOM:     Byte = 0x01
    const val CAM_LENS_INFRARED: Byte = 0x02

    // ZOOM 动作
    const val CAM_ZOOM_SWITCH_ONLY:    Byte = 0x00
    const val CAM_ZOOM_SWITCH_AND_SET: Byte = 0x01
    // 补光灯模式
    const val AUX_LIGHT_OFF:  Byte = 0x00
    const val AUX_LIGHT_ON:   Byte = 0x01
    const val AUX_LIGHT_AUTO: Byte = 0x02

    // ═══════════════════════════════════════════════════════
// 新增：任务/自动化指令 (0x5x 段，Jetson → RC)
// ═══════════════════════════════════════════════════════
    const val CMD_CHECK_BEFORE_TAKEOFF: Byte = 0x50  // 起飞前检查（无载荷）
    const val CMD_VISION_LANDING: Byte       = 0x51  // 视觉降落（无载荷）

    // ═══════════════════════════════════════════════════════
// 新增：自检应答 (0x8x 段，RC → Jetson)
// ═══════════════════════════════════════════════════════
    const val CMD_ACK_CHECK_PASSED: Byte = 0x84.toByte()  // 检查通过
    const val CMD_ACK_CHECK_FAILED: Byte = 0x85.toByte()  // 检查失败

    // ═══════════════════════════════════════════════════════
// 新增：自检失败原因码
// ═══════════════════════════════════════════════════════
    const val CHECK_FAIL_REASON_GRIP_NOT_DETECTED: Byte = 0x01
    const val CHECK_FAIL_REASON_CV_ERROR: Byte          = 0x02
    const val CHECK_FAIL_REASON_GIMBAL_ERROR: Byte      = 0x03
    const val CHECK_FAIL_REASON_UNKNOWN: Byte           = 0xFF.toByte()

// ═══════════════════════════════════════════════════════
// ★ 建图模式指令 (0x60-0x63，Android → Jetson)
// ═══════════════════════════════════════════════════════
    const val CMD_MAPPING_SET_NAME: Byte = 0x60  // 设置地图名称
    const val CMD_MAPPING_START:    Byte = 0x61  // 启动雷达+建图
    const val CMD_MAPPING_SAVE_MAP: Byte = 0x62  // 保存地图
    const val CMD_MAPPING_STOP:     Byte = 0x63  // 停止雷达+建图
    const val CMD_LIST_MAPS:        Byte = 0x64  // 获取地图文件列表

    // ═══════════════════════════════════════════════════════
// ★ 采点模式指令 (0x65-0x6A，Android → Jetson)
// ═══════════════════════════════════════════════════════
    const val CMD_COLLECT_SET_MAP:     Byte = 0x65  // 设置定位地图
    const val CMD_COLLECT_SET_WP_NAME: Byte = 0x66  // 设置航点文件名
    const val CMD_COLLECT_START:       Byte = 0x67  // 启动雷达+定位+记录器
    const val CMD_COLLECT_GEN_2D:      Byte = 0x68  // 生成2D地图
    const val CMD_COLLECT_GEN_PIXEL:   Byte = 0x69  // 生成像素坐标
    const val CMD_COLLECT_STOP:        Byte = 0x6A  // 停止雷达+定位+记录器

    // ═══════════════════════════════════════════════════════
// ★ 巡航模式指令 (0x6B-0x6D，Android → Jetson)
// ═══════════════════════════════════════════════════════
    const val CMD_CRUISE_SET_MAP: Byte = 0x6B  // 设置定位地图
    const val CMD_CRUISE_SET_WP:  Byte = 0x6C  // 设置航线文件
    const val CMD_CRUISE_START:   Byte = 0x6D  // 触发 HTTP 起飞指令
    const val CMD_LIST_WAYPOINTS: Byte = 0x6E  // 获取航线文件列表
    const val CMD_CRUISE_SELECT_WP: Byte = 0x6F  // 选择航线（调用 airlineInfo API）
    const val CMD_CRUISE_SET_SERVER: Byte = 0x70  // 设置巡航服务器地址
    const val CMD_CRUISE_SET_GIMBAL_PITCH: Byte = 0x71  // 设置云台俯仰角

    // ═══════════════════════════════════════════════════════
// ★ 设置模式指令 (0x72-0x74，Android → Jetson)
// ═══════════════════════════════════════════════════════
    const val CMD_SETTINGS_UPDATE: Byte = 0x72  // 修改 HTTP 配置参数
    const val CMD_SETTINGS_GET: Byte = 0x73     // 获取 HTTP 配置参数
    const val CMD_SETTINGS_RESTART_HTTP: Byte = 0x74  // 重启 HTTP 服务

    // ═══════════════════════════════════════════════════════
// ★ 任务控制指令 (0x75-0x77，RC → Jetson，无载荷)
//   对应 Jetson 侧状态机事件：pause / resume / return
//   机载由 mission_control_node 接收，转 /mission/command
// ═══════════════════════════════════════════════════════
    const val CMD_PAUSE:  Byte = 0x75  // 暂停：巡航 → 暂停，悬停并保留航点索引
    const val CMD_RESUME: Byte = 0x76  // 继续：暂停 → 巡航，从原航点接着飞
    const val CMD_RETURN: Byte = 0x77  // 返航：暂停 → 返航，反向重放航点回到第一个点

    // ═══════════════════════════════════════════════════════
// ★ 航点到位事件 (0x79，Jetson → RC)
//   机载 waypoint_tracker 的 stop_arrived 经桥接层转成本帧，
//   遥控器收到后抓三帧图传画面，停录后随视频一起上传。
//   payload: [stopNumber:u16 LE][wpIndex:u16 LE][sequence:u32 LE][hasPitch:u8][pitch:f32 LE]
//   遥控器结束本次抓拍后回传 0x7A(sequence)，返航途中机载不发该帧。
// ═══════════════════════════════════════════════════════
    const val CMD_WP_ARRIVED: Byte = 0x79
    const val CMD_WP_ACTION_DONE: Byte = 0x7A
    const val CMD_AVOIDANCE_MODES: Byte = 0x7B
    const val CMD_LIDAR_RECORD: Byte = 0x7D
    const val CMD_CRUISE_SPEED_CONFIG: Byte = 0x7C
    const val WP_ARRIVED_PAYLOAD_LEN = 4

    // ═══════════════════════════════════════════════════════
// ★ 状态上报 (0x93，Jetson → RC)
//   payload: [state:1][wpIndex:1][wpTotal:1][reserved:1]
// ═══════════════════════════════════════════════════════
    const val CMD_MISSION_STATE: Byte = 0x93.toByte()
    const val MISSION_STATE_PAYLOAD_LEN = 4

    // ═══════════════════════════════════════════════════════
// ★ 响应指令 (0x90-0x92，Jetson → Android)
// ═══════════════════════════════════════════════════════
    const val CMD_FILE_LIST_RESPONSE:   Byte = 0x90.toByte()  // 地图文件列表响应（旧格式，无分页）
    const val CMD_FILE_LIST_RESPONSE_WP: Byte = 0x91.toByte()  // 航线文件列表响应（旧格式，无分页）
    const val CMD_RETURN_PREVIEW: Byte = 0x98.toByte() // display only
    const val CMD_RETURN_BUDGET: Byte = 0x97.toByte() // advisory on-board -> APP only
    const val CMD_OBSTACLE_NOTICE: Byte = 0x96.toByte() // on-board -> APP, display only
    const val CMD_SETTINGS_RESPONSE:     Byte = 0x92.toByte()  // 设置参数响应

    // ═══════════════════════════════════════════════════════
    // ★ 文件列表分页（0x64/0x6E 请求，0x94/0x95 回包）
    //   请求 payload: [offset:u16 LE]  —— 已收到的条数
    //   回包 payload: [offset:u16][next:u16][name\nname\n...]
    //   next == 0xFFFF 表示没有下一页
    //   请求不带 payload 时（老固件/老 App）仍回旧格式 0x90/0x91
    // ═══════════════════════════════════════════════════════
    const val CMD_FILE_LIST_PAGE:    Byte = 0x94.toByte()  // 地图文件列表（分页）
    const val CMD_FILE_LIST_PAGE_WP: Byte = 0x95.toByte()  // 航线文件列表（分页）
    const val FILE_LIST_PAGE_HEADER_LEN = 4
    const val FILE_LIST_NO_MORE = 0xFFFF
    /**
     * 机载状态机状态码。
     *
     * 必须与 indooruav_core/include/indooruav_core/state_machine.h 的
     * `enum class State` 顺序严格一致，否则 RC 侧按钮置灰逻辑会错位。
     */
    object MissionState {
        const val UNKNOWN              = -1
        const val AWAIT                = 0
        const val CHECK_BEFORE_TAKEOFF = 1
        const val TAKE_OFF             = 2
        const val CRUISE               = 3
        const val DATA_COLLECTION      = 4
        const val PAUSED               = 5
        const val RETURN               = 6
        const val LAND                 = 7
        const val CHARGE               = 8

        fun name(state: Int): String = when (state) {
            AWAIT                -> "待机"
            CHECK_BEFORE_TAKEOFF -> "起飞前检查"
            TAKE_OFF             -> "起飞中"
            CRUISE               -> "巡航中"
            DATA_COLLECTION      -> "数据采集"
            PAUSED               -> "已暂停"
            RETURN               -> "返航中"
            LAND                 -> "降落中"
            CHARGE               -> "充电中"
            else                 -> "未知"
        }
    }

    // ── 载荷长度常量 ─────────────────────────────────────
    const val VEL_PAYLOAD_LEN               = 16
    const val GIMBAL_YAW_FOLLOW_PAYLOAD_LEN = 8
    const val GIMBAL_ANGLE_PAYLOAD_LEN      = 18
    const val CAM_MODE_PAYLOAD_LEN          = 1
    const val CAM_RECORD_PAYLOAD_LEN        = 1
    const val CAM_VIDEO_CFG_PAYLOAD_LEN     = 2
    const val CAM_ZOOM_PAYLOAD_LEN          = 8  // 1+1+1+1+4
    const val AUX_LIGHT_PAYLOAD_LEN         = 1
    // ─────────────────────────────────────────────────────
    //  解码
    // ─────────────────────────────────────────────────────

    fun decode(data: ByteArray): ParsedFrame {
        val invalid = ParsedFrame(valid = false)
        if (data.size < 4) return invalid
        if (data[0] != FRAME_HEADER) return invalid
        val payloadLen = data[2].toInt() and 0xFF
        if (data.size < 4 + payloadLen) return invalid
        var xor = 0
        for (i in 0 until 3 + payloadLen) xor = xor xor (data[i].toInt() and 0xFF)
        if (xor.toByte() != data[3 + payloadLen]) return invalid

        val payload = data.copyOfRange(3, 3 + payloadLen)
        return ParsedFrame(valid = true, cmd = data[1], payload = payload)
    }

    /**
     * 编码文件列表分页请求：payload = [offset:u16 LE]。
     *
     * 带这 2 字节 = 告诉机载"请按分页格式回"；机载按 offset 切片。
     * 老固件会忽略这 2 字节，仍回旧格式 0x90/0x91 —— 遥控器两条路径都支持。
     */
    fun encodeListRequest(cmd: Byte, offset: Int): ByteArray {
        val safe = offset.coerceIn(0, FileListPager.NO_MORE - 1)
        return encodePayload(cmd, byteArrayOf(
            (safe and 0xFF).toByte(),
            ((safe shr 8) and 0xFF).toByte()
        ))
    }

    /**
     * 解析文件列表分页回包（0x94 / 0x95）。
     * payload: [offset:u16][next:u16][name\nname\n...]
     */
    fun parseFileListPage(payload: ByteArray): FileListPagePayload? {
        if (payload.size < FILE_LIST_PAGE_HEADER_LEN) return null
        val offset = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        val next = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        val text = String(
            payload,
            FILE_LIST_PAGE_HEADER_LEN,
            payload.size - FILE_LIST_PAGE_HEADER_LEN,
            Charsets.UTF_8
        )
        val names = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        return FileListPagePayload(offset = offset, nextOffset = next, names = names)
    }

    fun parseVelPayload(payload: ByteArray): VelPayload? {
        if (payload.size < VEL_PAYLOAD_LEN) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return VelPayload(
            vx      = bb.float,
            vy      = bb.float,
            vz      = bb.float,
            yawRate = bb.float
        )
    }

    fun parseGimbalYawFollowPayload(payload: ByteArray): GimbalYawFollowPayload? {
        if (payload.size < GIMBAL_YAW_FOLLOW_PAYLOAD_LEN) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return GimbalYawFollowPayload(pitch = bb.float, roll = bb.float)
    }

    fun parseGimbalAnglePayload(payload: ByteArray): GimbalAnglePayload? {
        if (payload.size < GIMBAL_ANGLE_PAYLOAD_LEN) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val mode = bb.get()
        bb.get()  // reserved
        return GimbalAnglePayload(
            mode     = mode,
            pitch    = bb.float,
            roll     = bb.float,
            yaw      = bb.float,
            duration = bb.float
        )
    }

    fun parseCamModePayload(payload: ByteArray): CamModePayload? {
        if (payload.size < CAM_MODE_PAYLOAD_LEN) return null
        return CamModePayload(mode = payload[0])
    }

    fun parseCamRecordPayload(payload: ByteArray): CamRecordPayload? {
        if (payload.size < CAM_RECORD_PAYLOAD_LEN) return null
        return CamRecordPayload(action = payload[0])
    }

    fun parseCamVideoCfgPayload(payload: ByteArray): CamVideoCfgPayload? {
        if (payload.size < CAM_VIDEO_CFG_PAYLOAD_LEN) return null
        return CamVideoCfgPayload(resolution = payload[0], frameRate = payload[1])
    }

    fun parseCamZoomPayload(payload: ByteArray): CamZoomPayload? {
        if (payload.size < CAM_ZOOM_PAYLOAD_LEN) return null
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val lens   = bb.get()
        val action = bb.get()
        bb.get(); bb.get()  // reserved0, reserved1
        val ratio  = bb.float
        return CamZoomPayload(lens = lens, action = action, ratio = ratio)
    }
    fun parseAuxLightPayload(payload: ByteArray): AuxLightPayload? {
        if (payload.size < AUX_LIGHT_PAYLOAD_LEN) return null
        return AuxLightPayload(mode = payload[0])
    }

    /**
     * 解析机载状态上报 (0x93)。
     * payload: [state:1][wpIndex:1][wpTotal:1][reserved:1]
     */
    fun parseMissionStatePayload(payload: ByteArray): MissionStatePayload? {
        if (payload.size < MISSION_STATE_PAYLOAD_LEN) return null
        val rawState = payload[0].toInt() and 0xFF
        return MissionStatePayload(
            // 0xFF 表示机载还没收到过状态机状态（桥接层刚起来），映射成 UNKNOWN
            // 这样 RC 侧会放开三个按键，而不是当成"待机"全部置灰
            state   = if (rawState == 0xFF) MissionState.UNKNOWN else rawState,
            wpIndex = payload[1].toInt() and 0xFF,
            wpTotal = payload[2].toInt() and 0xFF
        )
    }

    /**
     * 解析航点到位事件 (0x79)。
     * payload: [stopNumber:u16 LE][wpIndex:u16 LE]，旧格式；新格式另附 sequence、hasPitch、pitch。
     *
     * stopNumber 是机载航点表里该点的停留编号（从 1 开始，0 表示不是停留点），
     * 机载只在真正需要停留的航点发这一帧，所以收到就该抓图。
     */
    fun parseWpArrivedPayload(payload: ByteArray): WpArrivedPayload? {
        if (payload.size < WP_ARRIVED_PAYLOAD_LEN) return null
        val stopNumber = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        val wpIndex = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        if (stopNumber <= 0) return null
        if (payload.size == WP_ARRIVED_PAYLOAD_LEN) return WpArrivedPayload(stopNumber, wpIndex)
        if (payload.size != 13) return null
        val bytes = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val sequence = bytes.getInt(4)
        val target = if (payload[8].toInt() != 0) bytes.getFloat(9) else null
        if (target != null && !target.isFinite()) return null
        return WpArrivedPayload(stopNumber, wpIndex, sequence, target)
    }

    fun encodeRecordWaypoint(pitch: Float): ByteArray = encodePayload(
        CMD_RECORD_WAYPOINT,
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(pitch).array()
    )

    fun encodeMarkedWaypoint(marker: Int, pitch: Float?): ByteArray {
        require(marker == 1 || marker == 2) { "Unknown waypoint marker" }
        require(pitch == null || pitch.isFinite()) { "Invalid gimbal pitch" }
        val payload = ByteBuffer.allocate(if (pitch == null) 1 else 5).order(ByteOrder.LITTLE_ENDIAN)
            .put(marker.toByte())
        if (pitch != null) payload.putFloat(pitch)
        return encodePayload(CMD_RECORD_WAYPOINT, payload.array())
    }

    private fun validAvoidanceModes(value: String): Boolean =
        value.length == 3 && value[0] in '0'..'2' && value[1] in '0'..'2' && value[2] in '0'..'1'

    fun encodeAvoidanceModes(value: String): ByteArray {
        require(validAvoidanceModes(value)) { "Invalid avoidance modes" }
        return encodePayload(CMD_AVOIDANCE_MODES, value.toByteArray(Charsets.US_ASCII))
    }

    fun parseAvoidanceModesResponse(raw: String): String? {
        if (!raw.startsWith("avoidance_modes=")) return null
        return raw.removePrefix("avoidance_modes=").takeIf(::validAvoidanceModes)
    }

    fun encodeCruisePitchPolicy(override: Boolean, pitch: Float): ByteArray = encodePayload(
        CMD_CRUISE_PITCH_POLICY,
        ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
            .put(if (override) 1 else 0).putFloat(pitch).array()
    )

    fun encodeWaypointActionDone(sequence: Int): ByteArray = encodePayload(
        CMD_WP_ACTION_DONE,
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sequence).array()
    )

    /**
     * 编码带载荷帧 → [0xAA | cmd | payload.len | payload... | XOR]
     * 与 Jetson 侧 drone_comm::encode_payload 字节级一致。
     */
    fun encodeLidarRecord(id: Long, action: String): ByteArray {
        val bytes = "$id|$action".toByteArray(Charsets.UTF_8)
        require(bytes.size <= 251)
        return encodePayload(CMD_LIDAR_RECORD, bytes)
    }

    fun encodePayload(cmd: Byte, payload: ByteArray): ByteArray {
        val buf = ByteArray(4 + payload.size)
        buf[0] = FRAME_HEADER
        buf[1] = cmd
        buf[2] = payload.size.toByte()
        System.arraycopy(payload, 0, buf, 3, payload.size)
        var xor = 0
        for (i in 0 until buf.size - 1) {
            xor = xor xor buf[i].toInt()
        }
        buf[buf.size - 1] = xor.toByte()
        return buf
    }

    // ─────────────────────────────────────────────────────
    //  编码 (ACK 回包)
    // ─────────────────────────────────────────────────────
    fun encodeAck(ackedCmd: Byte, status: Byte): ByteArray {
        val payload = byteArrayOf(ackedCmd, status)
        return encodeFrame(CMD_ACK, payload)
    }

    /**
     * 编码无载荷帧 (len=0)。
     * 用于发送完成通知帧，如 CMD_ACK_TAKEOFF_COMPLETE / _LAND_COMPLETE / _HOVER_COMPLETE。
     */
    fun encodeSimple(cmd: Byte): ByteArray = encodeFrame(cmd, ByteArray(0))

    private fun encodeFrame(cmd: Byte, payload: ByteArray = ByteArray(0)): ByteArray {
        val len = payload.size
        val frame = ByteArray(4 + len)
        frame[0] = FRAME_HEADER
        frame[1] = cmd
        frame[2] = len.toByte()
        payload.copyInto(frame, destinationOffset = 3)
        var xor = 0
        for (i in 0 until 3 + len) xor = xor xor (frame[i].toInt() and 0xFF)
        frame[3 + len] = xor.toByte()
        return frame
    }

    // ─────────────────────────────────────────────────────
    //  数据类
    // ─────────────────────────────────────────────────────

    data class ParsedFrame(
        val valid:   Boolean = false,
        val cmd:     Byte    = 0,
        val payload: ByteArray = ByteArray(0)
    )

    /**
     * 速度 (DJI 机体系 BODY + VELOCITY)
     *   vx      : 前向 m/s  (正 = 前)
     *   vy      : 右向 m/s  (正 = 右)
     *   vz      : 上向 m/s  (正 = 上)
     *   yawRate : 右转 deg/s (正 = 顺时针俯视)
     */
    data class VelPayload(
        val vx: Float, val vy: Float, val vz: Float, val yawRate: Float
    )

    data class GimbalYawFollowPayload(val pitch: Float, val roll: Float)

    data class GimbalAnglePayload(
        val mode:     Byte,
        val pitch:    Float,
        val roll:     Float,
        val yaw:      Float,
        val duration: Float
    ) {
        val isRelative: Boolean get() = mode == GIMBAL_MODE_RELATIVE
    }

    /** 相机工作模式 */
    data class CamModePayload(val mode: Byte) {
        val isPhoto: Boolean get() = mode == CAM_MODE_PHOTO
        val isVideo: Boolean get() = mode == CAM_MODE_VIDEO
    }

    /** 录像控制 */
    data class CamRecordPayload(val action: Byte) {
        val isStart: Boolean get() = action == CAM_RECORD_START
        val isStop:  Boolean get() = action == CAM_RECORD_STOP
    }

    /** 录像配置 (分辨率+帧率) */
    data class CamVideoCfgPayload(val resolution: Byte, val frameRate: Byte)

    /**
     * 变焦 / 镜头切换
     *   lens   : CAM_LENS_WIDE / ZOOM / INFRARED
     *   action : CAM_ZOOM_SWITCH_ONLY / SWITCH_AND_SET
     *   ratio  : 当 action=SWITCH_AND_SET 且 lens=ZOOM 时生效
     */
    data class CamZoomPayload(
        val lens:   Byte,
        val action: Byte,
        val ratio:  Float
    ) {
        val shouldSetRatio: Boolean get() = action == CAM_ZOOM_SWITCH_AND_SET
    }
    /** 下视补光灯 */
    data class AuxLightPayload(val mode: Byte) {
        val isOff:  Boolean get() = mode == AUX_LIGHT_OFF
        val isOn:   Boolean get() = mode == AUX_LIGHT_ON
        val isAuto: Boolean get() = mode == AUX_LIGHT_AUTO
    }

    /** 航点到位事件：停留点编号 + 航点索引 */
    data class WpArrivedPayload(
        val stopNumber: Int,
        val wpIndex: Int,
        val sequence: Int = 0,
        val targetPitch: Float? = null
    )

    /** 机载状态上报：状态码 + 当前航点索引/总数 */
    data class MissionStatePayload(
        val state:   Int,
        val wpIndex: Int,
        val wpTotal: Int
    ) {
        val stateName: String get() = MissionState.name(state)
        val progressText: String
            get() = if (wpTotal > 0) "$wpIndex/$wpTotal" else "-"
    }

    /** 文件列表分页：本页起始索引、下一页索引、本页文件名 */
    data class FileListPagePayload(
        val offset:     Int,
        val nextOffset: Int,
        val names:      List<String>
    ) {
        val isLastPage: Boolean get() = nextOffset == FILE_LIST_NO_MORE
    }

}
