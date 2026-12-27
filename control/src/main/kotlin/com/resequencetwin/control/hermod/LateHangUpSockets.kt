package com.resequencetwin.control.hermod

import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Sockets that report an end which comes before the first byte one second late.
 *
 * Paho 1.2.5 starts its receiver thread and then waits, with no way out, until it sees that thread running. A
 * broker that accepts a connection and closes it at once, as a proxy in front of a restarting broker does, ends the
 * receiver before Paho looks. The waiting thread then stays for the life of the process, one for every CONNECT. The
 * second gives Paho time to look.
 */
internal class LateHangUpSockets private constructor() : SocketFactory() {
    companion object {
        private const val LATE_MS = 1_000L

        /** Only for a plain `tcp://` broker; every other scheme brings its own sockets. */
        fun use(options: MqttConnectOptions, broker: String) {
            if (broker.startsWith("tcp://")) options.socketFactory = LateHangUpSockets()
        }
    }

    override fun createSocket(): Socket = object : Socket() {
        private var input: InputStream? = null

        @Synchronized
        override fun getInputStream(): InputStream = input ?: LateHangUp(super.getInputStream()).also { input = it }
    }

    // Paho creates the socket first and connects it itself; it calls none of these.
    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()

    private class LateHangUp(input: InputStream) : FilterInputStream(input) {
        private var heard = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            var ended = true
            try {
                val n = `in`.read(b, off, len)
                ended = n < 0
                return n
            } finally {
                if (!ended) heard = true else if (!heard) late()
            }
        }

        private fun late() {
            try { Thread.sleep(LATE_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}
