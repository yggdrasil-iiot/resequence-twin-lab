package com.resequencetwin.control.hermod

import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The Paho connection of the hermod subscriber. Subscribes [topicFilter] on every connect, because a clean session
 * loses the subscription when Paho reconnects. A broker that is down at start does not leave the twin without a
 * subscriber: the first connect is retried every [retryMs] until it succeeds, and Paho reconnects after that.
 * Paho doubles the wait between reconnect attempts up to [maxReconnectDelayMs]; QoS 0 messages published while the
 * subscriber is away are not redelivered, so a short cap keeps that gap close to the broker's own outage.
 *
 * [onConnected] runs on Paho's callback thread after each (re)subscribe, with `reconnect` true after a lost
 * connection. [onSubscribed] runs there too, once the broker has acknowledged the subscription. Like [onMessage]
 * they must not wait for HTTP.
 */
class HermodMqttConnection(
    private val mqttUrl: String,
    clientId: String,
    private val topicFilter: String,
    private val onMessage: (topic: String, payload: ByteArray) -> Unit,
    private val onConnected: (reconnect: Boolean) -> Unit = {},
    private val onSubscribed: () -> Unit = {},
    private val retryMs: Long = 10_000,
    private val maxReconnectDelayMs: Int = 5_000,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(HermodMqttConnection::class.java)
    private val client = MqttAsyncClient(mqttUrl, clientId, MemoryPersistence())
    private val retry = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hermod-subscribe-connect").apply { isDaemon = true } }

    /** Connect attempts made before the first connect succeeded (each failed one is retried). */
    val connectAttempts = AtomicLong()
    /** Subscriptions acknowledged by the broker, one per successful connect or reconnect. */
    val subscriptions = AtomicLong()
    val isConnected: Boolean get() = client.isConnected

    private val options = MqttConnectOptions().apply {
        isCleanSession = true
        isAutomaticReconnect = true    // takes over once the first connect succeeded
        maxReconnectDelay = maxReconnectDelayMs
        LateHangUpSockets.use(this, mqttUrl)
    }

    fun start() {
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                try {
                    client.subscribe(topicFilter, 1, null, object : IMqttActionListener {
                        override fun onSuccess(token: IMqttToken?) {
                            subscriptions.incrementAndGet()
                            log.info("hermod governance subscriber {} to {} on {}", if (reconnect) "reconnected" else "connected", serverURI, topicFilter)
                            try { onSubscribed() } catch (e: Exception) { log.warn("hermod onSubscribed failed: {}", e.toString()) }
                        }
                        override fun onFailure(token: IMqttToken?, e: Throwable?) {
                            log.warn("hermod governance subscribe to {} refused: {}", topicFilter, e?.toString())
                        }
                    }) { topic, message -> onMessage(topic, message.payload) }
                } catch (e: Exception) {
                    log.warn("hermod governance subscribe to {} failed: {}", topicFilter, e.toString())
                }
                try { onConnected(reconnect) } catch (e: Exception) { log.warn("hermod onConnected failed: {}", e.toString()) }
            }
            override fun connectionLost(cause: Throwable?) {
                log.warn("hermod governance subscriber lost {}: {} (Paho reconnects)", mqttUrl, cause?.toString())
            }
            override fun messageArrived(topic: String, message: MqttMessage) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        connect()
    }

    private fun connect() {
        connectAttempts.incrementAndGet()
        try {
            client.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(token: IMqttToken?) {}
                override fun onFailure(token: IMqttToken?, e: Throwable?) {
                    log.warn("hermod governance subscriber cannot reach {} (retry in {} ms): {}", mqttUrl, retryMs, e?.toString())
                    scheduleRetry()
                }
            })
        } catch (e: Exception) {
            log.warn("hermod governance subscriber connect to {} failed (retry in {} ms): {}", mqttUrl, retryMs, e.toString())
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (!retry.isShutdown) try { retry.schedule(::connect, retryMs, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
    }

    /** Publishes one message; skipped while disconnected. */
    fun publish(topic: String, payload: ByteArray) {
        if (!client.isConnected) return
        client.publish(topic, payload, 0, false)
    }

    /** Stops retrying, then disconnects BEFORE close (Paho's close() throws if still connected). */
    override fun close() {
        retry.shutdownNow()
        try { if (client.isConnected) client.disconnect().waitForCompletion(2_000) } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}
