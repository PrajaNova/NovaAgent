package com.prajanova.agent.skills

import android.content.res.AssetManager

/** A skill: a short Markdown plan the model reads on demand. [tools] are the only tools it may use. */
data class Skill(
    val id: String,
    val name: String,
    val description: String,
    val tools: List<String>,
    val body: String,
    /** App names (lowercase) that make this skill start by itself when the user's message says one. */
    val apps: List<String> = emptyList(),
)

/** The skills the app ships, in order. The model sees [index] and reads a body with `skill_read`. */
class SkillCatalog(val skills: List<Skill>) {
    private val byId = skills.associateBy { it.id }

    val ids: List<String> get() = skills.map { it.id }

    fun get(id: String): Skill? = byId[id]

    /** The skill whose app the [text] names (a whole word, any case), or null. The first skill in order wins. */
    fun forApp(text: String): Skill? {
        val t = text.lowercase()
        return skills.firstOrNull { s -> s.apps.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(t) } }
    }

    /** One line per skill, `- <id>: <description>`; empty when there are no skills. */
    fun index(): String = skills.joinToString("\n") { "- ${it.id}: ${it.description}" }

    companion object {
        val EMPTY = SkillCatalog(emptyList())
        const val MAX_BODY_CHARS = 1_200
        const val DIR = "skills"
        const val FILE = "SKILL.md"
    }
}

private val ID_RE = Regex("[a-z0-9_]+")

/**
 * Parses `---` / `key: value` lines / `---` followed by the body. Null when malformed, the id is invalid,
 * the description is empty or the body is over [SkillCatalog.MAX_BODY_CHARS]. Unknown tool names are dropped.
 */
fun parseSkill(id: String, text: String, knownTools: Set<String>): Skill? {
    if (!ID_RE.matches(id)) return null
    val lines = text.trim().lines()
    if (lines.firstOrNull()?.trim() != "---") return null
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
    if (end < 0) return null
    val front = lines.subList(1, end + 1).mapNotNull { line ->
        val i = line.indexOf(':')
        if (i < 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
    }.toMap()
    val body = lines.drop(end + 2).joinToString("\n").trim()
    val description = front["description"].orEmpty()
    if (description.isEmpty() || body.isEmpty() || body.length > SkillCatalog.MAX_BODY_CHARS) return null
    val tools = front["tools"].orEmpty().split(',').map { it.trim() }.filter { it in knownTools }
    val apps = front["apps"].orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    return Skill(id, front["name"]?.ifEmpty { null } ?: id, description, tools, body, apps)
}

/** Reads `skills/<id>/SKILL.md` from [assets]; every skipped folder is reported to [log]. */
fun SkillCatalog.Companion.fromAssets(
    assets: AssetManager,
    knownTools: Set<String>,
    log: (String) -> Unit,
): SkillCatalog {
    val folders = try {
        assets.list(SkillCatalog.DIR).orEmpty().sorted()
    } catch (e: java.io.IOException) {
        log("skills: cannot list assets: ${e.message}")
        return EMPTY
    }
    val skills = folders.mapNotNull { id ->
        val text = try {
            assets.open("${SkillCatalog.DIR}/$id/${SkillCatalog.FILE}").use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (_: java.io.IOException) {
            log("skills: skipped '$id': no ${SkillCatalog.FILE}")
            return@mapNotNull null
        }
        parseSkill(id, text, knownTools).also { if (it == null) log("skills: skipped '$id': malformed") }
    }
    return SkillCatalog(skills)
}
