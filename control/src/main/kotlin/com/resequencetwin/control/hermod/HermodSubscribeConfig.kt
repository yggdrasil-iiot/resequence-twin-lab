package com.resequencetwin.control.hermod

import org.eclipse.tahu.message.SparkplugBPayloadEncoder
import org.eclipse.tahu.message.model.Metric.MetricBuilder
import org.eclipse.tahu.message.model.MetricDataType
import org.eclipse.tahu.message.model.SparkplugBPayload.SparkplugBPayloadBuilder
import org.eclipse.tahu.message.model.SparkplugMeta
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * `hermod.subscribe.*`-gated wiring that turns the twin into a live Sparkplug host for hermod's governance Edge Node.
 * Mirrors [com.resequencetwin.control.drift.DriftConfig]'s `@Value`-gated bean pattern; default OFF so
 * non-subscribe deployments and unit tests are unaffected.
 *
 * One stream is bound per twin process here (`hermod.subscribe.stream`, its group, edge and equipment); the
 * repository and the recovery path are keyed per stream. With `hermod.subscribe.recovery.url` set, missed events are
 * read from hermod's H3 recovery API with the bearer token in `hermod.subscribe.recovery.token-file`: on start, on
 * every (re)connect, on a sequence or position gap, when the hold limit is exceeded, and every
 * `hermod.subscribe.recovery.interval-ms`. Without it, nothing is recovered and nothing is held for recovery.
 *
 * The [HermodGovernanceSubscriber], [ReconciliationRepository] and [GovernanceRecoveryCoordinator] logic is unit-tested
 * directly, and [HermodMqttConnection] against an embedded broker.
 */
