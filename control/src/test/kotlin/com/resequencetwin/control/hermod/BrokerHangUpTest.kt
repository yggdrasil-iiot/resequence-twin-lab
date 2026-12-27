package com.resequencetwin.control.hermod

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

class BrokerHangUpTest {
    @Test fun `a broker that hangs up leaves no thread behind`() {
        val taken = AtomicInteger()
        val id = "hang-up-${System.nanoTime()}"
        hangsUp(taken).use { server ->
            HermodMqttConnection("tcp://127.0.0.1:${server.localPort}", id, "t/#", onMessage = { _, _ -> }, retryMs = 100).use {
                it.start()
                awaitTaken(taken, 6)   // three attempts, each asks for MQTT 3.1.1 and then 3.1
            }
            assertEquals(0, leftAfterAWhile(id))
        }
    }

    /** A broker's proxy while the broker restarts: it takes the connection and closes it. */
    private fun hangsUp(taken: AtomicInteger): ServerSocket {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            try { while (true) { server.accept().close(); taken.incrementAndGet() } } catch (_: Exception) { /* the test is over */ }
        }
        return server
    }

    private fun connectThreads(clientId: String) =
        Thread.getAllStackTraces().keys.count { it.name.startsWith("MQTT Con: $clientId") }

    /** Paho's own connect threads end a moment after the connect fails; one that is stuck never does. */
    private fun leftAfterAWhile(clientId: String): Int {
        repeat(50) { if (connectThreads(clientId) == 0) return 0; Thread.sleep(100) }
        return connectThreads(clientId)
    }

    private fun awaitTaken(taken: AtomicInteger, n: Int) {
        repeat(200) { if (taken.get() >= n) return; Thread.sleep(100) }
        error("connections taken: $taken, expected $n")
    }
}
