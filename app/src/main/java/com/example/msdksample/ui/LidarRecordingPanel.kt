package com.example.msdksample.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.example.msdksample.LidarRecording
import com.example.msdksample.ModeController
import com.example.msdksample.R

class LidarRecordingPanel(root: View, private val mode: ModeController) {
    private val name = root.findViewById<EditText>(R.id.etLidarName)
    private val button = root.findViewById<Button>(R.id.btnLidarRecord)
    private val status = root.findViewById<TextView>(R.id.tvLidarStatus)
    private val handler = Handler(Looper.getMainLooper())
    private var pending = -1L
    private var current: LidarRecording? = null
    // 通用 ACK 没有请求编号，只用来诊断超时，录制状态以匹配编号的 bag= 回包为准。
    private var ack: Boolean? = null
    private val timeout = Runnable { showFailure(LidarRecording.timeoutMessage(ack)) }

    private fun showFailure(message: String) {
        handler.removeCallbacksAndMessages(null)
        pending = -1L
        current = null
        name.isEnabled = false
        button.isEnabled = true
        button.text = "重新查询"
        status.text = message
    }

    init {
        mode.onLidarAck = { if (pending >= 0) ack = it }
        mode.onLidarResponse = { raw ->
            LidarRecording.parse(raw, pending)?.let { render(it) }
        }
        button.setOnClickListener {
            when {
                current == null -> request("status")
                current?.editable == false -> request("stop")
                else -> {
                    val value = name.text.toString().trim()
                    if (value.toByteArray().size > 120) name.error = "文件名最多 120 字节"
                    else request("start|$value")
                }
            }
        }
        request("status")
    }

    private fun request(action: String) {
        handler.removeCallbacksAndMessages(null)
        ack = null
        val id = SystemClock.elapsedRealtimeNanos()
        pending = id
        if (action != "status" || current == null) {
            name.isEnabled = false
            button.isEnabled = false
            status.text = when (action) {
                "status" -> "正在查询录制状态…"
                "stop" -> "正在保存雷达数据…"
                else -> "正在启动录制…"
            }
        }
        handler.postDelayed(timeout, 8000)
        mode.sendLidarRequest(id, action) { reason ->
            if (pending == id) showFailure("录制请求发送失败 · $reason")
        }
    }

    private fun render(result: LidarRecording) {
        handler.removeCallbacksAndMessages(null)
        pending = -1L
        current = result
        name.isEnabled = result.editable
        button.isEnabled = result.state != "stopping"
        button.text = when {
            result.editable -> "开始记录雷达数据"
            result.state == "stopping" -> "正在保存…"
            else -> "停止记录雷达数据"
        }
        val file = result.detail
        status.text = when (result.state) {
            "starting" -> "正在启动 · $file"
            "recording" -> "录制中 · $file"
            "stopping" -> "正在保存 · $file"
            "saved" -> "已保存至机载端 bags/$file"
            "error" -> "录制失败 · $file"
            else -> "雷达和 IMU · 保存至机载端 bags/"
        }
        if (!result.editable) {
            handler.postDelayed({ request("status") }, if (result.state == "recording") 5000L else 1000L)
        }
    }

    fun close() {
        handler.removeCallbacksAndMessages(null)
        pending = -1L
        mode.onLidarAck = null
        mode.onLidarResponse = null
    }
}
