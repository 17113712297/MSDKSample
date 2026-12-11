package com.example.msdksample.transfer

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 定时清理媒体文件。
 *
 * 用户在工具面板设定“自当前时间起每隔 N 天清一次”，
 * 到点后直接复用 [VideoTransferManager.clearAllMediaFiles] 的删除流程
 * （清 SD 卡 + 遥控器本地 + 待补传副本），不另写一套删除逻辑。
 *
 * 几个必须的处理：
 * - 配置落盘，App 重启后按保存的下次执行时间继续，不丢任务；
 * - 录像中或媒体任务占用时**不硬删**，延后 30 分钟再试，避免打断当前作业；
 * - 清理失败（相机未连接等）同样延后 30 分钟，不会把失败的这次当成“已完成”；
 * - 清理成功才排下一个周期，下次执行时间始终以真实完成时间为基准。
 */
class MediaAutoClearScheduler(
    context: Context,
    /** 执行清理，回传 (是否成功, 说明) */
    private val clearRunner: (completion: (Boolean, String) -> Unit) -> Unit,
    /** 是否有媒体传输/补传正在占用媒体管理器 */
    private val mediaBusyProvider: () -> Boolean,
    /** 当前是否正在录像 */
    private val recordingProvider: () -> Boolean,
    /** 状态变化回调，可能来自后台线程 */
    private val onStatus: (String) -> Unit
) {

    companion object {
        private const val TAG = "AutoClear"
        private const val PREFS_NAME = "auto_clear_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_DAYS = "interval_days"
        private const val KEY_NEXT_RUN_AT = "next_run_at"

        const val MIN_INTERVAL_DAYS = 1
        const val MAX_INTERVAL_DAYS = 365

        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val CHECK_PERIOD_MS = 30_000L
        /** 录像中/媒体忙碌/清理失败时的重试间隔 */
        private const val RETRY_DELAY_MS = 30L * 60_000L
        private val DISPLAY_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "auto-clear").apply { isDaemon = true }
    }
    private val executing = AtomicBoolean(false)
    private var started = false

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun intervalDays(): Int =
        prefs.getInt(KEY_INTERVAL_DAYS, 0).coerceIn(0, MAX_INTERVAL_DAYS)

    fun nextRunAt(): Long = prefs.getLong(KEY_NEXT_RUN_AT, 0L)

    /** 面板上常驻显示的一行状态 */
    fun statusText(): String {
        if (!isEnabled()) return "未启用"
        val next = nextRunAt()
        if (next <= 0L) return "已启用，等待排程"
        val remainDays = ((next - System.currentTimeMillis()) / DAY_MS).coerceAtLeast(0L)
        return "每 ${intervalDays()} 天清理一次 · 下次 ${formatTime(next)}（约 $remainDays 天后）"
    }

    /** 设定间隔并立即排下一次执行时间（从现在起算） */
    fun schedule(days: Int): Boolean {
        val interval = days.coerceIn(MIN_INTERVAL_DAYS, MAX_INTERVAL_DAYS)
        val next = System.currentTimeMillis() + interval * DAY_MS
        prefs.edit()
            .putBoolean(KEY_ENABLED, true)
            .putInt(KEY_INTERVAL_DAYS, interval)
            .putLong(KEY_NEXT_RUN_AT, next)
            .apply()
        Log.i(TAG, "定时清理已启用: 每 $interval 天, 下次 $next (${formatTime(next)})")
        onStatus("定时清理已启用：每 $interval 天一次，下次 ${formatTime(next)}")
        start()
        return true
    }

    fun cancel() {
        prefs.edit()
            .putBoolean(KEY_ENABLED, false)
            .putLong(KEY_NEXT_RUN_AT, 0L)
            .apply()
        Log.i(TAG, "定时清理已取消")
        onStatus("定时清理已取消")
    }

    /** App 启动时调用；没有启用就什么都不做 */
    fun start() {
        if (started || executor.isShutdown || !isEnabled()) return
        started = true
        executor.scheduleWithFixedDelay(
            { runCatching { checkDue() }.onFailure { Log.w(TAG, "定时清理检查异常: ${it.message}") } },
            CHECK_PERIOD_MS,
            CHECK_PERIOD_MS,
            TimeUnit.MILLISECONDS
        )
        Log.i(TAG, "定时清理开始监听，下次 ${formatTime(nextRunAt())}")
    }

    fun release() {
        started = false
        executor.shutdownNow()
    }

    private fun checkDue() {
        if (!isEnabled()) {
            return
        }
        val next = nextRunAt()
        if (next <= 0L || System.currentTimeMillis() < next) {
            return
        }
        if (recordingProvider()) {
            postpone("正在录像，定时清理延后 30 分钟")
            return
        }
        if (mediaBusyProvider()) {
            postpone("媒体任务进行中，定时清理延后 30 分钟")
            return
        }
        if (!executing.compareAndSet(false, true)) {
            return
        }

        Log.i(TAG, "定时清理到点，开始执行")
        onStatus("定时清理开始，正在删除媒体文件")
        runCatching {
            clearRunner { success, summary ->
                executing.set(false)
                if (success) {
                    val interval = intervalDays().coerceAtLeast(MIN_INTERVAL_DAYS)
                    val nextAt = System.currentTimeMillis() + interval * DAY_MS
                    prefs.edit().putLong(KEY_NEXT_RUN_AT, nextAt).apply()
                    Log.i(TAG, "定时清理完成: $summary, 下次 $nextAt (${formatTime(nextAt)})")
                    onStatus("定时清理完成：$summary；下次 ${formatTime(nextAt)}")
                } else {
                    Log.w(TAG, "定时清理失败: $summary")
                    postpone("定时清理失败（$summary），30 分钟后再试")
                }
            }
        }.onFailure { error ->
            executing.set(false)
            postpone("定时清理异常（${error.message ?: "未知异常"}），30 分钟后再试")
        }
    }

    private fun postpone(reason: String) {
        val retryAt = System.currentTimeMillis() + RETRY_DELAY_MS
        prefs.edit().putLong(KEY_NEXT_RUN_AT, retryAt).apply()
        Log.i(TAG, "$reason, 新执行时间 ${formatTime(retryAt)}")
        onStatus("$reason（${formatTime(retryAt)} 再试）")
    }

    private fun formatTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return "--"
        return synchronized(DISPLAY_FORMAT) { DISPLAY_FORMAT.format(Date(timestampMs)) }
    }
}
