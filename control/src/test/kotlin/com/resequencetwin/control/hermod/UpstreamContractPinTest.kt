package com.resequencetwin.control.hermod

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The twin reads hermod's R01 governance metrics (Governance/ExecutionInstanceId, RunGeneration,
 * EventId, Stream, Position) and calls hermod's H3 recovery API, so it keeps byte copies of the
 * contracts that define them. This test checks every copy listed in docs/contracts/upstream/pins.json
 * against its recorded SHA-256, and that the copies still name what HermodGovernanceSubscriber and
 * GovernanceRecoveryClient read. CI compares each pin with the producer's file at the pinned commit.
 */
class UpstreamContractPinTest {
    private val root: Path = Path.of("..").toAbsolutePath().normalize()
    private val pins = ObjectMapper().readTree(root.resolve("docs/contracts/upstream/pins.json").toFile())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `every pinned copy matches its recorded hash`() {
        val contracts = pins.path("contracts")
        assertTrue(contracts.size() > 0, "pins.json lists no contract")
        for (c in contracts) {
            val copy = root.resolve(c.path("copy").asText())
            assertTrue(Files.isRegularFile(copy), "missing copy $copy")
            assertTrue(c.path("commit").asText().matches(Regex("[0-9a-f]{40}")), "commit of ${c.path("name")} is not a full SHA")
            assertEquals(c.path("sha256").asText(), sha256(Files.readAllBytes(copy)), "copy of ${c.path("name")} differs from its pin")
        }
    }

    @Test
    fun `the R01 copy names the metrics the subscriber reads`() {
        val r01 = pins.path("contracts").first { it.path("name").asText() == "r01-execution-instance" }
        val text = Files.readString(root.resolve(r01.path("copy").asText()))
        for (metric in listOf("Governance/ExecutionInstanceId", "Governance/RunGeneration", "Governance/EventId",
                "Governance/Stream", "Governance/Position")) {
            assertTrue(text.contains(metric), "R01 copy no longer names $metric")
        }
    }

    @Test
    fun `the H3 copy names what the recovery client sends and reads`() {
        val h3 = pins.path("contracts").first { it.path("name").asText() == "h3-recovery-api" }
        val text = Files.readString(root.resolve(h3.path("copy").asText()))
        for (term in listOf("**Version:** 1", "GET /api/governance/events?stream=<id>&after=<position>&limit=<n>",
                "GET /api/governance/snapshot?stream=<id>", "Static bearer tokens", "WWW-Authenticate: Bearer", "nextPosition", "hasMore",
                "`401`", "`403`", "`404`", "`400`", "`410`", "logical key", "eventId", "position")) {
            assertTrue(text.contains(term), "H3 copy no longer names $term")
        }
    }
}
