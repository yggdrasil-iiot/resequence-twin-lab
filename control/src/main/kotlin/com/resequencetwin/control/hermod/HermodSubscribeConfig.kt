package com.resequencetwin.control.hermod

import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric.MetricBuilder
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload.SparkplugBPayloadBuilder
import org.eclipse.tahu.message.model.SparkplugMeta
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * `hermod.subscribe.*`-gated Paho wiring that turns the twin into a live Sparkplug host for hermod's
 * governance Edge Node. Mirrors [com.resequencetwin.control.drift.DriftConfig]'s `@Value`-gated bean
 * pattern; default OFF so non-subscribe deployments and unit tests are unaffected.
 *
 * The [HermodGovernanceSubscriber] host logic is unit-tested directly; this Paho glue is gate-exercised.
 */
@Configuration
class HermodSubscribeConfig(
    @Value("\${hermod.subscribe.enabled:false}") private val enabled: Boolean,
    @Value("\${hermod.subscribe.mqtt-url:tcp://localhost:1883}") private val mqttUrl: String,
    @Value("\${hermod.subscribe.group:Hermod}") private val group: String,
    @Value("\${hermod.subscribe.edge:Governance}") private val edge: String,
) {
    /** Always available so [DriftMonitor] can merge annotations even when the subscriber is off. */
    @Bean
    fun reconciliationStore(): ReconciliationStore = ReconciliationStore()

    /**
     * Live Paho subscriber, wired only when `hermod.subscribe.enabled=true`. Subscribes the whole node
     * namespace `spBv1.0/{group}/+/{edge}` (NBIRTH + NDATA + …) and forwards each message to the host.
     *
     * The subscription is (re)made on every connect, because a clean session loses it when Paho
     * reconnects. A broker that is down at startup does not leave the twin without a subscriber: the
     * first connect is retried every [RETRY_MS] until it succeeds, and Paho reconnects after that.
     * The client publishes one thing, hermod's `Node Control/Rebirth` NCMD, when NDATA arrives with no
     * live session ([HermodGovernanceSubscriber]); it never writes to the field.
     */
    @Bean(destroyMethod = "close")
    fun hermodMqttClient(store: ReconciliationStore): AutoCloseable? {
        if (!enabled) return null
        val client = MqttAsyncClient(mqttUrl, "resequence-twin-$group-$edge", MemoryPersistence())
        val subscriber = HermodGovernanceSubscriber(edge, requestRebirth = { requestRebirth(client) }) { key, ann ->
            store.put(key, ann)
        }
        val topicFilter = "spBv1.0/$group/+/$edge"
        client.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String) {
                client.subscribe(topicFilter, 1) { topic, message -> subscriber.onMessage(topic, message.payload) }
                log.info("hermod governance subscriber {} to {} on {}", if (reconnect) "reconnected" else "connected", serverURI, topicFilter)
            }
            override fun connectionLost(cause: Throwable?) {
                log.warn("hermod governance subscriber lost {}: {} (Paho reconnects)", mqttUrl, cause?.toString())
            }
            override fun messageArrived(topic: String, message: MqttMessage) {}
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })
        val options = MqttConnectOptions().apply {
            isCleanSession = true
            isAutomaticReconnect = true    // takes over once the first connect succeeded
        }
        val retry = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hermod-subscribe-connect").apply { isDaemon = true } }
        fun connect() {
            try {
                client.connect(options, null, object : IMqttActionListener {
                    override fun onSuccess(token: IMqttToken?) {}
                    override fun onFailure(token: IMqttToken?, e: Throwable?) {
                        log.warn("hermod governance subscriber cannot reach {} (retry in {} ms): {}", mqttUrl, RETRY_MS, e?.toString())
                        if (!retry.isShutdown) retry.schedule(::connect, RETRY_MS, TimeUnit.MILLISECONDS)
                    }
                })
            } catch (e: Exception) {
                log.warn("hermod governance subscriber connect to {} failed (retry in {} ms): {}", mqttUrl, RETRY_MS, e.toString())
                if (!retry.isShutdown) retry.schedule(::connect, RETRY_MS, TimeUnit.MILLISECONDS)
            }
        }
        connect()
        // Clean shutdown: stop retrying, then disconnect BEFORE close (Paho's close() throws if still connected).
        return AutoCloseable {
            retry.shutdownNow()
            try { if (client.isConnected) client.disconnect().waitForCompletion(2_000) } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }

    /** Publishes `Node Control/Rebirth = true` to hermod's governance node. Skipped while disconnected. */
    private fun requestRebirth(client: MqttAsyncClient) {
        if (!client.isConnected) return
        val payload = SparkplugBPayloadBuilder().setTimestamp(Date())
            .addMetric(MetricBuilder(SparkplugMeta.METRIC_NODE_REBIRTH, MetricDataType.Boolean, true).createMetric())
            .createPayload()
        client.publish("spBv1.0/$group/NCMD/$edge", SparkplugBPayloadEncoder().getBytes(payload, false), 0, false)
    }

    companion object {
        private val log = LoggerFactory.getLogger(HermodSubscribeConfig::class.java)
        private const val RETRY_MS = 10_000L
    }
}
