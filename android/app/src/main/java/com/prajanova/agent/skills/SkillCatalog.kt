package com.prajanova.agent.skills

import android.content.res.AssetManager
import com.prajanova.agent.core.CoreHolder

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
    fun forApp(text: String): Skill? = CoreHolder.skillsForApp(skills, text)

    /** One line per skill, `- <id>: <description>`; empty when there are no skills. */
    fun index(): String = CoreHolder.skillsIndex(skills)

    companion object {
        val EMPTY = SkillCatalog(emptyList())
        const val MAX_BODY_CHARS = 1_200
        const val DIR = "skills"
        const val FILE = "SKILL.md"
    }
}

/**
 * Parses `---` / `key: value` lines / `---` followed by the body. Null when malformed, the id is invalid,
 * the description is empty or the body is over [SkillCatalog.MAX_BODY_CHARS]. Unknown tool names are dropped.
 */
fun parseSkill(id: String, text: String, knownTools: Set<String>): Skill? =
    CoreHolder.parseSkill(id, text, knownTools)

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
