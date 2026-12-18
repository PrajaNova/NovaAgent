package com.prajanova.agent.core

import java.time.LocalDateTime

object Prompts {
    fun system(
        now: LocalDateTime,
        tools: List<ToolSpec> = emptyList(),
        skills: SkillCatalog = SkillCatalog.EMPTY,
        active: Skill? = null,
        facts: String = "",
        summary: String = "",
    ): String = CoreHolder.promptsSystem(now.toString(), tools, skills.skills, active, facts, summary)

    fun toolsFor(specs: List<ToolSpec>, text: String, skills: SkillCatalog = SkillCatalog.EMPTY): List<ToolSpec> =
        CoreHolder.promptsToolsFor(specs, text, skills.skills)
}
