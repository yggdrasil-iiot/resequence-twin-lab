package com.resequencetwin.control.drift

import com.resequencetwin.control.stream.parseLaneTopology
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wires the live-source beans selected by `pbs.drift.source` (default `sim`).
 *
 * Supported source values:
 * - `sim`   — deterministic in-process simulation; zero external dependencies; suitable for CI and
 *             offline demos. Seeded from the same `pbs.lanes` topology the twin uses, so a clean
 *             startup shows zero drift until a demo mutates the source.
 * - `opcua` — Eclipse Milo OPC-UA client that reads lane config and KPI counters from a SYNTHETIC
 *             OPC-UA server (e.g. the embedded test server or a user-run demo server). The adapters
 *             connect **lazily** on the first read, so constructing them requires no live server.
 *
 * Set `pbs.drift.opcua.endpoint` (default `opc.tcp://localhost:4840`) when using the `opcua` source.
 */
@Configuration
class DriftConfig(
    @Value("\${pbs.lanes:L1:10,L2:10,L3:10}") private val lanesSpec: String,
    @Value("\${pbs.drift.source:sim}") private val source: String,
    @Value("\${pbs.drift.opcua.endpoint:opc.tcp://localhost:4840}") private val opcuaEndpoint: String,
    @Value("\${pbs.drift.recipe.enabled:false}") private val recipeEnabled: Boolean,
    @Value("\${pbs.drift.recipe.canonical-path:}") private val recipeCanonicalPath: String,
    @Value("\${pbs.drift.recipe.opcua.endpoint:}") private val recipeEndpointOverride: String,
    @Value("\${pbs.drift.quality.max-age-ms:5000}") private val qualityMaxAgeMs: Long,
    @Value("\${pbs.drift.quality.future-tolerance-ms:0}") private val qualityFutureToleranceMs: Long,
    @Value("\${pbs.drift.quality.timestamp-basis:server}") private val qualityTimestampBasis: String,
    @Value("\${pbs.drift.quality.uncertain-policy:reject}") private val qualityUncertainPolicy: String,
    @Value("\${pbs.drift.quality.read-timeout-ms:2000}") private val qualityReadTimeoutMs: Long,
) {
    /** Built at construction, so a negative time or an unknown policy name stops startup. */
    private val qualityPolicy = SetpointQualityPolicy.of(qualityMaxAgeMs, qualityFutureToleranceMs,
        qualityTimestampBasis, qualityUncertainPolicy, qualityReadTimeoutMs)

    private fun seedConfig(): ObservedConfig {
        val lanes = parseLaneTopology(lanesSpec).associate { it.id to it.capacity }
        return ObservedConfig(lanes = lanes, blocked = emptySet())
    }

    @Bean
    fun liveConfigSource(): LiveConfigSource = when (source) {
        "sim"   -> SimulatedConfigSource(seedConfig())
        "opcua" -> OpcUaConfigSource(opcuaEndpoint, parseLaneTopology(lanesSpec).map { it.id })
        else    -> throw IllegalStateException("Unsupported pbs.drift.source='$source' (expected 'sim' or 'opcua')")
    }

    @Bean
    fun liveTelemetrySource(): LiveTelemetrySource = when (source) {
        "sim"   -> SimulatedTelemetrySource(ObservedKpi(0, 0, 0))
        "opcua" -> OpcUaTelemetrySource(opcuaEndpoint)
        else    -> throw IllegalStateException("Unsupported pbs.drift.source='$source' (expected 'sim' or 'opcua')")
    }

    @Bean
    fun setpointDriftDetector(): SetpointDriftDetector {
        if (!recipeEnabled) return DisabledSetpointDriftDetector
        require(recipeCanonicalPath.isNotBlank()) { "pbs.drift.recipe.enabled=true requires pbs.drift.recipe.canonical-path" }
        // One read: the values compared and the hash checked against the manifest come from the same bytes.
        val canonicalFile = java.io.File(recipeCanonicalPath)
        val bytes = canonicalFile.readBytes()
        val loaded = CanonicalSetpointsFile.parse(bytes)
        val endpoint = recipeEndpointOverride.ifBlank { loaded.endpoint }
        // manifest.json and Bifrost's publisher attestation, each read once too.
        val manifestBytes = canonicalFile.parentFile?.resolve("manifest.json")?.takeIf { it.isFile }?.readBytes()
        val manifest = manifestBytes
            ?.let { runCatching { com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readValue(it, RecipeManifest::class.java) }.getOrNull() }
        val envelope = canonicalFile.parentFile?.resolve(PublisherAttestation.FILE)?.takeIf { it.isFile }?.readBytes()
        val attestation = PublisherAttestation.check(canonicalFile, bytes, manifestBytes, manifest, envelope)
        return RealSetpointDriftDetector(loaded.setpoints, MiloRecipeSetpointReader(endpoint, qualityPolicy.readTimeoutMs),
            bytes, manifest, attestation, qualityPolicy)
    }
}
