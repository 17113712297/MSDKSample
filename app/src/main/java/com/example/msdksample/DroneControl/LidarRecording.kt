package com.example.msdksample

data class LidarRecording(val state: String, val detail: String) {
    val editable get() = state == "idle" || state == "saved" || state == "error"

    companion object {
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
