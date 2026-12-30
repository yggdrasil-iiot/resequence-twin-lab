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

    private fun MutableMap<String, Any>.comeAt(steps: List<Any>) {
        this["entering"] = units.mapIndexed { i, u -> mapOf("carrier" to "urn:sindri:skid:SK0${i + 1}", "unitId" to u, "step" to steps[i]) }
    }

    @Test
    fun `a body comes at its step and none leaves before the buffer has filled`() {
        val steps = listOf(0, 1, 2, 3, 5, 5, 8, 20)
        val all = crossings(scenario = scenario { comeAt(steps); this["releaseFrom"] = 3 })
        assertThat(all.filter { !it.out }.map { it.step }).isEqualTo(steps)
        val out = all.filter { it.out }
        assertThat(out.map { it.step }).isEqualTo(listOf(3, 4, 5, 6, 7, 8, 9, 20))
        assertThat(out.map { it.on.unitId }.dropLast(1)).isNotEqualTo(units.dropLast(1))
        for (u in units) assertThat(all.first { it.on.unitId == u && !it.out }.time).isBefore(all.first { it.on.unitId == u && it.out }.time)
    }

    @Test
    fun `a body need not be painted before the first one enters`() {
        val late = painted.dropLast(1) + coat(7, second = 59)
        val times: MutableMap<String, Any>.() -> Unit = { this["t0"] = "2026-11-09T00:00:30.000Z"; this["taktMs"] = 10000 }
        assertThat(crossings(lines(late), scenario { times(); comeAt((0..7).toList()) })).hasSize(16)
        assertThatThrownBy { crossings(lines(late), scenario { times(); comeAt(listOf(0, 1, 2, 2, 2, 2, 2, 2)) }) }.hasMessageContaining("before its last coat")
        assertThatThrownBy { crossings(lines(late), scenario(times)) }.hasMessageContaining("before its last coat")
    }

    @Test
    fun `without steps every body waits at the start`() {
        assertThat(crossings(scenario = scenario { comeAt(List(8) { 0 }); this["releaseFrom"] = 0 })).isEqualTo(crossings())
    }

    @Test
    fun `steps that do not fit are refused`() {
        fun refused(why: String, change: MutableMap<String, Any>.() -> Unit) =
            assertThatThrownBy { crossings(scenario = scenario(change)) }.isInstanceOf(BadInput::class.java).hasMessageContaining(why)
        refused("in the order in which they come") { comeAt(listOf(1, 0, 2, 3, 4, 5, 6, 7)) }
        refused("step is a whole number") { comeAt(listOf(-1, 0, 2, 3, 4, 5, 6, 7)) }
        refused("step is a whole number") { comeAt(listOf("0", 0, 2, 3, 4, 5, 6, 7)) }
        refused("releaseFrom is a whole number") { this["releaseFrom"] = 1.5 }
        refused("either every body has a step or none") {
            this["entering"] = units.mapIndexed { i, u -> mapOf("carrier" to "urn:sindri:skid:SK0${i + 1}", "unitId" to u) + if (i == 0) mapOf("step" to 0) else emptyMap() }
        }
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
    fun `the colour is that of the layer the scenario names`() {
        fun layer(name: String, coat: Map<String, Any>) =
            coat + ("sindri:paint" to (coat.getValue("sindri:paint") as Map<*, *>) + ("layer" to name))
        val layered = lines(listOf(made(0), layer("e-coat", coat(0, "grey", 20)), layer("base", coat(0, "red", 30)), layer("clear", coat(0, "clear", 40)),
            layer("base", coat(0, "blue", 50, 2)), layer("clear", coat(0, "clear", 55, 2))))
        val named = BufferRun.painted(layered, "base").values.single()
        assertThat(named.colour).isEqualTo("blue")
        assertThat(named.paintedAt).isEqualTo(java.time.Instant.parse("2026-11-09T00:00:55Z"))
        assertThat(BufferRun.painted(layered).values.single().colour).isEqualTo("clear")
        assertThatThrownBy { BufferRun.painted(layered, "primer") }.isInstanceOf(BadInput::class.java).hasMessageContaining("has no coat of primer")
        assertThat(BufferRun.scenario(scenario { this["colourLayer"] = "base" }).colourLayer).isEqualTo("base")
        assertThat(BufferRun.scenario(scenario()).colourLayer).isNull()
        assertThatThrownBy { BufferRun.scenario(scenario { this["colourLayer"] = 1 }) }.hasMessageContaining("colourLayer is a text")
    }

    @Test
    fun `the run uses the layer the scenario names`(@TempDir dir: Path) {
        fun layered(i: Int) = listOf("base" to colours[i], "clear" to "clear").mapIndexed { n, (name, colour) ->
            coat(i, colour, 20 + 10 * n).let { it + ("sindri:paint" to (it.getValue("sindri:paint") as Map<*, *>) + ("layer" to name)) }
        }
        val plain = Files.writeString(dir.resolve("plain.jsonl"), lines(painted))
        val layers = Files.writeString(dir.resolve("layers.jsonl"), lines(units.indices.map { made(it) } + units.indices.flatMap { layered(it) }))
        val input = Files.writeString(dir.resolve("plain.json"), scenario())
        val named = Files.writeString(dir.resolve("named.json"), scenario { this["colourLayer"] = "base" })
        BufferRun.run(plain, input, dir.resolve("plain"))
        BufferRun.run(layers, named, dir.resolve("named"))
        BufferRun.run(layers, input, dir.resolve("unnamed"))
        fun events(name: String) = Files.readString(dir.resolve("$name/${BufferRun.EVENTS}"))
        assertThat(events("named")).isEqualTo(events("plain"))
        assertThat(events("unnamed")).isNotEqualTo(events("plain"))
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

    private fun withLift(toLiftMs: Int = 15000, liftMs: Int = 20000, change: MutableMap<String, Any>.() -> Unit = {}) = scenario {
        this["lanes"] = (1..4).map { mapOf("id" to "L$it", "capacity" to 4, "equipment" to "site:pbs:lane$it") }
        this["lift"] = mapOf("equipment" to "site:pbs:lift1", "toLiftMs" to toLiftMs, "liftMs" to liftMs)
        change()
    }

    @Test
    fun `every body leaves its lane, comes to the lift and leaves it, one at a time`(@TempDir dir: Path) {
        val genealogy = Files.writeString(dir.resolve("genealogy.jsonl"), lines(painted))
        val input = Files.writeString(dir.resolve("scenario.json"), withLift())
        for (n in listOf("a", "b")) assertThat(BufferRun.run(genealogy, input, dir.resolve(n))).isEqualTo(32)
        val bytes = Files.readString(dir.resolve("a/${BufferRun.EVENTS}"))
        assertThat(bytes).isEqualTo(Files.readString(dir.resolve("b/${BufferRun.EVENTS}")))
        val events = bytes.trim().lines().map { json.readTree(it) }
        val schema = schema("docs/contracts/buffer-1.1.0.schema.json")
        for (e in events) {
            assertThat(schema.validate(e["data"])).isEmpty()
            assertThat(e["dataschema"].asText()).isEqualTo("urn:resequence-twin:schema:buffer:1.1.0")
            assertThat(e["type"].asText()).isEqualTo("resequence-twin.${if (e["data"].has("twin:buffer")) "buffer" else "lift"}.recorded")
        }
        assertThat(events.map { it["time"].asText() }).isSorted.doesNotHaveDuplicates()
        for (u in units) {
            val own = events.map { it["data"] }.filter { it["epcList"][1].asText().endsWith(u) }
            assertThat(own.map { it["bizStep"].asText() }).containsExactly("arriving", "departing", "arriving", "departing")
            val lane = own[0]["readPoint"]["id"].asText()
            assertThat(own.map { it["readPoint"]["id"].asText() }).containsExactly(lane, lane, "site:pbs:lift1", "site:pbs:lift1")
            assertThat(lane).isEqualTo("site:pbs:lane" + own[0]["twin:buffer"]["lane"].asText().drop(1))
            val at = own.map { java.time.Instant.parse(it["eventTime"].asText()).toEpochMilli() }
            assertThat(listOf(at[2] - at[1], at[3] - at[2])).containsExactly(15000L, 20000L)
        }
        var on = 0
        for (e in events.map { it["data"] }.filter { !it.has("twin:buffer") }) {
            on += if (e["bizStep"].asText() == "arriving") 1 else -1
            assertThat(on).isBetween(0, 1)
        }
    }

    @Test
    fun `a lift does not change what the buffer does`() {
        fun lanes(text: String) = BufferRun.scenario(text).let { BufferRun.crossings(it, BufferRun.painted(lines(painted))) }
        val without = scenario { this["lanes"] = (1..4).map { mapOf("id" to "L$it", "capacity" to 4) } }
        assertThat(lanes(withLift())).isEqualTo(lanes(without))
    }

    @Test
    fun `a lift that does not fit is refused`() {
        fun refused(why: String, text: String) = assertThatThrownBy {
            val s = BufferRun.scenario(text)
            BufferRun.lifted(s, BufferRun.crossings(s, BufferRun.painted(lines(painted))))
        }.isInstanceOf(BadInput::class.java).hasMessageContaining(why)
        refused("more than a takt leaves", withLift(100000, 80000))
        refused("toLiftMs is more than", withLift(16, 20000))
        refused("liftMs more than 0", withLift(15000, 0))
        refused("same equipment", withLift { this["lift"] = mapOf("equipment" to "site:pbs:lane1", "toLiftMs" to 15000, "liftMs" to 20000) })
        refused("not an equipment path", withLift { this["lanes"] = (1..4).map { mapOf("id" to "L$it", "capacity" to 4) } })
        refused("there is no lift", withLift { remove("lift") })
        refused("a lift has", withLift { this["lift"] = mapOf("equipment" to "site:pbs:lift1") })
    }

    @Test
    fun `the genealogy of these tests has the shape of the pinned contract`() {
        val schema = schema("docs/contracts/upstream/genealogy-1.1.0.schema.json")
        for (e in painted + load(0, 0)) assertThat(schema.validate(json.valueToTree<JsonNode>(e))).isEmpty()
    }

    private fun schema(path: String) = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(json.readTree(Path.of("..").resolve(path).toFile()))
}
