package com.example.msdksample.ui

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.example.msdksample.CruiseSpeedState
import com.example.msdksample.ModeController

/** Bound only to the cruise dialog, never issues a flight command or writes on drag. */
class CruiseSpeedPanel(private val host: LinearLayout, private val mode: ModeController) {
    private val state = CruiseSpeedState()
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { state.timeout(); render() }
    private val ctx = host.context
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val status = label()
    private val read = Button(ctx)
    private val labels = mutableListOf<TextView>()
    private val sliders = mutableListOf<SeekBar>()
    private val saves = mutableListOf<Button>()
    private fun label() = TextView(ctx).apply { setTextColor(Color.WHITE) }
    private val receiver: (String) -> Unit = { raw ->
        if (state.receive(raw)) { handler.removeCallbacks(timeout); render() }
    }
    init {
        host.addView(Button(ctx).apply {
            text = "调整巡航速度"
            setOnClickListener { body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        })
        host.addView(body)
        read.text = "读取当前配置"
        read.setOnClickListener { send(state.read()) }
        body.addView(read)
        CruiseSpeedState.fields.forEachIndexed { row, field ->
            val title = label(); labels += title; body.addView(title)
            val group = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            body.addView(group)
            val slider = SeekBar(ctx).apply {
                max = field.last
                contentDescription = field.label
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                        if (fromUser) { state.move(row, progress); render() }
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                })
            }
            sliders += slider; group.addView(slider, LinearLayout.LayoutParams(0, -2, 1f))
            val button = Button(ctx).apply {
                text = "确定"
                contentDescription = "确定" + field.label
                setOnClickListener { send(state.save(row)) }
            }
            saves += button; group.addView(button)
        }
        body.addView(status)
        mode.onCruiseSpeedResponse = receiver
        render()
    }
    private fun send(request: String?) {
        if (request == null) return
        render()
        handler.removeCallbacks(timeout); handler.postDelayed(timeout, 5000L)
        mode.sendCruiseSpeedRequest(request)
    }
    private fun render() {
        val valid = state.confirmed && !state.busy
        val saved = state.saved
        CruiseSpeedState.fields.forEachIndexed { i, field ->
            val stored = saved?.get(i)?.let(field::value) ?: "—"
            val draft = if (saved == null) "—" else field.value(state.drafts[i])
            val caption = if (state.confirmed || saved == null) "已保存" else "上次回读"
            labels[i].text = field.label + "（" + field.unit + "）  " + caption + "：" + stored + "  待设：" + draft
            sliders[i].progress = state.drafts[i]
            sliders[i].isEnabled = valid
            saves[i].isEnabled = valid && saved?.get(i) != state.drafts[i]
        }
        read.isEnabled = !state.busy
        status.text = state.message
    }
    fun close() {
        handler.removeCallbacks(timeout)
        if (mode.onCruiseSpeedResponse === receiver) mode.onCruiseSpeedResponse = null
    }
}
