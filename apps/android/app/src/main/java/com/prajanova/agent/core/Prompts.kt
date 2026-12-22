package com.prajanova.agent.core

import java.time.LocalDateTime

object Prompts {
    fun system(
        now: LocalDateTime,
        tools: List<ToolSpec> = emptyList(),
        skills: SkillCatalog = SkillCatalog.EMPTY,
        active: List<Skill> = emptyList(),
        facts: String = "",
        summary: String = "",
    ): String = CoreHolder.promptsSystem(now.toString(), tools, skills.skills, active, facts, summary)
}
