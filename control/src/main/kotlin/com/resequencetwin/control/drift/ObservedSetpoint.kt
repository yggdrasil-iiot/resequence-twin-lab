package com.resequencetwin.control.drift

/**
 * One read of one setpoint node, as the OPC UA server returned it. Nothing is filled in: a field the server
 * did not return stays null, and a read that failed carries [failure] instead of a value.
 *
 * @property value the raw value (any type the server sent); null when the server sent none.
 * @property statusCode the raw 32-bit OPC UA StatusCode; null when none was returned.
 * @property sourceTimestamp the OPC UA source timestamp in epoch ms; null when none was returned.
 * @property serverTimestamp the OPC UA server timestamp in epoch ms; null when none was returned.
 * @property receivedAt when the twin received the result, epoch ms.
 * @property failure why the read produced no DataValue (exception or time-out); null when it did.
 */
data class ObservedSetpoint(
    val value: Any?,
    val statusCode: Long?,
    val sourceTimestamp: Long?,
    val serverTimestamp: Long?,
    val receivedAt: Long,
    val failure: String? = null,
) {
    companion object {
        /** A read that produced no DataValue. */
        fun failed(reason: String, receivedAt: Long = System.currentTimeMillis()) =
            ObservedSetpoint(null, null, null, null, receivedAt, reason)

        /** A Good read stamped at [at] (both timestamps), for sources that have no OPC UA metadata of their own. */
        fun good(value: Any?, at: Long = System.currentTimeMillis()) =
            ObservedSetpoint(value, 0L, at, at, at)
    }
}
