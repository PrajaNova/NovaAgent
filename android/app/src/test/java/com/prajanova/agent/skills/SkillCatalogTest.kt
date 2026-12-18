package com.prajanova.agent.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.prajanova.agent.agent.tools.ALL_TOOLS
import java.io.File
import org.junit.Test

class SkillCatalogTest {
    private val known = setOf("find_files", "open_file", "device_info")

    private fun md(description: String = "Find a file.", tools: String = "find_files, open_file", body: String = "1. Do it.") =
        "---\nname: Find my file\ndescription: $description\ntools: $tools\n---\n\n$body\n\n"

    @Test fun parsesFrontMatterAndBody() {
        val s = parseSkill("find_my_file", md(), known)!!
        assertEquals("find_my_file", s.id)
        assertEquals("Find my file", s.name)
        assertEquals("Find a file.", s.description)
        assertEquals(listOf("find_files", "open_file"), s.tools)
        assertEquals("1. Do it.", s.body)
    }

    @Test fun unknownToolIsDropped() {
        val s = parseSkill("x", md(tools = "find_files, launch_missiles"), known)!!
        assertEquals(listOf("find_files"), s.tools)
    }

    @Test fun missingDescriptionIsNull() {
        assertNull(parseSkill("x", md(description = ""), known))
    }

    @Test fun bodyOver1200CharsIsNull() {
        assertNull(parseSkill("x", md(body = "a".repeat(1201)), known))
        assertNotNull(parseSkill("x", md(body = "a".repeat(1200)), known))
    }

    @Test fun badIdIsNull() {
        assertNull(parseSkill("Bad Id", md(), known))
    }

    @Test fun noFrontMatterIsNull() {
        assertNull(parseSkill("x", "just text", known))
    }

    @Test fun indexListsOneLinePerSkill() {
        val c = SkillCatalog(listOf(parseSkill("find_my_file", md(), known)!!, parseSkill("b", md("Other."), known)!!))
        assertEquals("- find_my_file: Find a file.\n- b: Other.", c.index())
        assertEquals(listOf("find_my_file", "b"), c.ids)
        assertEquals("b", c.get("b")!!.id)
        assertNull(c.get("zzz"))
    }

    @Test fun appsKeyIsParsedAndMatchesWholeWordsOnly() {
        val yt = parseSkill("youtube", md().replace("tools: ", "apps: YouTube, you tube\ntools: "), known)!!
        assertEquals(listOf("youtube", "you tube"), yt.apps)
        val c = SkillCatalog(listOf(yt, parseSkill("other", md(), known)!!))
        assertEquals("youtube", c.forApp("Play lofi on YouTube")!!.id)
        assertEquals("youtube", c.forApp("open you tube please")!!.id)
        assertNull(c.forApp("my youtubers list"))
        assertNull(c.forApp("set an alarm"))
    }

    @Test fun emptyCatalogIndexIsEmpty() {
        assertEquals("", SkillCatalog.EMPTY.index())
    }

    @Test fun shippedSkillsAllParse() {
        val root = listOf(File("src/main/assets/skills"), File("app/src/main/assets/skills")).firstOrNull { it.isDirectory } ?: File("src/main/assets/skills")
        val folders = root.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
        assertTrue("no skill folders in ${root.absolutePath}", folders.isNotEmpty())
        val names = ALL_TOOLS.map { it.spec.name }.toSet()
        assertEquals(11, folders.size)
        for (dir in folders) {
            val file = File(dir, "SKILL.md")
            assertTrue("${dir.name}: no SKILL.md", file.isFile)
            val skill = parseSkill(dir.name, file.readText(), names)
            assertNotNull("${dir.name} does not parse", skill)
            // Every declared tool exists (parseSkill drops unknown names, so compare with the file's own list).
            val declared = Regex("(?m)^tools:\\s*(.*)$").find(file.readText())!!.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            assertEquals("${dir.name}: unknown tool names", declared, skill!!.tools)
        }
    }

    @Test fun appSkillsStartFromTheAppName() {
        val root = listOf(File("src/main/assets/skills"), File("app/src/main/assets/skills")).first { it.isDirectory }
        val names = ALL_TOOLS.map { it.spec.name }.toSet()
        val c = SkillCatalog(root.listFiles { f -> f.isDirectory }!!.sortedBy { it.name }.mapNotNull { parseSkill(it.name, File(it, "SKILL.md").readText(), names) })
        assertEquals("youtube", c.forApp("play lofi beats on youtube")!!.id)
        assertEquals("maps", c.forApp("show cafes in Google Maps")!!.id)
        assertEquals("gmail", c.forApp("any new mail in gmail")!!.id)
        assertEquals("whatsapp", c.forApp("whatsapp my sister hi")!!.id)
        assertNull(c.forApp("what is the weather"))
    }
}
