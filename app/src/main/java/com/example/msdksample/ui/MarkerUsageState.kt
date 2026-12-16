package com.example.msdksample.ui

/**
 * 一轮采点内车顶起点/终点的使用状态：各只记录一次，且终点必须在起点之后。
 * 由 Activity 持有，主画面快捷面板与采点配置弹窗共用同一份，避免两套 UI 各自计数不同步。
 */
class MarkerUsageState {
    var startUsed = false
        private set
    var endUsed = false
        private set

    /** 起点未用过才可记录。 */
    val startAllowed: Boolean get() = !startUsed

    /** 起点已记录且终点未记录时才可记录。 */
    val endAllowed: Boolean get() = startUsed && !endUsed

    fun markStart(): Boolean {
        if (!startAllowed) return false
        startUsed = true
        return true
    }

    fun markEnd(): Boolean {
        if (!endAllowed) return false
        endUsed = true
        return true
    }

    /** 新一轮采点开始时复位。 */
    fun reset() {
        startUsed = false
        endUsed = false
    }
}
