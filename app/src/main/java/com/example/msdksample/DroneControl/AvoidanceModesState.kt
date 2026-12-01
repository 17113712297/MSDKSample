package com.example.msdksample

/** One in-flight read/save; both the tagged ACK and readback must be consumed. */
class AvoidanceModesState {
    enum class Status { IDLE, READING, READY, SAVING, SAVED, ERROR, UNAVAILABLE }
    var status = Status.IDLE
        private set
    var modes: String? = null
        private set
    val isBusy: Boolean get() = status == Status.READING || status == Status.SAVING
    private var submitted: String? = null
    private var acknowledged: Boolean? = null
    private var responseReceived = false
    private var responseValue: String? = null

    fun beginRead(): Boolean {
        if (isBusy) return false
        resetResponse()
        status = Status.READING
        return true
    }

    fun beginSave(value: String): Boolean {
        require(DroneCommProtocol.parseAvoidanceModesResponse("avoidance_modes=$value") != null)
        if (isBusy) return false
        submitted = value
        resetResponse()
        status = Status.SAVING
        return true
    }

    /** False means an idle/duplicate frame was ignored; callers must not reset UI drafts. */
    fun onResponse(raw: String): Boolean {
        if (!isBusy || responseReceived) return false
        responseReceived = true
        responseValue = DroneCommProtocol.parseAvoidanceModesResponse(raw)
        completeRequest()
        return true
    }

    fun onAck(success: Boolean): Boolean {
        if (!isBusy || acknowledged != null) return false
        acknowledged = success
        completeRequest()
        return true
    }

    fun onTimeout() {
        if (isBusy) status = if (status == Status.READING) Status.UNAVAILABLE else Status.ERROR
    }

    private fun resetResponse() {
        acknowledged = null
        responseReceived = false
        responseValue = null
    }

    private fun completeRequest() {
        // Even an explicit error must consume its ACK before allowing another request.
        if (acknowledged == null || !responseReceived) return
        val value = responseValue
        if (acknowledged != true || value == null || (status == Status.SAVING && value != submitted)) {
            status = Status.ERROR
        } else {
            modes = value
            status = if (status == Status.READING) Status.READY else Status.SAVED
        }
    }
}
