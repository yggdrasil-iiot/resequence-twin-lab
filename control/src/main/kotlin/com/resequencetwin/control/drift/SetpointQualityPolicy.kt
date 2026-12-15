package com.resequencetwin.control.drift

/** Which OPC UA timestamp the age of a reading is measured from. */
enum class TimestampBasis { SOURCE, SERVER }

/** What to do with an Uncertain StatusCode. */
enum class UncertainPolicy { REJECT, ACCEPT }

/**
 * How a setpoint reading is judged before its value is compared with the canonical. Set under
 * `pbs.drift.quality.*`; [of] refuses a negative time and an unknown policy name, so a typo stops startup
 * instead of silently weakening the check.
 *
 * The defaults measure age from the server timestamp: a setpoint that has not changed keeps an old source
 * timestamp, so a source basis would mark every steady setpoint stale. A site that wants the source basis sets
 * it explicitly.
 */
data class SetpointQualityPolicy(
    val maxAgeMs: Long = 5_000,
    val futureToleranceMs: Long = 0,
    val timestampBasis: TimestampBasis = TimestampBasis.SERVER,
    val uncertainPolicy: UncertainPolicy = UncertainPolicy.REJECT,
    val readTimeoutMs: Long = 2_000,
) {
    init {
        require(maxAgeMs >= 0) { "pbs.drift.quality.max-age-ms must not be negative: $maxAgeMs" }
        require(futureToleranceMs >= 0) { "pbs.drift.quality.future-tolerance-ms must not be negative: $futureToleranceMs" }
        require(readTimeoutMs > 0) { "pbs.drift.quality.read-timeout-ms must be positive: $readTimeoutMs" }
    }

    companion object {
        fun of(maxAgeMs: Long, futureToleranceMs: Long, timestampBasis: String, uncertainPolicy: String,
               readTimeoutMs: Long) = SetpointQualityPolicy(
            maxAgeMs, futureToleranceMs,
            when (timestampBasis.trim().lowercase()) {
                "source" -> TimestampBasis.SOURCE
                "server" -> TimestampBasis.SERVER
                else -> throw IllegalArgumentException(
                    "pbs.drift.quality.timestamp-basis must be source or server: '$timestampBasis'")
            },
            when (uncertainPolicy.trim().lowercase()) {
                "reject" -> UncertainPolicy.REJECT
                "accept" -> UncertainPolicy.ACCEPT
                else -> throw IllegalArgumentException(
                    "pbs.drift.quality.uncertain-policy must be reject or accept: '$uncertainPolicy'")
            },
            readTimeoutMs,
        )
    }
}

/** The quality a StatusCode's two severity bits name (11 is reserved and counts as Bad). */
enum class SetpointQuality { GOOD, UNCERTAIN, BAD;
    companion object {
        fun of(statusCode: Long): SetpointQuality = when ((statusCode ushr 30) and 3L) {
            0L -> GOOD
            1L -> UNCERTAIN
            else -> BAD
        }
    }
}
