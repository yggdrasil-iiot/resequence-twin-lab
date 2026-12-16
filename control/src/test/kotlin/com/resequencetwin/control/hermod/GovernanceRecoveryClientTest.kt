package com.resequencetwin.control.hermod

import org.junit.jupiter.api.AfterEach
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The H3 v1 request and status rules as the client sees them, against the embedded stub. */
class GovernanceRecoveryClientTest {
    private val a = FakeHermod("line-1", "HermodA").also { h -> repeat(205) { h.add("CONFIRMED", it + 1L, "k" to it.toDouble()) } }
    private val b = FakeHermod("line-2", "HermodB").also { it.add("CONFIRMED", 1, "k" to 9.0) }
    private val token = FakeRecoveryApi.newToken()
    private val api = FakeRecoveryApi(listOf(a, b), mapOf(token to setOf("line-1", "line-9")))
    private val client = GovernanceRecoveryClient(api.url, token)

    @AfterEach fun stop() = api.close()

    @Test fun `pages of 100, 100 and 5 with nextPosition and hasMore, and an empty page keeps the cursor`() {
        val p1 = client.events("line-1", 0, 100)
        val p2 = client.events("line-1", p1.nextPosition, 100)
        val p3 = client.events("line-1", p2.nextPosition, 100)
        val p4 = client.events("line-1", p3.nextPosition, 100)
        assertEquals(listOf(100, 100, 5, 0), listOf(p1, p2, p3, p4).map { it.events.size })
        assertEquals(listOf(true, true, false, false), listOf(p1, p2, p3, p4).map { it.hasMore })
        assertEquals(205L, p4.nextPosition)
        assertEquals((1L..205L).toList(), (p1.events + p2.events + p3.events).map { it.path("position").asLong() })
        assertTrue(api.authorizations.all { it == "Bearer $token" })
    }

    @Test fun `the snapshot carries the position and one event per logical key`() {
        val s = client.snapshot("line-1")
        assertEquals(205L, s.position)
        assertEquals(listOf("k"), s.keys.map { it.logicalKey })
        assertEquals(205L, s.keys.single().event.path("position").asLong())
    }

    @Test fun `401, 403, 404 and 400 map to their exceptions, and the token is never in a message`() {
        val wrong = GovernanceRecoveryClient(api.url, FakeRecoveryApi.newToken())
        val errors = listOf(
            assertFailsWith<GovernanceRecoveryClient.Unauthorized> { wrong.events("line-1", 0, 10) },
            assertFailsWith<GovernanceRecoveryClient.Forbidden> { client.events("line-2", 0, 10) },
            assertFailsWith<GovernanceRecoveryClient.NotFound> { client.events("line-9", 0, 10) },
            assertFailsWith<GovernanceRecoveryClient.BadRequest> { client.events("line-1", -1, 10) },
            assertFailsWith<GovernanceRecoveryClient.BadRequest> { client.events("line-1", 0, 501) },
        )
        assertEquals(listOf(401, 403, 404, 400, 400), errors.map { it.status })
        errors.forEach { assertFalse(it.message!!.contains(token)) }
        assertFalse(client.toString().contains(token))
    }

    @Test fun `410 is a CursorExpired, and 503 or an unreachable API is Unavailable`() {
        api.oldestKept = 50
        assertFailsWith<GovernanceRecoveryClient.CursorExpired> { client.events("line-1", 0, 10) }
        api.down = true
        assertEquals(503, assertFailsWith<GovernanceRecoveryClient.Unavailable> { client.events("line-1", 60, 10) }.status)
        val closedPort = ServerSocket(0).use { it.localPort }
        val e = assertFailsWith<GovernanceRecoveryClient.Unavailable> {
            GovernanceRecoveryClient("http://127.0.0.1:$closedPort", token).events("line-1", 0, 10)
        }
        assertEquals(null, e.status)
        assertFalse(e.message!!.contains(token))
    }
}
