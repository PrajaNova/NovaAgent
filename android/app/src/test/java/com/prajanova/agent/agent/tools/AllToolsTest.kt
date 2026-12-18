package com.prajanova.agent.agent.tools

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
    fun theAlwaysOfferedToolsAreCore() {
        assertEquals(setOf("open_app", "set_alarm", "set_timer", "skill_read"), ALL_TOOLS.filter { it.core }.map { it.spec.name }.toSet())
    }

    private fun offeredFor(text: String) = com.prajanova.agent.brain.Prompts.toolsFor(ALL_TOOLS.map { it.spec }, text).map { it.name }

    @Test
    fun screenshotsMeanFilesNotScreenControl() {
        val offered = offeredFor("delete all my screenshots")
        assertTrue(offered.toString(), "delete_files" in offered && "find_files" in offered)
        assertTrue(offered.toString(), offered.none { it.startsWith("screen_") || it == "read_screen" })
    }

    @Test
    fun screenWordsOfferScreenTools() {
        assertTrue("read_screen" in offeredFor("what is on my screen"))
        assertTrue("use_app" in offeredFor("tap the fastest route"))
    }

    @Test
    fun askingForMoreThanOpeningAnAppOffersUseApp() {
        assertTrue("use_app" in offeredFor("open the Calculator app then read the screen and tap 5"))
        // Opening the app first would hide the approval card behind it.
        assertTrue("open_app" !in offeredFor("open the Calculator app then read the screen and tap 5"))
        assertTrue("open_settings" !in offeredFor("open Settings and scroll to the bottom"))
        assertTrue("open_app" in offeredFor("open Chrome"))
        assertTrue("use_app" !in offeredFor("open Chrome"))
        assertTrue("screen_confirm" !in offeredFor("tap confirm on the screen"))
    }

    @Test
    fun onlyPhotosVideosAndAudioCanGoToTheTrash() {
        assertTrue(trashable("image/png") && trashable("video/mp4") && trashable("audio/mpeg"))
        assertTrue(!trashable("application/pdf") && !trashable("text/plain"))
    }

    @Test
    fun routeOptionsKeepTimesDistancesAndViaLines() {
        val labels = listOf("Directions", "Your location", "25 min", "12 km", "via NH48", "1 h 5 min", "Start", "via Ring Rd", "25 min")
        assertEquals(listOf("25 min", "12 km", "via NH48", "1 h 5 min", "via Ring Rd"), CompareRoutes.routeOptions(labels))
    }

    @Test
    fun routeQuestionsOfferCompareRoutes() {
        assertTrue("compare_routes" in offeredFor("what is the fastest route to the airport"))
        assertTrue("compare_routes" in offeredFor("how long to drive to work"))
        assertTrue("compare_routes" !in offeredFor("open camera"))
    }

    @Test
    fun severalMatchingPlacesAreListedForTheUserToChoose() {
        val labels = listOf("Choose destination", "Close", "button", "Layers", "Singapore Changi Airport", "Directions to Singapore Changi Airport", "T1 Arrival")
        assertEquals(listOf("Singapore Changi Airport", "T1 Arrival"), CompareRoutes.placeChoices(labels))
        assertTrue(CompareRoutes.placeChoices(listOf("25 min", "via NH48")).isEmpty())
    }

    @Test
    fun mapsRouteCardsWinOverGenericLines() {
        val labels = listOf(
            "Alternate route 19 minutes via Balestier Rd, no tolls",
            "Selected route 14 minutes via Balestier Rd and Republic Ave, has tolls",
            "Driving mode: 14 minutes", "14 min", "(6.1\u00a0km)", "Walking mode: 1 hour 29 minutes",
        )
        assertEquals(
            listOf(
                "Selected: 14 minutes via Balestier Rd and Republic Ave, has tolls",
                "Alternative: 19 minutes via Balestier Rd, no tolls",
            ),
            CompareRoutes.routeOptions(labels).map { it.replace(" 6.1\u00a0km", "") },
        )
    }

    @Test
    fun busQuestionsOfferCompareRoutes() {
        assertTrue("compare_routes" in offeredFor("which bus goes to Changi Airport"))
    }

    @Test
    fun mapsTransitCardsNameTheBusAndWhenItLeaves() {
        val labels = listOf(
            "Public transport mode: 1 hour 16 minutes", "Refresh", "Duration 1 hr 17 min", "1h", "17m", "11:23 \u2013 12:39",
            "Walk for 5 min, then Bus, \u200b145, then Walk for 5 min, then Underground, \u200bEW", "5", "145",
            "in 6 min (live) from Bef Balestier Plaza Also scheduled at 11:37, 11:52",
            "Duration 1 hr 16 min", "11:24 \u2013 12:39", "Walk for 5 min, then Bus, \u200b130, then Underground, \u200bEW",
            "in 7 min (live) from Bef Balestier Plaza Also in 17 min (live)", "Your location",
        )
        val out = CompareRoutes.routeOptions(labels)
        assertEquals(2, out.size)
        assertTrue(out[0], out[0].startsWith("1 hr 17 min (11:23\u201312:39)") && "Bus 145" in out[0] && "in 6 min (live) from Bef Balestier Plaza" in out[0])
        assertTrue(out[1], "Bus 130" in out[1])
    }
}
