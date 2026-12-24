package com.example.msdksample.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/** Single non-modal in-app popup; never touches mission state or blocks operator controls. Main thread only. */
object ObstacleNoticeFeed {
    val state=ObstacleNoticeState()
    var changed: (() -> Unit)?=null
    fun receive(payload: ByteArray) {
        if (state.accept(payload,SystemClock.elapsedRealtime())) changed?.invoke()
    }
    fun disconnected() { state.unknown(); changed?.invoke() }
}

class ObstacleNoticePopup(private val activity: Activity) {
    private val handler=Handler(Looper.getMainLooper())
    private var label: TextView?=null
    private val renderCallback: () -> Unit = { render() }
    private val tick=object:Runnable {
        override fun run() { render(); handler.postDelayed(this,600L) }
    }
    fun showWhileForeground() {
        ObstacleNoticeFeed.changed=renderCallback
        handler.removeCallbacks(tick); tick.run()
    }
    fun hideWhileBackground() {
        handler.removeCallbacks(tick)
        if (ObstacleNoticeFeed.changed === renderCallback) ObstacleNoticeFeed.changed=null
        remove()
    }
    private fun remove() {
        label?.let { (it.parent as? FrameLayout)?.removeView(it) }
        label=null
    }
    private fun render() {
        val model=ObstacleNoticeFeed.state
        model.expire(SystemClock.elapsedRealtime())
        val text=when(model.visible) {
            1 -> "检测到障碍物，正在绕行"
            2 -> "检测到障碍物，正在暂停"
            3 -> "绕行失败，正在暂停"
            0 -> "障碍状态未知，等待机载更新"
            else -> { remove(); return }
        }
        val root=activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val density=activity.resources.displayMetrics.density
        fun dp(v:Int)=(v*density+0.5f).toInt()
        val view=label ?: TextView(activity).also {
            it.isFocusable=false; it.isClickable=false
            it.accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
            it.setTextColor(Color.WHITE); it.textSize=17f
            it.setPadding(dp(16),dp(10),dp(16),dp(10)); it.elevation=dp(12).toFloat()
            it.background=GradientDrawable().apply { setColor(0xEE633715.toInt()); cornerRadius=dp(8).toFloat() }
            root.addView(it,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin=dp(54) })
            label=it
        }
        if (view.text.toString()!=text) view.text=text
    }
}
