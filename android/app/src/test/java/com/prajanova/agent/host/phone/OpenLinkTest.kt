package com.prajanova.agent.host.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OpenLinkTest {
    @Test fun allowsYoutubeWhatsappAndMapsLinks() {
        assertEquals("https://www.youtube.com/results?search_query=lofi", OpenLink.clean("https://www.youtube.com/results?search_query=lofi"))
        assertEquals("https://youtu.be/abc", OpenLink.clean("https://youtu.be/abc"))
        assertEquals("https://wa.me/919876543210?text=hi", OpenLink.clean("https://wa.me/919876543210?text=hi"))
        assertEquals("https://www.google.com/maps/search/?api=1&query=cafe", OpenLink.clean("https://www.google.com/maps/search/?api=1&query=cafe"))
    }

    @Test fun trimsAndKeepsOnlyTheFirstToken() {
        assertEquals("https://wa.me/1", OpenLink.clean("  https://wa.me/1  "))
        assertNull(OpenLink.clean("https://wa.me/1 and then"))
    }

    @Test fun encodesSpacesInTheQuery() {
        assertEquals("https://www.youtube.com/results?search_query=Hollywood+Sound", OpenLink.clean("https://www.youtube.com/results?search_query=Hollywood Sound"))
        assertNull(OpenLink.clean("https://evil.com ?x=youtube.com"))
    }

    @Test fun refusesOtherHostsSchemesAndTricks() {
        assertNull(OpenLink.clean("https://evil.com/youtube.com"))
        assertNull(OpenLink.clean("https://youtube.com.evil.com/x"))
        assertNull(OpenLink.clean("https://user@evil.com@youtube.com/"))
        assertNull(OpenLink.clean("http://www.youtube.com/"))
        assertNull(OpenLink.clean("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(OpenLink.clean("file:///sdcard/x"))
        assertNull(OpenLink.clean("tel:112"))
        assertNull(OpenLink.clean(""))
    }

    @Test fun isOfferedForLinkWordsAndIsNotCore() {
        assertTrue(OpenLink.triggers!!.containsMatchIn("play lofi on youtube"))
        assertTrue(!OpenLink.core)
        assertEquals("open_link", OpenLink.spec.name)
    }
}
