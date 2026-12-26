package com.resequencetwin.control.buffer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** The genealogy here is written by hand in the shape sindri publishes; the pinned schema checks that shape. */
class BufferRunTest {
    private val json = ObjectMapper()
    private val colours = listOf("red", "red", "blue", "blue", "red", "white", "blue", "white")
    private val units = colours.indices.map { "UNIT%013d".format(it + 1) }
    private val target = listOf(2, 0, 5, 3, 1, 6, 4, 7).map { units[it] }

    private var serial = 0
    private fun event(time: String, vararg fields: Pair<String, Any>): Map<String, Any> = linkedMapOf<String, Any>(
        "eventID" to "urn:sindri:event:m2:%08d".format(++serial), "eventTime" to time, "recordTime" to time, "eventTimeZoneOffset" to "+00:00") + fields

    private fun made(i: Int) = event("2026-11-09T00:00:10.%03dZ".format(i), "type" to "TransformationEvent",
        "inputEPCList" to listOf("urn:sindri:panel:P$i"), "outputEPCList" to listOf("urn:sindri:unit:${units[i]}"),
        "ilmd" to mapOf("sindri:model" to if (i % 2 == 0) "sedan" else "wagon"))

    private fun coat(i: Int, colour: String = colours[i], second: Int = 20, number: Int = 1) =
        event("2026-11-09T00:00:%02d.%03dZ".format(second, i), "type" to "ObjectEvent", "action" to "OBSERVE", "bizStep" to "other",
            "epcList" to listOf("urn:sindri:unit:${units[i]}"),
            "sindri:paint" to mapOf("carrier" to "urn:sindri:skid:SK0${i + 1}", "batches" to listOf("urn:sindri:paint:B1"), "colour" to colour, "coat" to number))

    private fun load(i: Int, on: Int) = event("2026-11-09T00:00:15.%03dZ".format(i), "type" to "AggregationEvent", "action" to "ADD",
        "bizStep" to "loading", "parentID" to "urn:sindri:skid:SK0${on + 1}", "childEPCs" to listOf("urn:sindri:unit:${units[i]}"))

    private fun lines(events: List<Map<String, Any>>) =
        events.joinToString("") { json.writeValueAsString(mapOf("specversion" to "1.0", "data" to it)) + "\n" }

    private val painted = units.indices.map { made(it) } + units.indices.map { coat(it) }

    private fun scenario(change: MutableMap<String, Any>.() -> Unit = {}): String = json.writeValueAsString(linkedMapOf<String, Any>(
        "run" to "test", "t0" to "2026-11-09T00:10:00.000Z", "taktMs" to 180000, "policy" to "dynamic",
        "lanes" to (1..3).map { mapOf("id" to "L$it", "capacity" to 10) },
        "entering" to units.mapIndexed { i, u -> mapOf("carrier" to "urn:sindri:skid:SK0${i + 1}", "unitId" to u) },
        "assemblyOrder" to target).apply(change))

    private fun crossings(genealogy: String = lines(painted), scenario: String = scenario()) =
        BufferRun.crossings(BufferRun.scenario(scenario), BufferRun.painted(genealogy))

    @Test
    fun `every body goes in once and out once, in another order`() {
        val all = crossings()
        assertThat(all.filter { !it.out }.map { it.on.unitId }).isEqualTo(units)
        assertThat(all.filter { it.out }.map { it.on.unitId }).containsExactlyInAnyOrderElementsOf(units).isNotEqualTo(units)
        for (u in units) assertThat(all.first { it.on.unitId == u && !it.out }.time).isBefore(all.first { it.on.unitId == u && it.out }.time)
        assertThat(all.map { it.time }).isSorted.doesNotHaveDuplicates()
    }

    @Test
    fun `a lane is first in first out and never holds more than it can`() {
        val all = crossings(scenario = scenario { this["lanes"] = (1..3).map { mapOf("id" to "L$it", "capacity" to 1) } })
        val inside = mutableMapOf<String, ArrayDeque<String>>()
        for (c in all) {
            val lane = inside.getOrPut(c.lane) { ArrayDeque() }
            if (c.out) assertThat(lane.removeFirst()).isEqualTo(c.on.unitId) else lane.addLast(c.on.unitId)
            assertThat(lane.size).isLessThanOrEqualTo(1)
        }
        assertThat(all.filter { !it.out }.map { it.on.unitId }).isEqualTo(units)
        assertThat(all.filter { !it.out }.map { it.step }.toSet()).hasSizeGreaterThan(1)
    }

    @Test
    fun `the time follows from the step`() {
        for (c in crossings()) {
            assertThat(c.time.toEpochMilli() - java.time.Instant.parse("2026-11-09T00:10:00Z").toEpochMilli()).isEqualTo(c.step * 180000L + c.ordinal)
        }
    }

