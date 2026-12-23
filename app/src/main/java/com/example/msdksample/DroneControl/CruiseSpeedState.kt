package com.example.msdksample

import java.math.BigDecimal
import java.util.UUID

/** Pure UI state. Only the matching file response counts as a readback. */
class CruiseSpeedState {
    data class Field(val key: String, val label: String, val unit: String, val quantum: String, val last: Int = 19) {
        private val step = BigDecimal(quantum)
        fun value(index: Int): String = step.multiply(BigDecimal.valueOf((index + 1).toLong())).stripTrailingZeros().toPlainString()
        fun index(text: String): Int? {
            if (!Regex("(?:0|[1-9][0-9]{0,2})(?:\\.[0-9]{1,6})?").matches(text)) return null
            val n = text.toBigDecimalOrNull() ?: return null
            return (0..last).firstOrNull { n.compareTo(BigDecimal(value(it))) == 0 }
        }
    }
    companion object {
        val fields = listOf(Field("xy_speed_mps","水平合速度","m/s","0.1"),
            Field("z_speed_mps","垂直速度","m/s","0.05"), Field("yaw_speed_dps","偏航角速度","°/s","2"))
    }
    var saved: List<Int>? = null
        private set
    val drafts = MutableList(fields.size) { 0 }
    private var token: String? = null
    private var editing: Int? = null
    var confirmed = false
        private set
    val busy get() = token != null
    var message = "尚未读取机载配置。"
        private set
    fun move(row: Int, index: Int) {
        if (!busy && confirmed && row in fields.indices && index in 0..fields[row].last) drafts[row] = index
    }
    private fun begin(row: Int?): String? {
        if (busy) return null
        editing = row
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        token = id
        message = if (row == null) "正在读取配置文件…" else "正在保存并等待文件回读…"
        return id
    }
    fun read(): String? = begin(null)?.let { it + "|read" }
    fun save(row: Int): String? {
        if (!confirmed || row !in fields.indices || drafts[row] == saved?.get(row)) return null
        val id = begin(row) ?: return null
        return listOf(id, "set", fields[row].key, fields[row].value(drafts[row])).joinToString("|")
    }
    private fun failed(text: String) {
        token = null; editing = null; confirmed = false; message = text
    }
    fun timeout() {
        if (busy) failed("未收到机载文件回读，结果未确认。请检查连接或两端版本，再重新读取。")
    }
    fun receive(raw: String): Boolean {
        if (!raw.startsWith("cruise_speeds=") || !busy) return false
        val p = raw.removePrefix("cruise_speeds=").split('|')
        if (p.firstOrNull() != token) return false
        val values = if (p.size == 5 && p[1] == "ok")
            fields.mapIndexed { i, field -> field.index(p[i+2]) } else emptyList()
        val row = editing
        if (values.size != fields.size || values.any { it == null } ||
            (row != null && values[row] != drafts[row])) {
            failed("机载配置未确认或回读不符。请重新读取。"); return true
        }
        val actual = values.filterNotNull()
        val previous = saved
        fields.indices.forEach { i ->
            if (row == null || row == i || previous == null || drafts[i] == previous[i]) drafts[i] = actual[i]
        }
        saved = actual; token = null; editing = null; confirmed = true
        message = if (row == null) "已从机载配置文件读取。" else "该项已写入并回读确认。跟踪器重新加载后采用；未改变当前巡航。"
        return true
    }
}
