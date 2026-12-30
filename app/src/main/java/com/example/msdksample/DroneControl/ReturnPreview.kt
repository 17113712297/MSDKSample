package com.example.msdksample

import com.example.msdksample.ReturnBudgetState.Kind
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Display samples only. Never feed these values into live telemetry. */
class ReturnPreview private constructor(private val sample: ReturnBudgetState.Decision?) {
    fun decision() = sample

    companion object {
        private fun route(total: Long, progress: Long) = ReturnBudgetState.Route(
            ReturnBudgetState.Scope("preview", 1, 1), 1, 3, total, progress, progress)

        private val example = route(100_000, 60_000)
        val SUFFICIENT = ReturnPreview(ReturnBudgetState.batteryDecision(example, 80, 65))
        val INSUFFICIENT = ReturnPreview(ReturnBudgetState.batteryDecision(example, 80, 40))
        val UNKNOWN = ReturnPreview(ReturnBudgetState.batteryDecision(example, null, 60))
        val PROTECTED = ReturnPreview(ReturnBudgetState.Decision(Kind.PROTECTED, example, 15, 80))
        val RETURNING = ReturnPreview(null)
        private val presets = listOf(SUFFICIENT, INSUFFICIENT, UNKNOWN, PROTECTED, RETURNING)

        fun parse(payload: ByteArray): ReturnPreview? {
            if (payload.size == 1) return presets.getOrNull(payload[0].toInt() - 1)
            if (payload.size != 11 || payload[0].toInt() != 6) return null
            val start = payload[1].toInt()
            val current = payload[2].toInt()
            val data = ByteBuffer.wrap(payload, 3, 8).order(ByteOrder.LITTLE_ENDIAN)
            val total = data.int.toLong()
            val progress = data.int.toLong()
            if (start !in 1..100 || current !in 0..start ||
                total !in 0L..1_000_000_000L || progress !in 0L..total) return null
            return ReturnPreview(ReturnBudgetState.batteryDecision(route(total, progress), start, current))
        }

        fun allowed(flying: Boolean?, motors: Boolean?) = flying == false && motors == false
    }
}
