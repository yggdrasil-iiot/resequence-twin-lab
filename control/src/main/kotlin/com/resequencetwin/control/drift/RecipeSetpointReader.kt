package com.resequencetwin.control.drift

import org.eclipse.milo.opcua.sdk.client.OpcUaClient
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn
import java.util.Optional
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reads one setpoint node from the shared OPC-UA sim, with its StatusCode and timestamps as the server sent them. */
fun interface RecipeSetpointReader {
    fun read(nodeId: String): ObservedSetpoint
}

/**
 * Milo-backed reader (lazy-connect, SecurityPolicy.None/anonymous — PoC, mirrors OpcUaConfigSource). Asks for
 * both timestamps and waits at most [readTimeoutMs] per read; a time-out or an exception becomes a failed
 * reading for that node, never a value.
 */
class MiloRecipeSetpointReader(
    private val endpoint: String,
    private val readTimeoutMs: Long = SetpointQualityPolicy().readTimeoutMs,
    private val clock: () -> Long = System::currentTimeMillis,
) : RecipeSetpointReader, AutoCloseable {
    @Volatile private var client: OpcUaClient? = null

    private fun getOrConnect(): OpcUaClient {
        client?.let { return it }
        synchronized(this) {
            client?.let { return it }
            val c = OpcUaClient.create(
                endpoint,
                { endpoints -> Optional.ofNullable(endpoints.firstOrNull { it.securityPolicyUri == SecurityPolicy.None.uri }) },
                { it.build() },
            )
            c.connect().get(readTimeoutMs, TimeUnit.MILLISECONDS)
            client = c
            return c
        }
    }

    override fun read(nodeId: String): ObservedSetpoint = try {
        val dv: DataValue = getOrConnect().readValue(0.0, TimestampsToReturn.Both, NodeId.parse(nodeId))
            .get(readTimeoutMs, TimeUnit.MILLISECONDS)
        ObservedSetpoint(
            value = dv.value?.value,
            statusCode = dv.statusCode?.value,
            sourceTimestamp = epochMillis(dv.sourceTime),
            serverTimestamp = epochMillis(dv.serverTime),
            receivedAt = clock(),
        )
    } catch (_: TimeoutException) {
        ObservedSetpoint.failed("read-timeout after $readTimeoutMs ms", clock())
    } catch (e: Exception) {
        ObservedSetpoint.failed("read-failed: ${e.javaClass.simpleName}", clock())
    }

    override fun close() {
        val c = client ?: return
        client = null
        try { c.disconnect().get(readTimeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
    }

    companion object {
        /** A DataValue timestamp in epoch ms; null when the server returned none. */
        fun epochMillis(t: DateTime?): Long? = if (t == null || t.isNull) null else t.javaTime
    }
}
