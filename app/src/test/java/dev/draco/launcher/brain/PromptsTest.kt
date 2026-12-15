package dev.draco.launcher.brain

import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.brain.dialect.GemmaDialect
import dev.draco.launcher.brain.dialect.QwenDialect
import java.time.LocalDateTime
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {
    private val now = LocalDateTime.of(2026, 12, 15, 10, 0)
    private val specs = ToolRegistry().specs

    @Test fun toolRulesTellTheModelToActNotAsk() {
        val p = Prompts.system(now, Prompts.toolsFor(specs, "set an alarm"), QwenDialect)
        assertTrue(p, "call it right away" in p)
        assertTrue(p, "Don't ask" in p)
    }

    @Test fun fileGuidanceOnlyWhenFileToolsAreOffered() {
        val files = Prompts.system(now, Prompts.toolsFor(specs, "show my screenshots"), QwenDialect)
        assertTrue(files, "\"kind\": \"screenshot\"" in files)
        // Every example is a complete tagged call: the model copies examples literally.
        assertTrue(files, "<tool_call>\n{\"name\": \"open_file\", \"arguments\": {\"path\":" in files)
        assertTrue(files, "never copy file names or paths" in files)
        val alarm = Prompts.system(now, Prompts.toolsFor(specs, "set an alarm"), QwenDialect)
        assertFalse(alarm, "screenshot" in alarm)

        val gemmaFiles = Prompts.system(now, Prompts.toolsFor(specs, "show my screenshots"), GemmaDialect)
        assertTrue(gemmaFiles, "<|tool_call>call:find_files{kind:<|\"|>screenshot<|\"|>}<tool_call|>" in gemmaFiles)
        assertFalse(gemmaFiles, "<tool_call>" in gemmaFiles)
    }

    @Test fun openingWordsOfferOpenFile() {
        assertTrue(Prompts.toolsFor(specs, "open my latest photo").any { it.name == "open_file" })
        assertTrue(Prompts.toolsFor(specs, "show my screenshots").any { it.name == "open_file" })
    }
}
