package dev.draco.launcher.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllToolsTest {
    @Test
    fun everyToolHasAUniqueName() {
        assertEquals(ALL_TOOLS.size, ALL_TOOLS.map { it.spec.name }.toSet().size)
    }

    @Test
    fun callAndMessageAreContactTools() {
        assertTrue(Call is ContactTool)
        assertTrue(Message is ContactTool)
        assertEquals(setOf("phone_call", "message"), ALL_TOOLS.filterIsInstance<ContactTool>().map { it.spec.name }.toSet())
    }

    @Test
    fun theThreeAlwaysOfferedToolsAreCore() {
        assertEquals(setOf("open_app", "set_alarm", "set_timer"), ALL_TOOLS.filter { it.core }.map { it.spec.name }.toSet())
    }

    private fun offeredFor(text: String) = dev.draco.launcher.brain.Prompts.toolsFor(ALL_TOOLS.map { it.spec }, text).map { it.name }

    @Test
    fun screenshotsMeanFilesNotScreenControl() {
        val offered = offeredFor("delete all my screenshots")
        assertTrue(offered.toString(), "delete_files" in offered && "find_files" in offered)
        assertTrue(offered.toString(), offered.none { it.startsWith("screen_") || it == "read_screen" })
    }

    @Test
    fun screenWordsOfferScreenTools() {
        assertTrue("read_screen" in offeredFor("what is on my screen"))
        assertTrue("screen_tap" in offeredFor("tap the fastest route"))
    }

    @Test
    fun onlyPhotosVideosAndAudioCanGoToTheTrash() {
        assertTrue(trashable("image/png") && trashable("video/mp4") && trashable("audio/mpeg"))
        assertTrue(!trashable("application/pdf") && !trashable("text/plain"))
    }
}
