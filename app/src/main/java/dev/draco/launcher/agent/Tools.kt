package dev.draco.launcher.agent

enum class Risk { SAFE, CONFIRM }

/** TIME_HHMM is "HH:mm" 24h. DATETIME is ISO "yyyy-MM-ddTHH:mm" local time. */
enum class ParamType { STRING, INT, TIME_HHMM, DATETIME, ENUM }

data class ParamSpec(
    val name: String,
    val type: ParamType,
    val description: String,
    val required: Boolean = true,
    val enumValues: List<String> = emptyList(),
)

data class ToolSpec(
    val name: String,
    val description: String,
    val params: List<ParamSpec>,
    val risk: Risk = Risk.SAFE,
)

data class ToolCall(val tool: String, val args: Map<String, String>)

enum class Source { LOCAL }

sealed interface AgentOutcome {
    data class Actions(val calls: List<ToolCall>, val source: Source) : AgentOutcome
    data class Answer(val text: String, val source: Source) : AgentOutcome
    data class Failure(val message: String) : AgentOutcome
}
