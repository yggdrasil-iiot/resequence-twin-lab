package com.resequencetwin.control.buffer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.resequencetwin.control.bench.PbsSimRunner
import com.resequencetwin.control.pbs.Body
import com.resequencetwin.control.pbs.DynamicSequencingPolicy
import com.resequencetwin.control.pbs.PbsState
import com.resequencetwin.control.pbs.SequencingPolicy
import com.resequencetwin.control.pbs.StaticSequencingPolicy
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import kotlin.system.exitProcess

/** The input does not describe a run. The message says why. */
class BadInput(message: String) : Exception(message)

/** A painted body as the MES published it. */
data class PaintedBody(val unitId: String, val model: String, val colour: String, val paintedAt: Instant)

/** A skid and the body that is really on it, and the step at which it comes. This comes from the scenario, never from the MES. */
data class Entering(val carrier: String, val unitId: String, val step: Int = 0)

/**
 * The lift that takes one body at a time from the lanes to the line, and the approved equipment the lanes stand for.
 * The scenario names the equipment; the twin copies the names and does not judge them.
 */
data class LiftSpec(val equipment: String, val toLiftMs: Long, val liftMs: Long, val lanes: Map<String, String>)

data class Scenario(
    val run: String,
    val t0: Instant,
    val taktMs: Long,
    val policy: String,
    val lanes: List<PbsSimRunner.LaneSpec>,
    val entering: List<Entering>,
    val assemblyOrder: List<String>,
    val lift: LiftSpec? = null,
    val colourLayer: String? = null,
    val releaseFrom: Int = 0
)

/** A skid with its body went into a lane, or out of the buffer. */
data class Crossing(val out: Boolean, val time: Instant, val step: Int, val ordinal: Int, val lane: String, val on: Entering)

/** A skid with its body came to the lift, or left it for the line. */
data class Lifted(val out: Boolean, val time: Instant, val on: Entering)

/**
 * Runs painted bodies through the buffer and publishes what crossed its edges.
 *
 * Models and colours come from the MES genealogy file. Which body is on which skid comes from the scenario:
 * the twin stands for the shop floor here, so it does not read the MES's own loads. A reader can then compare
 * the two. Where the scenario gives no step for a body, all of them wait at the start. Time follows from the step: `t0 + step * taktMs + ordinal` ms, the ordinal counting the crossings of a step.
 * With a lift, a body reaches it `toLiftMs` after it left its lane and leaves it `liftMs` later. Both fit in one takt,
 * so the lift is empty when the next body comes and the buffer runs as it does without one.
 */
object BufferRun {
    const val SCHEMA = "urn:resequence-twin:schema:buffer:1.0.0"
    const val SCHEMA_WITH_LIFT = "urn:resequence-twin:schema:buffer:1.1.0"
    const val EVENTS = "buffer.jsonl"
    const val MANIFEST = "manifest.json"
    private const val UNIT = "urn:sindri:unit:"
    private const val MAX_STEP = 10_000
    private val SKID = Regex("urn:sindri:skid:[A-Za-z0-9.-]+")
    private val RUN = Regex("[a-z0-9-]+")
    private val EQUIPMENT = Regex("[A-Za-z0-9._-]+(:[A-Za-z0-9._-]+)*")
    private val STAMP: DateTimeFormatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
    private val JSON = ObjectMapper()

    private fun need(ok: Boolean, why: () -> String) {
        if (!ok) throw BadInput(why())
    }

    private fun instant(text: String): Instant =
        try { Instant.parse(text) } catch (_: DateTimeParseException) { throw BadInput("'$text' is not a UTC time") }

