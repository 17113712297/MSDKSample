package com.example.msdksample.ui

import android.app.Activity
import android.media.MediaPlayer
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.msdksample.R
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
    private var banner: View? = null
    private var player: MediaPlayer? = null
    private var displayed: ObstacleNoticeState.AlertKey? = null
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
        player?.release()
        player = null
        displayed = null
        banner?.let { (it.parent as? FrameLayout)?.removeView(it) }
        banner = null
    }

    private fun playAlert(sound: Int) {
        player?.release()
        player = null
        try {
            val next = MediaPlayer.create(activity, sound) ?: return
            player = next
            next.setOnCompletionListener {
                if (player === it) {
                    player = null
                    it.release()
                }
            }
            next.start()
        } catch (e: RuntimeException) {
            player?.release()
            player = null
            Log.w("ObstacleNotice", "无法播放障碍物警报", e)
        }
    }

    private fun render() {
        val model = ObstacleNoticeFeed.state
        model.expire(SystemClock.elapsedRealtime())
        val key = model.alertKey ?: return remove()
        if (displayed == key) return
        val (text, sound) = when (key.code) {
            1 -> "遇到障碍物，正在绕行" to R.raw.obstacle_detour
            2 -> "遇到障碍物，正在暂停" to R.raw.obstacle_pause
            3 -> "绕行失败，正在暂停" to R.raw.obstacle_failed
            0 -> "障碍状态未知，等待机载更新" to R.raw.obstacle_unknown
            else -> return remove()
        }
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        val view = banner ?: activity.layoutInflater.inflate(R.layout.popup_obstacle_notice, root, false).also {
            root.addView(it)
            banner = it
        }
        view.findViewById<TextView>(R.id.obstacleNoticeText).text = text
        displayed = key
        playAlert(sound)
    }
}
