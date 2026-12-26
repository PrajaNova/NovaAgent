package com.prajanova.agent.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** A picked skill's `tool.action` limits must survive the Kotlin copy of the skill, or the core never sees them. */
class SkillActionsTest {
    private val text = """
        ---
        name: Plan a trip
        description: A trip planned for you.
        tools: web.search, notes.save, clock.reminder
        pickable: true
        hint: Where to?
        ---
        1. Plan the trip.
    """.trimIndent()

    @Test
    fun parsedSkillKeepsActions() {
        val known = setOf("web_search", "fetch_page", "note", "list_notes", "delete_note", "remind", "set_alarm", "set_timer")
        val skill = parseSkill("plan_a_trip", text, known)!!
        assertEquals(listOf("web", "notes", "clock"), skill.tools)
        assertEquals(listOf("web.search", "notes.save", "clock.reminder"), skill.actions)
    }

    @Test
    fun actionsSurviveTheRoundTripToTheCore() {
        val skill = Skill("x", "X", "d", listOf("web"), "1. Do.", pickable = true, actions = listOf("web.search"))
        assertEquals(skill, skill.toFfi().toKt())
    }
}
