package com.resequencetwin.control.drift

import org.yaml.snakeyaml.Yaml
import java.io.File

/** Parses hermod's model/recipe-setpoints.yaml (the shared Git-canonical desired contract). */
object CanonicalSetpointsFile {
    data class Loaded(val endpoint: String, val setpoints: List<RecipeSetpoint>)

    fun load(path: String): Loaded = parse(File(path).readBytes())

    /** Parses canonical bytes the caller already read, so the same bytes can also be hashed. */
    @Suppress("UNCHECKED_CAST")
    fun parse(bytes: ByteArray): Loaded {
        val root = Yaml().load<Map<String, Any?>>(bytes.inputStream())
        val endpoint = root["endpoint"] as String
        val raw = root["setpoints"] as Map<String, Map<String, Any?>>
        val setpoints = raw.map { (key, e) ->
            RecipeSetpoint(
                key = key,
                nodeId = e["nodeId"] as String,
                desired = (e["desired"] as Number).toDouble(),
                tolerance = (e["tolerance"] as? Number)?.toDouble() ?: 1.0,
            )
        }
        return Loaded(endpoint, setpoints)
    }
}
