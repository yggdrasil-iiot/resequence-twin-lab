package com.resequencetwin.control.drift

import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.Date
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The real Milo reader against a mocked client: what the server returns reaches the twin unchanged. */
class MiloRecipeSetpointReaderTest {
    private val nodeId = "ns=2;s=Recipe/Rpm"
    private val client: OpcUaClient = mock(OpcUaClient::class.java)

    private fun reader(timeoutMs: Long = 2_000) = MiloRecipeSetpointReader("unused", timeoutMs) { 7L }.also {
        val f = MiloRecipeSetpointReader::class.java.getDeclaredField("client")
        f.isAccessible = true
        f.set(it, client)
    }

    private fun answer(future: CompletableFuture<DataValue>) {
        `when`(client.readValue(0.0, TimestampsToReturn.Both, NodeId.parse(nodeId))).thenReturn(future)
    }

    @Test fun `value, raw status and both timestamps are passed through, asking for both timestamps`() {
        answer(CompletableFuture.completedFuture(
            DataValue(Variant(42.0), StatusCode(0x80000000L), DateTime(Date(1_000L)), DateTime(Date(2_000L)))))
        val r = reader().read(nodeId)
        assertEquals(ObservedSetpoint(42.0, 0x80000000L, 1_000L, 2_000L, 7L), r)
        verify(client).readValue(0.0, TimestampsToReturn.Both, NodeId.parse(nodeId))
    }

    @Test fun `a timestamp the server did not return stays null`() {
        answer(CompletableFuture.completedFuture(DataValue(Variant(42.0), StatusCode.GOOD, null, null)))
        val r = reader().read(nodeId)
        assertNull(r.sourceTimestamp)
        assertNull(r.serverTimestamp)
        assertEquals(0L, r.statusCode)
    }

    @Test fun `a read that never completes is a time-out, not a value`() {
        answer(CompletableFuture())
        val r = reader(timeoutMs = 50).read(nodeId)
        assertNull(r.value)
        assertTrue(r.failure!!.startsWith("read-timeout"), r.failure)
    }

    @Test fun `a failed read is a failure with its cause`() {
        answer(CompletableFuture.failedFuture(java.io.IOException("down")))
        val r = reader().read(nodeId)
        assertNull(r.value)
        assertTrue(r.failure!!.startsWith("read-failed"), r.failure)
    }
}
