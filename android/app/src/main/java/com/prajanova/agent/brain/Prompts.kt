package com.prajanova.agent.brain

import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.skills.Skill
import com.prajanova.agent.skills.SkillCatalog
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
