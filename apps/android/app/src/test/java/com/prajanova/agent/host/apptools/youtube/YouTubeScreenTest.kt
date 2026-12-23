package com.prajanova.agent.host.apptools.youtube

import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.ItemKind
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ScreenRect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubeScreenTest {
    private fun read(root: ScreenNode): ScreenReading.Outline = ScreenReader.build(
        YouTubeScreen.PKG,
        root,
        density = 1f,
        app = AppScreens.forPkg(YouTubeScreen.PKG),
    ) as ScreenReading.Outline

    @Test fun keepsVideoCardsAsTitleChannelViews() {
        val desc = "cozy winter music ❄️ lofi beats to study / relax to – 1 hour, 5 minutes, 48 seconds –  – " +
            "Lofi Girl, Official Artist Channel - 510 thousand views - 6 days ago - 2 products – play video"
        val r = read(ScreenNode(children = listOf(
            ScreenNode(desc = desc, clickable = true, bounds = ScreenRect(0, 100, 1080, 700)),
        )))
        val card = YouTubeScreen.videos(r).single()
        assertEquals(ItemKind.CARD, card.kind)
        assertEquals(
            "cozy winter music ❄️ lofi beats to study / relax to | Lofi Girl | 510 thousand views · 6 days ago",
            card.label,
        )
        assertEquals("cozy winter music ❄️ lofi beats to study / relax to", YouTubeScreen.title(card))
        assertSame(YouTubeScreen, AppScreens.forPkg(YouTubeScreen.PKG))
        assertNull(AppScreens.forPkg("com.example.other"))
    }

    @Test fun keepsChildTextCardTitle() {
        val r = read(ScreenNode(children = listOf(
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 100, 1080, 500),
                children = listOf(
                    ScreenNode(text = "Zaalima (Official Video)"),
                    ScreenNode(text = "Simran Choudhary"),
                ),
            ),
        )))
        val card = YouTubeScreen.videos(r).single()
        assertEquals("Zaalima (Official Video) | Simran Choudhary", card.label)
        assertEquals("Zaalima (Official Video)", YouTubeScreen.title(card))
    }

    @Test fun keepsTitleWithHyphenIntact() {
        val desc = "Artist - Sample Song – 3 minutes, 40 seconds –  – Sample Label - 10K views - 2 days ago – play video"
        val r = read(ScreenNode(children = listOf(
            ScreenNode(desc = desc, clickable = true, bounds = ScreenRect(0, 100, 1080, 700)),
        )))
        val card = YouTubeScreen.videos(r).single()
        assertEquals("Artist - Sample Song", YouTubeScreen.title(card))
        assertEquals("Artist - Sample Song | Sample Label | 10K views · 2 days ago", card.label)
    }

    @Test fun keepsMixCardAsVideoCard() {
        val desc = "Mix – Lo-Fi Beats - Curated by YouTube - 50 videos"
        val r = read(ScreenNode(children = listOf(
            ScreenNode(desc = desc, clickable = true, bounds = ScreenRect(0, 100, 1080, 700)),
        )))
        val card = YouTubeScreen.videos(r).single()
        assertEquals(ItemKind.CARD, card.kind)
        assertEquals("Mix – Lo-Fi Beats | Curated by YouTube | 50 videos", card.label)
        assertEquals("Mix – Lo-Fi Beats", YouTubeScreen.title(card))
    }

    @Test fun dropsShortsAdsChipsAndMenus() {
        val r = read(ScreenNode(children = listOf(
            ScreenNode(text = "Shorts", bounds = ScreenRect(0, 0, 200, 60)),
            ScreenNode(text = "Funny clip - play Short", clickable = true, bounds = ScreenRect(0, 70, 300, 400)),
            ScreenNode(text = "Sponsored · Example Co", clickable = true, bounds = ScreenRect(0, 410, 1080, 600)),
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 610, 1080, 800),
                children = listOf(ScreenNode(text = "Ad"), ScreenNode(text = "Buy something")),
            ),
            ScreenNode(text = "All", clickable = true, bounds = ScreenRect(0, 810, 100, 860)),
            ScreenNode(text = "Music", clickable = true, bounds = ScreenRect(110, 810, 220, 860)),
            ScreenNode(text = "Action menu", clickable = true, bounds = ScreenRect(900, 810, 1000, 860)),
            ScreenNode(text = "Go to channel Demo", clickable = true, bounds = ScreenRect(0, 870, 300, 920)),
            ScreenNode(text = "Subscribe to Demo", clickable = true, bounds = ScreenRect(310, 870, 600, 920)),
            ScreenNode(text = "View Channel", clickable = true, bounds = ScreenRect(610, 870, 900, 920)),
            ScreenNode(text = "Tap to watch live stream", clickable = true, bounds = ScreenRect(0, 930, 500, 980)),
            ScreenNode(text = "Minimised player", clickable = true, bounds = ScreenRect(0, 990, 500, 1040)),
            ScreenNode(text = "Replay video", clickable = true, bounds = ScreenRect(0, 1050, 500, 1100)),
            ScreenNode(text = "Close minimised player", clickable = true, bounds = ScreenRect(0, 1110, 500, 1160)),
            ScreenNode(text = "Home", clickable = true, bounds = ScreenRect(0, 1200, 200, 1260)),
            ScreenNode(text = "Create", clickable = true, bounds = ScreenRect(210, 1200, 400, 1260)),
            ScreenNode(text = "You", clickable = true, bounds = ScreenRect(410, 1200, 600, 1260)),
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 1300, 1080, 1600),
                children = listOf(ScreenNode(text = "Adventure Awaits"), ScreenNode(text = "Travel Channel")),
            ),
        )))
        assertEquals(listOf("Adventure Awaits | Travel Channel"), r.lines.map { it.label })
    }

    @Test fun isPlayerTrueOnWatchPage() {
        val watchPage = read(ScreenNode(children = listOf(
            ScreenNode(
                desc = "Video player",
                clickable = true,
                bounds = ScreenRect(0, 0, 1080, 600),
                viewId = "com.google.android.youtube:id/watch_player",
            ),
        )))
        val resultsPage = read(ScreenNode(children = listOf(
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 100, 1080, 500),
                children = listOf(ScreenNode(text = "Zaalima (Official Video)"), ScreenNode(text = "Simran Choudhary")),
            ),
        )))
        assertTrue(YouTubeScreen.isPlayer(watchPage))
        assertFalse(YouTubeScreen.isPlayer(resultsPage))
    }

    @Test fun isPlayerTrueOnAPlayingVideosProgressBar() {
        val playerPage = read(ScreenNode(children = listOf(
            ScreenNode(
                desc = "0 minutes 59 seconds of 1 hour 0 minutes 51 seconds",
                clickable = true,
                bounds = ScreenRect(0, 500, 1080, 560),
            ),
        )))
        val resultsPage = read(ScreenNode(children = listOf(
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 100, 1080, 500),
                children = listOf(ScreenNode(text = "1 hour of relaxing rain"), ScreenNode(text = "Rain Sounds")),
            ),
        )))
        assertTrue(YouTubeScreen.isPlayer(playerPage))
        assertFalse(YouTubeScreen.isPlayer(resultsPage))
    }

    @Test fun watchPageVideosSkipProgressAndShopCards() {
        val watchPage = read(ScreenNode(children = listOf(
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 500, 1080, 560),
                children = listOf(
                    ScreenNode(text = "0 minutes 15 seconds elapsed of 2 hours 50 minutes 40 seconds"),
                    ScreenNode(text = "/ 2:50:40"),
                ),
            ),
            ScreenNode(
                desc = "0 minutes 34 seconds of 2 hours 50 minutes 40 seconds",
                clickable = true,
                bounds = ScreenRect(0, 560, 1080, 620),
            ),
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 700, 540, 1000),
                children = listOf(
                    ScreenNode(text = "Winter Collection 2026 Vinyl | Seasons Vinyls Part 4 | Lofi Girl"),
                    ScreenNode(text = ", SGD 56.94 , View on YouTube"),
                ),
            ),
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(540, 700, 1080, 1000),
                children = listOf(
                    ScreenNode(text = "Summer Collection 2026 | Seasons Vinyls Part 2, SGD 56.94 , View on YouTube"),
                    ScreenNode(text = "Lofi Girl Store"),
                ),
            ),
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(0, 1050, 1080, 1400),
                children = listOf(
                    ScreenNode(text = "4 HOURS Rainy Lofi Music 📚 Midnight Focus Beats for Work & Study"),
                    ScreenNode(text = "Lofi Girl"),
                    ScreenNode(text = "1.2M views"),
                ),
            ),
        )))
        assertTrue(YouTubeScreen.isPlayer(watchPage))
        assertTrue(watchPage.lines.any { it.label.contains("elapsed of", ignoreCase = true) })
        assertTrue(watchPage.lines.any { it.label.contains("Winter Collection 2026 Vinyl") })
        assertTrue(watchPage.lines.any { it.label.contains("Summer Collection 2026") })
        val video = YouTubeScreen.videos(watchPage).single()
        assertEquals(
            "4 HOURS Rainy Lofi Music 📚 Midnight Focus Beats for Work & Study",
            YouTubeScreen.title(video),
        )
    }
}
