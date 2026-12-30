package com.example.msdksample

import com.example.msdksample.ReturnBudgetState.Kind

/** Display samples only. Never feed these values into live telemetry. */
enum class ReturnPreview(val code: Int) {
    SUFFICIENT(1), INSUFFICIENT(2), UNKNOWN(3), PROTECTED(4), RETURNING(5);

    fun decision(): ReturnBudgetState.Decision? {
        val route = ReturnBudgetState.Route(ReturnBudgetState.Scope("preview", 1, 1),
            1, 15, 100_000, 60_000, 60_000)
        return when (this) {
            SUFFICIENT -> ReturnBudgetState.Decision(Kind.SUFFICIENT, route, 65, 80, 25.0)
            INSUFFICIENT -> ReturnBudgetState.Decision(Kind.INSUFFICIENT, route, 40, 80, 50.0)
            UNKNOWN -> ReturnBudgetState.Decision(Kind.UNKNOWN, route, 60)
            PROTECTED -> ReturnBudgetState.Decision(Kind.PROTECTED, route, 15, 80)
            RETURNING -> null
        }
    }

    companion object {
        fun parse(payload: ByteArray): ReturnPreview? {
            val code = payload.singleOrNull()?.toInt() ?: return null
            return values().firstOrNull { it.code == code }
        }

        fun allowed(flying: Boolean?, motors: Boolean?) = flying == false && motors == false
    }
}
