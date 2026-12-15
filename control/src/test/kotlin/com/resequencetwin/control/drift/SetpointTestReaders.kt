package com.resequencetwin.control.drift

/**
 * A reader that answers a Good reading stamped now for every node [values] gives a number, and a failed read
 * where it gives null. For tests whose subject is not the quality check itself.
 */
fun goodReader(values: (String) -> Double?) = RecipeSetpointReader { id ->
    values(id)?.let { ObservedSetpoint.good(it) } ?: ObservedSetpoint.failed("read-failed: test")
}

/** [DriftConfig] with the quality settings at their property defaults, unless a test sets one. */
fun testDriftConfig(
    lanesSpec: String, source: String, opcuaEndpoint: String,
    recipeEnabled: Boolean = false, recipeCanonicalPath: String = "", recipeEndpointOverride: String = "",
    qualityMaxAgeMs: Long = 5_000, qualityFutureToleranceMs: Long = 0, qualityTimestampBasis: String = "server",
    qualityUncertainPolicy: String = "reject", qualityReadTimeoutMs: Long = 2_000,
) = DriftConfig(lanesSpec, source, opcuaEndpoint, recipeEnabled, recipeCanonicalPath, recipeEndpointOverride,
    qualityMaxAgeMs, qualityFutureToleranceMs, qualityTimestampBasis, qualityUncertainPolicy, qualityReadTimeoutMs)
