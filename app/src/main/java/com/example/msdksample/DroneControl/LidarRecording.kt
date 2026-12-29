package com.example.msdksample

data class LidarRecording(val state: String, val detail: String) {
    val editable get() = state == "idle" || state == "saved" || state == "error"

    companion object {
        fun timeoutMessage(ack: Boolean?) = when (ack) {
            null -> "机载端未回应录制指令 0x7D，请检查通信及实物控制节点版本"
            false -> "机载端拒绝录制请求，请检查模式管理服务是否启动并支持录制"
            true -> "机载端已应答，但缺少录制状态，请重新查询"
        }

        fun parse(raw: String, request: Long): LidarRecording? {
            val parts = raw.split('|', limit = 3)
            if (parts.size != 3 || parts[0] != "bag=$request") return null
            val state = parts[1]
            if (state !in listOf("idle", "starting", "recording", "stopping", "saved", "error")) return null
            if (state != "idle" && parts[2].isBlank()) return null
            return LidarRecording(state, parts[2])
        }
    }
}