    /**
     * Every body the MES gave a model, with the colour of its last valid coat. A body without a coat is left out.
     * Where the paint has layers the last coat is a clear one, so the scenario names the layer that gives the colour.
     */
    fun painted(genealogy: String, colourLayer: String? = null): Map<String, PaintedBody> {
        val events = genealogy.lines().filter { it.isNotBlank() }.map { JSON.readTree(it).path("data") }
        val wrong = events.filter { it.has("errorDeclaration") }.map { it.path("eventID").asText() }.toSet()
        val valid = events.filter { it.path("eventID").asText() !in wrong }
        val models = valid.filter { it.path("ilmd").has("sindri:model") }
            .flatMap { e -> e.path("outputEPCList").map { it.asText() to e.path("ilmd").path("sindri:model").asText() } }.toMap()
        val coats = valid.filter { it.has("sindri:paint") }.sortedBy { it.path("eventTime").asText() }
        fun last(of: List<JsonNode>) = of.associateBy { it.path("epcList").path(0).asText() }  // the last one wins
        val coloured = if (colourLayer == null) last(coats) else last(coats.filter { it.path("sindri:paint").path("layer").asText() == colourLayer })
        return last(coats)
            .map { (unit, coat) ->
                val model = models[unit] ?: throw BadInput("$unit is painted but has no model")
                val colour = coloured[unit] ?: throw BadInput("$unit has no coat of $colourLayer")
                val id = unit.removePrefix(UNIT)
                id to PaintedBody(id, model, colour.path("sindri:paint").path("colour").asText(), instant(coat.path("eventTime").asText()))
            }.toMap()
    }

    fun scenario(text: String): Scenario {
        val s: JsonNode = JSON.readTree(text)
        val fields = setOf("run", "t0", "taktMs", "policy", "lanes", "entering", "assemblyOrder")
        need(s.isObject && s.fieldNames().asSequence().toSet() - "lift" - "colourLayer" - "releaseFrom" == fields) {
            "a scenario has exactly the fields ${fields.sorted()}, lift if there is one, colourLayer if the paint has layers, and releaseFrom if the buffer fills first"
        }
        fun step(n: JsonNode, name: String): Int {
            need(n.isInt && n.asInt() in 0..MAX_STEP) { "$name is a whole number from 0 to $MAX_STEP" }
            return n.asInt()
        }
        need(s["entering"].map { it.has("step") }.toSet().size < 2) { "either every body has a step or none has" }
        need(!s.has("colourLayer") || s["colourLayer"].isTextual && s["colourLayer"].asText().isNotEmpty()) { "colourLayer is a text" }
        need(RUN.matches(s["run"].asText())) { "run is lower-case letters, digits and hyphens" }
        need(s["taktMs"].isIntegralNumber) { "taktMs is a whole number" }
        return Scenario(
            run = s["run"].asText(),
            t0 = instant(s["t0"].asText()),
            taktMs = s["taktMs"].asLong(),
            policy = s["policy"].asText(),
            lanes = s["lanes"].map { PbsSimRunner.LaneSpec(it.path("id").asText(), it.path("capacity").asInt()) },
            entering = s["entering"].map { Entering(it.path("carrier").asText(), it.path("unitId").asText(), if (it.has("step")) step(it["step"], "step") else 0) },
            assemblyOrder = s["assemblyOrder"].map { it.asText() },
            lift = lift(s),
            colourLayer = s["colourLayer"]?.asText(),
            releaseFrom = s["releaseFrom"]?.let { step(it, "releaseFrom") } ?: 0
        )
    }

    /** Lanes name their equipment when there is a lift, and only then. */
    private fun lift(s: JsonNode): LiftSpec? {
        val lanes = s["lanes"].associate { it.path("id").asText() to it.path("equipment").asText("") }
        val lift = s["lift"]
        if (lift == null) {
            need(s["lanes"].none { it.has("equipment") }) { "lanes name equipment but there is no lift" }
            return null
        }
        need(lift.isObject && lift.fieldNames().asSequence().toSet() == setOf("equipment", "toLiftMs", "liftMs")) { "a lift has equipment, toLiftMs and liftMs" }
        need(lift["toLiftMs"].isIntegralNumber && lift["liftMs"].isIntegralNumber) { "toLiftMs and liftMs are whole numbers" }
        val names = lanes.values + lift["equipment"].asText()
        names.forEach { need(EQUIPMENT.matches(it)) { "'$it' is not an equipment path" } }
        need(names.toSet().size == names.size) { "two places name the same equipment" }
        return LiftSpec(lift["equipment"].asText(), lift["toLiftMs"].asLong(), lift["liftMs"].asLong(), lanes)
    }

