package dev.draco.launcher.agent.cloud

import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import java.math.BigDecimal

/** Shared helpers for the cloud backends' tool schemas and argument decoding. */
internal object CloudTools {
    /** JSON-schema property for [p]: INT → integer, ENUM → string + enum, others → string with the format in the description. */
    fun property(p: ParamSpec): Map<String, Any> = when (p.type) {
        ParamType.INT -> mapOf("type" to "integer", "description" to p.description)
        ParamType.ENUM -> mapOf("type" to "string", "description" to p.description, "enum" to p.enumValues)
        ParamType.STRING -> mapOf("type" to "string", "description" to p.description)
        ParamType.TIME_HHMM -> mapOf("type" to "string", "description" to "${p.description} (format HH:mm, 24-hour)")
        ParamType.DATETIME ->
            mapOf("type" to "string", "description" to "${p.description} (format yyyy-MM-ddTHH:mm, local time)")
    }

    /** "600", "600.0" and "6E+2" all become "600"; non-numbers are returned unchanged. */
    fun plainNumber(raw: String): String =
        try {
            BigDecimal(raw).stripTrailingZeros().toPlainString()
        } catch (e: NumberFormatException) {
            raw
        }
}
