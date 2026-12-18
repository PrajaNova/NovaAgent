package com.prajanova.agent.brain

import com.prajanova.agent.agent.ToolRegistry
import com.prajanova.agent.skills.Skill
import com.prajanova.agent.skills.SkillCatalog
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)
    private val specs = ToolRegistry().specs

    @Test fun toolRulesTellTheModelToActNotAsk() {
        val p = Prompts.system(now, Prompts.toolsFor(specs, "set an alarm"))
        assertTrue(p, "call it right away" in p)
        assertTrue(p, "Don't ask" in p)
    }

    @Test fun fileGuidanceOnlyWhenFileToolsAreOffered() {
        val files = Prompts.system(now, Prompts.toolsFor(specs, "show my screenshots"))
        assertTrue(files, "kind=screenshot" in files)
        assertTrue(files, "then open_file with the first path" in files)
        assertTrue(files, "never copy file names or paths" in files)
        val alarm = Prompts.system(now, Prompts.toolsFor(specs, "set an alarm"))
        assertFalse(alarm, "screenshot" in alarm)

    }

    @Test fun openingWordsOfferOpenFile() {
        assertTrue(Prompts.toolsFor(specs, "open my latest photo").any { it.name == "open_file" })
        assertTrue(Prompts.toolsFor(specs, "show my screenshots").any { it.name == "open_file" })
    }

    private val catalog = SkillCatalog(listOf(Skill("find_my_file", "Find my file", "Find a file.", listOf("find_files"), "1. Go.")))

    @Test fun indexAppearsWhenSkillsExist() {
        val tools = Prompts.toolsFor(specs, "hello", catalog)
        assertTrue(tools.any { it.name == "skill_read" })
        val p = Prompts.system(now, tools, catalog)
        assertTrue(p, "call the tool skill_read with id set to the skill id (not a tool of its own), then follow its steps:\n- find_my_file: Find a file." in p)
    }

    @Test fun noIndexWhenNoSkills() {
        val tools = Prompts.toolsFor(specs, "hello")
        assertFalse(tools.any { it.name == "skill_read" })
        assertFalse(Prompts.system(now, tools).contains("Skills:"))
        // Skills exist but skill_read was trimmed away: no index either.
        assertFalse(Prompts.system(now, tools.filter { it.name != "skill_read" }, catalog).contains("Skills:"))
    }

    @Test fun skillReadComesRightAfterTheAskedForToolsSoATrimKeepsItLast() {
        val names = Prompts.toolsFor(specs, "where is my latest screenshot", catalog).map { it.name }
        val firstCore = names.indexOfFirst { it !in setOf("find_files", "open_file", "read_file", "web_search") }
        assertEquals(names.toString(), "skill_read", names[firstCore])
    }
}