    /** Remembers the lane of every body, in the order the bodies went in. */
    private class Recorded(private val policy: SequencingPolicy) : SequencingPolicy {
        val lanes = LinkedHashMap<String, String>()
        override fun assignLane(body: Body, state: PbsState): String = policy.assignLane(body, state).also { lanes[body.id] = it }
        override fun selectRelease(state: PbsState): Body = policy.selectRelease(state)
    }

    fun crossings(scenario: Scenario, painted: Map<String, PaintedBody>): List<Crossing> {
        val on = scenario.entering.associateBy { it.unitId }
        need(scenario.entering.isNotEmpty()) { "no body enters" }
        need(on.size == scenario.entering.size) { "a body enters twice" }
        need(scenario.entering.map { it.carrier }.toSet().size == on.size) { "a skid enters twice" }
        scenario.entering.forEach { need(SKID.matches(it.carrier)) { "'${it.carrier}' is not a skid" } }
        need(on.keys == painted.keys) {
            "not painted: ${(on.keys - painted.keys).sorted()}, painted but not entering: ${(painted.keys - on.keys).sorted()}"
        }
        need(scenario.entering.zipWithNext().all { (a, b) -> a.step <= b.step }) { "bodies enter in the order in which they come" }
        need(scenario.assemblyOrder.size == on.size && scenario.assemblyOrder.toSet() == on.keys) { "assemblyOrder does not name every body once" }
        need(scenario.lanes.isNotEmpty() && scenario.lanes.map { it.id }.toSet().size == scenario.lanes.size) { "lanes need different ids" }
        need(scenario.taktMs > 2L * on.size) { "taktMs leaves no room for the crossings of a step" }
        val due = scenario.assemblyOrder.withIndex().associate { (i, id) -> id to i }
        val bodies = scenario.entering.map { e ->
            val p = painted.getValue(e.unitId)
            Body.incoming(e.unitId, p.colour, p.model, emptySet(), due.getValue(e.unitId))
        }
        val policy = Recorded(when (scenario.policy) {
            "dynamic" -> DynamicSequencingPolicy()
            "static" -> StaticSequencingPolicy()
            else -> throw BadInput("policy is dynamic or static")
        })
        val trace = PbsSimRunner().runWithTrace(bodies, scenario.lanes, policy, scenario.entering.map { it.step }, scenario.releaseFrom)
        val order = policy.lanes.keys.withIndex().associate { (i, id) -> id to i }
        val found = trace.frames.flatMap { f ->
            val ids = f.arrived.sortedBy { order.getValue(it) }.map { it to false } + listOfNotNull(f.released).map { it to true }
            ids.mapIndexed { n, (id, out) ->
                Crossing(out, scenario.t0.plusMillis(f.step * scenario.taktMs + n), f.step, n, policy.lanes.getValue(id), on.getValue(id))
            }
        }
        check(found.count { it.out } == bodies.size && found.count { !it.out } == bodies.size) { "a body did not cross the buffer" }
        found.filter { !it.out }.forEach {
            val paintedAt = painted.getValue(it.on.unitId).paintedAt
            need(paintedAt < it.time) { "${it.on.unitId} enters at ${STAMP.format(it.time)}, before its last coat at ${STAMP.format(paintedAt)}" }
        }
        return found
    }

    fun lifted(scenario: Scenario, crossings: List<Crossing>): List<Lifted> {
        val lift = scenario.lift ?: return emptyList()
        val edge = 2L * scenario.entering.size  // the crossings of a step lie within so many milliseconds
        need(lift.toLiftMs > edge && lift.liftMs > 0) { "toLiftMs is more than $edge and liftMs more than 0" }
        need(lift.toLiftMs + lift.liftMs + edge < scenario.taktMs) { "the lift needs ${lift.toLiftMs + lift.liftMs} ms for a body, more than a takt leaves" }
        return crossings.filter { it.out }.flatMap {
            val there = it.time.plusMillis(lift.toLiftMs)
            listOf(Lifted(false, there, it.on), Lifted(true, there.plusMillis(lift.liftMs), it.on))
        }
    }

