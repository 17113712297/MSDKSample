package com.example.msdksample.ui

import com.example.msdksample.ReturnBudgetState
import com.example.msdksample.ReturnBudgetState.Kind
import java.util.Locale

internal class ReturnDialogContent(d: ReturnBudgetState.Decision, preview: Boolean) {
    val title = (if (preview) "【模拟】" else "") + when (d.kind) {
        Kind.SUFFICIENT -> "预计电量充足"
        Kind.INSUFFICIENT -> "预计电量不足以返航"
        Kind.UNKNOWN -> "无法可靠估算电量"
        Kind.PROTECTED -> "飞控低电量保护提示"
    }
    val confirm = d.needsConfirmation && (!preview || d.kind != Kind.SUFFICIENT)
    val highlightNeeded = d.kind == Kind.INSUFFICIENT
    val progress = metres(d.route?.progressMm)
    val returnDistance = metres(d.route?.returnMm)
    val consumed = d.consumedPct?.let { "$it%" } ?: "--"
    val needed = d.neededPct?.let { "${it.toInt()}%" } ?: "--"

    private fun metres(mm: Long?) = mm?.let { String.format(Locale.CHINA, "%.1f m", it / 1000.0) } ?: "--"
}