    @Test
    fun `the colour is the last valid coat`() {
        val first = coat(0, "red")
        val declared = first + ("errorDeclaration" to mapOf("declarationTime" to "2026-11-09T00:05:00.000Z", "reason" to "incorrect_data"))
        assertThat(BufferRun.painted(lines(listOf(made(0), first, coat(0, "blue", 30, 2)))).values.single().colour).isEqualTo("blue")
        val later = coat(0, "white", 40, 3)
        assertThat(BufferRun.painted(lines(listOf(made(0), first, later,
            later + ("errorDeclaration" to declared.getValue("errorDeclaration"))))).values.single().colour).isEqualTo("red")
        assertThat(BufferRun.painted(lines(listOf(made(0), first, declared)))).isEmpty()
    }

    @Test
    fun `the MES loads do not reach the output`() {
        val straight = painted + units.indices.map { load(it, it) }
        val swapped = painted + units.indices.map { load(it, if (it == 0) 1 else if (it == 1) 0 else it) }
        assertThat(BufferRun.events("test", crossings(lines(straight)))).isEqualTo(BufferRun.events("test", crossings(lines(swapped))))
    }

    @Test
    fun `a swap on the floor is published as it is`() {
        val swapped = scenario {
            this["entering"] = units.mapIndexed { i, u -> mapOf("carrier" to "urn:sindri:skid:SK0${if (i == 0) 2 else if (i == 1) 1 else i + 1}", "unitId" to u) }
        }
        val skids = crossings(scenario = swapped).filter { it.out }.associate { it.on.unitId to it.on.carrier }
        assertThat(skids[units[0]]).endsWith("SK02")
        assertThat(skids[units[1]]).endsWith("SK01")
    }

    @Test
    fun `input that does not describe a run is refused`() {
        fun refused(why: String, genealogy: String = lines(painted), change: MutableMap<String, Any>.() -> Unit = {}) {
            assertThatThrownBy { crossings(genealogy, scenario(change)) }.isInstanceOf(BadInput::class.java).hasMessageContaining(why)
        }
        val entering = units.mapIndexed { i, u -> mapOf("carrier" to "urn:sindri:skid:SK0${i + 1}", "unitId" to u) }
        refused("not painted: [${units[7]}]", lines(painted.dropLast(1)))
        refused("painted but not entering: [${units[7]}]") { this["entering"] = entering.dropLast(1) }
        refused("enters twice") { this["entering"] = entering + entering[0] }
        refused("a skid enters twice") { this["entering"] = entering.dropLast(1) + mapOf("carrier" to "urn:sindri:skid:SK01", "unitId" to units[7]) }
        refused("is not a skid") { this["entering"] = entering.dropLast(1) + mapOf("carrier" to "SK08", "unitId" to units[7]) }
        refused("assemblyOrder") { this["assemblyOrder"] = target.dropLast(1) + target[0] }
        refused("before its last coat") { this["t0"] = "2026-11-09T00:00:20.000Z" }
        refused("no model", lines(painted.drop(1)))
        refused("policy is") { this["policy"] = "random" }
        refused("exactly the fields") { this["speed"] = 1 }
        refused("taktMs") { this["taktMs"] = 10 }
        refused("not a UTC time") { this["t0"] = "yesterday" }
    }

    @Test
    fun `two runs write the same bytes and every event fits its schema`(@TempDir dir: Path) {
        val genealogy = Files.writeString(dir.resolve("genealogy.jsonl"), lines(painted))
        val input = Files.writeString(dir.resolve("scenario.json"), scenario())
        for (n in listOf("a", "b")) assertThat(BufferRun.run(genealogy, input, dir.resolve(n))).isEqualTo(16)
        for (f in listOf(BufferRun.EVENTS, BufferRun.MANIFEST)) {
            assertThat(Files.readAllBytes(dir.resolve("a/$f"))).isEqualTo(Files.readAllBytes(dir.resolve("b/$f")))
        }
        val text = Files.readString(dir.resolve("a/${BufferRun.EVENTS}"))
        assertThat(text).doesNotContain("\r")
        val events = text.trim().lines().map { json.readTree(it) }
        val schema = schema("docs/contracts/buffer-1.0.0.schema.json")
        for (e in events) assertThat(schema.validate(e["data"])).isEmpty()
        assertThat(schema.validate((events[0]["data"].deepCopy<JsonNode>() as com.fasterxml.jackson.databind.node.ObjectNode).put("readPoint", "x"))).isNotEmpty
    }

    @Test
    fun `the genealogy of these tests has the shape of the pinned contract`() {
        val schema = schema("docs/contracts/upstream/genealogy-1.1.0.schema.json")
        for (e in painted + load(0, 0)) assertThat(schema.validate(json.valueToTree<JsonNode>(e))).isEmpty()
    }

    private fun schema(path: String) = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(json.readTree(Path.of("..").resolve(path).toFile()))
}