    /**
     * CloudEvents 1.0 around EPCIS 2.0 ObjectEvents, one per line. The same input gives the same bytes.
     * With a lift every event names its equipment, and an arrival also says that the body is there from then on.
     */
    fun events(run: String, crossings: List<Crossing>, lift: LiftSpec? = null, lifted: List<Lifted> = emptyList()): String {
        class Line(val time: Instant, val type: String, val out: Boolean, val on: Entering, val place: String?, val lane: Crossing?)
        val lines = crossings.map { Line(it.time, "buffer", it.out, it.on, lift?.lanes?.getValue(it.lane), it) } +
            lifted.map { Line(it.time, "lift", it.out, it.on, lift!!.equipment, null) }
        return lines.sortedBy { it.time }.withIndex().joinToString("") { (i, c) ->
            val id = "%08d".format(i + 1)
            val time = STAMP.format(c.time)
            val data = linkedMapOf<String, Any>(
                "type" to "ObjectEvent", "eventID" to "urn:resequence-twin:event:$run:$id", "eventTime" to time, "recordTime" to time,
                "eventTimeZoneOffset" to "+00:00", "action" to "OBSERVE", "bizStep" to if (c.out) "departing" else "arriving",
                "epcList" to listOf(c.on.carrier, UNIT + c.on.unitId))
            if (c.place != null) {
                data["readPoint"] = mapOf("id" to c.place)
                if (!c.out) data["bizLocation"] = mapOf("id" to c.place)
            }
            if (c.lane != null) data["twin:buffer"] = linkedMapOf("lane" to c.lane.lane, "step" to c.lane.step, "ordinal" to c.lane.ordinal)
            JSON.writeValueAsString(linkedMapOf(
                "specversion" to "1.0", "id" to id, "source" to "urn:resequence-twin:$run", "type" to "resequence-twin.${c.type}.recorded",
                "time" to time, "dataschema" to if (lift == null) SCHEMA else SCHEMA_WITH_LIFT, "datacontenttype" to "application/json",
                "data" to data)) + "\n"
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun run(genealogyFile: Path, scenarioFile: Path, folder: Path): Int {
        val genealogy = Files.readAllBytes(genealogyFile)
        val input = Files.readAllBytes(scenarioFile)
        val scenario = scenario(String(input))
        val crossings = crossings(scenario, painted(String(genealogy), scenario.colourLayer))
        val lift = scenario.lift
        val lifted = lifted(scenario, crossings)
        val events = events(scenario.run, crossings, lift, lifted).toByteArray()
        val time = linkedMapOf<String, Any>("t0" to STAMP.format(scenario.t0), "taktMs" to scenario.taktMs, "rule" to "t0 + step * taktMs + ordinal")
        if (lift != null) time += linkedMapOf("toLiftMs" to lift.toLiftMs, "liftMs" to lift.liftMs, "liftRule" to "lane departure + toLiftMs, then + liftMs")
        val manifest = JSON.writeValueAsString(linkedMapOf(
            "dataschema" to if (lift == null) SCHEMA else SCHEMA_WITH_LIFT, "run" to scenario.run, "time" to time,
            "inputs" to linkedMapOf("genealogy" to sha256(genealogy), "scenario" to sha256(input)),
            "files" to linkedMapOf(EVENTS to linkedMapOf("sha256" to sha256(events), "events" to crossings.size + lifted.size)))) + "\n"
        Files.createDirectories(folder)
        Files.write(folder.resolve(EVENTS), events)
        Files.write(folder.resolve(MANIFEST), manifest.toByteArray())
        return crossings.size + lifted.size
    }
}

/** `<genealogy.jsonl> <scenario.json> <output folder>`. Exit code 2: the input is refused and nothing is written. */
fun main(args: Array<String>) {
    if (args.size != 3) {
        System.err.println("usage: <genealogy.jsonl> <scenario.json> <output folder>")
        exitProcess(2)
    }
    try {
        println("${BufferRun.run(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]))} events written to ${args[2]}")
    } catch (e: Exception) {
        if (e !is BadInput && e !is IllegalArgumentException && e !is java.io.IOException) throw e
        System.err.println("refused: ${e.message}")
        exitProcess(2)
    }
}