@Configuration
class HermodSubscribeConfig(
    @Value("\${hermod.subscribe.enabled:false}") private val enabled: Boolean,
    @Value("\${hermod.subscribe.mqtt-url:tcp://localhost:1883}") private val mqttUrl: String,
    @Value("\${hermod.subscribe.group:Hermod}") private val group: String,
    @Value("\${hermod.subscribe.edge:Governance}") private val edge: String,
    @Value("\${hermod.subscribe.publisher:hermod}") private val publisher: String,
    @Value("\${hermod.subscribe.stream:}") private val stream: String,
    @Value("\${hermod.subscribe.equipment-ref:-}") private val equipmentRef: String,
    @Value("\${hermod.subscribe.state-file:data/hermod-reconciliation.db}") private val stateFile: String,
    @Value("\${hermod.subscribe.recovery.url:}") private val recoveryUrl: String,
    @Value("\${hermod.subscribe.recovery.token-file:}") private val recoveryTokenFile: String,
    @Value("\${hermod.subscribe.recovery.interval-ms:60000}") private val recoveryIntervalMs: Long,
    @Value("\${hermod.subscribe.recovery.page-size:100}") private val recoveryPageSize: Int,
    @Value("\${hermod.subscribe.reconnect-max-delay-ms:5000}") private val reconnectMaxDelayMs: Int,
) {
    /** The stream this twin follows: its id (none for a hermod without a stream) and its four identifiers. */
    @Bean
    fun governanceStreamBinding(): StreamBinding =
        StreamBinding(stream.ifBlank { null }, StreamScope(publisher, group, edge, equipmentRef))

    /**
     * Always available so [com.resequencetwin.control.drift.DriftMonitor] can merge annotations even when the
     * subscriber is off (then an empty in-memory store). With the subscriber on, the SQLite repository at
     * `hermod.subscribe.state-file`, with the binding registered.
     */
    @Bean
    fun reconciliationStore(binding: StreamBinding): ReconciliationReader =
        if (!enabled) ReconciliationStore(binding.scope)
        else ReconciliationRepository.open(Path.of(stateFile)).also { it.register(binding) }

    /**
     * Live subscriber, wired only when `hermod.subscribe.enabled=true`. Subscribes the whole node namespace
     * `spBv1.0/{group}/+/{edge}` (NBIRTH + NDATA + …) and hands each message to the host. The client publishes one
     * thing, hermod's `Node Control/Rebirth` NCMD, when it has subscribed and when NDATA arrives with no live session; it never writes to the
     * field. Recovery runs on its own thread; the MQTT callback only queues it.
     */
    @Bean(destroyMethod = "close")
    fun hermodMqttClient(store: ReconciliationReader, binding: StreamBinding): AutoCloseable? {
        if (!enabled) return null
        val repo = store as ReconciliationRepository
        val jobs = Executors.newSingleThreadExecutor { r -> Thread(r, "hermod-recovery").apply { isDaemon = true } }
        val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "hermod-recovery-timer").apply { isDaemon = true } }
        val coordinator = recoveryClient(binding)?.let { GovernanceRecoveryCoordinator(binding, repo, it, jobs, recoveryPageSize) }
        if (coordinator == null) log.warn("hermod recovery API not configured: missed governance events are not recovered")
        val recover: (RecoveryReason) -> Unit = { reason -> coordinator?.request(reason) }
        lateinit var connection: HermodMqttConnection
        val subscriber = HermodGovernanceSubscriber(binding, requestRebirth = { requestRebirth(connection) },
            requestRecovery = recover, onEvent = LiveEventSink(repo, binding.scope, recover))
        connection = HermodMqttConnection(mqttUrl, "resequence-twin-$group-$edge", "spBv1.0/$group/+/$edge",
            onMessage = subscriber::onMessage,
            onConnected = { reconnect -> recover(if (reconnect) RecoveryReason.RECONNECT else RecoveryReason.CONNECTED) },
            onSubscribed = subscriber::onSubscribed, retryMs = RETRY_MS, maxReconnectDelayMs = reconnectMaxDelayMs)
        recover(RecoveryReason.STARTUP)
        if (coordinator != null && recoveryIntervalMs > 0) {
            timer.scheduleWithFixedDelay({ recover(RecoveryReason.PERIODIC) }, recoveryIntervalMs, recoveryIntervalMs, TimeUnit.MILLISECONDS)
        }
        connection.start()
        return AutoCloseable {
            timer.shutdownNow()
            connection.close()
            jobs.shutdownNow()
        }
    }

    /** The recovery client, or null when no URL is configured. A URL without a stream or a token stops startup. */
    private fun recoveryClient(binding: StreamBinding): GovernanceRecoveryClient? {
        if (recoveryUrl.isBlank()) return null
        val streamId = requireNotNull(binding.streamId) { "hermod.subscribe.recovery.url needs hermod.subscribe.stream" }
        require(recoveryTokenFile.isNotBlank()) { "hermod.subscribe.recovery.url needs hermod.subscribe.recovery.token-file" }
        val file = Path.of(recoveryTokenFile)
        require(Files.isRegularFile(file)) { "hermod.subscribe.recovery.token-file is not a readable file" }
        val token = Files.readString(file).trim()
        require(token.isNotEmpty()) { "hermod.subscribe.recovery.token-file is empty" }
        log.info("hermod recovery API for stream {} at {}", streamId, recoveryUrl)
        return GovernanceRecoveryClient(recoveryUrl, token)
    }

    /** Publishes `Node Control/Rebirth = true` to hermod's governance node. Skipped while disconnected. */
    private fun requestRebirth(connection: HermodMqttConnection) {
        val payload = SparkplugBPayloadBuilder().setTimestamp(Date())
            .addMetric(MetricBuilder(SparkplugMeta.METRIC_NODE_REBIRTH, MetricDataType.Boolean, true).createMetric())
            .createPayload()
        connection.publish("spBv1.0/$group/NCMD/$edge", SparkplugBPayloadEncoder().getBytes(payload, false))
    }

    companion object {
        private val log = LoggerFactory.getLogger(HermodSubscribeConfig::class.java)
        private const val RETRY_MS = 10_000L
    }
}
