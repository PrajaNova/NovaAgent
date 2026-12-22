package com.prajanova.agent.host.phone

import com.prajanova.agent.host.apptools.whatsapp.ChatLine
import com.prajanova.agent.host.apptools.whatsapp.ChatPick
import com.prajanova.agent.host.apptools.whatsapp.WhatsAppScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppScreenTest {
    private val density = 2.8125f

    private fun read(pkg: String, root: ScreenNode): ScreenReading.Outline = ScreenReader.build(
        pkg,
        root,
        density = density,
        app = AppScreens.forPkg(pkg),
    ) as ScreenReading.Outline

    private fun wa(pkg: String) = AppScreens.forPkg(pkg) as WhatsAppScreen

    private fun chatRow(
        pkg: String,
        name: String,
        top: Int,
        date: String? = null,
        lastMsg: String? = null,
        includePhoto: Boolean = true,
        includeSelector: Boolean = false,
    ): ScreenNode {
        val children = ArrayList<ScreenNode>()
        if (includePhoto) {
            children += ScreenNode(
                desc = "$name picture",
                clickable = true,
                bounds = ScreenRect(28, top + 20, 160, top + 152),
                viewId = "$pkg:id/contact_photo",
            )
        }
        if (includeSelector) {
            children += ScreenNode(
                desc = "Select $name",
                clickable = true,
                bounds = ScreenRect(28, top + 20, 160, top + 152),
                viewId = "$pkg:id/contact_selector",
            )
        }
        // Intentionally out of order to verify clean() puts name | date | last message.
        lastMsg?.let {
            children += ScreenNode(
                text = it,
                bounds = ScreenRect(190, top + 90, 900, top + 145),
                viewId = "$pkg:id/single_msg_tv",
            )
        }
        date?.let {
            children += ScreenNode(
                text = it,
                bounds = ScreenRect(910, top + 25, 1040, top + 71),
                viewId = "$pkg:id/conversations_row_date",
            )
        }
        children += ScreenNode(
            text = name,
            bounds = ScreenRect(190, top + 20, 700, top + 80),
            viewId = "$pkg:id/conversations_row_contact_name",
        )
        return ScreenNode(
            clickable = true,
            bounds = ScreenRect(0, top, 1080, top + 190),
            viewId = "$pkg:id/contact_row_container",
            children = children,
        )
    }

    private fun messageNodes(
        pkg: String,
        text: String,
        time: String,
        top: Int,
        own: Boolean = false,
        status: String? = if (own) "Delivered" else null,
        groupSender: String? = null,
        left: Int = if (own) 175 else 28,
        right: Int = if (own) 1052 else 700,
    ): List<ScreenNode> {
        val nodes = ArrayList<ScreenNode>()
        var y = top
        if (groupSender != null) {
            nodes += ScreenNode(
                text = groupSender,
                bounds = ScreenRect(left + 20, y, left + 260, y + 48),
                viewId = "$pkg:id/name_in_group",
            )
            y += 52
        }
        nodes += ScreenNode(
            text = text,
            bounds = ScreenRect(left + 20, y, right - 120, y + 60),
            viewId = "$pkg:id/message_text",
        )
        nodes += ScreenNode(
            text = time,
            bounds = ScreenRect(right - 140, y + 64, right - 56, y + 110), // 84x46 px like S22 dump
            viewId = "$pkg:id/date",
        )
        if (status != null) {
            nodes += ScreenNode(
                desc = status,
                bounds = ScreenRect(right - 52, y + 64, right - 4, y + 110),
                viewId = "$pkg:id/status",
            )
        }
        return nodes
    }

    @Test fun chatListRowsAreNameTimeLastMessage() {
        val pkg = "com.whatsapp"
        val root = ScreenNode(children = listOf(
            ScreenNode(
                desc = "Search…",
                clickable = true,
                bounds = ScreenRect(24, 120, 1056, 250),
                viewId = "$pkg:id/search_bar_inner_layout",
            ),
            chatRow(pkg, "Asha", top = 280, date = "11:37", lastMsg = "See you at 6", includeSelector = true),
            chatRow(pkg, "Study Group", top = 490, date = "Yesterday", lastMsg = "Notes uploaded"),
        ))
        val r = read(pkg, root)
        val screen = wa(pkg)

        assertEquals(
            listOf("Search…", "Asha | 11:37 | See you at 6", "Study Group | Yesterday | Notes uploaded"),
            r.lines.map { it.label },
        )
        assertEquals(ItemKind.CARD, r.lines[1].kind)
        assertEquals(listOf("Asha", "11:37", "See you at 6"), r.lines[1].parts)
        assertTrue(r.lines.none { it.node.viewId?.endsWith("contact_photo") == true })
        assertTrue(r.lines.none { it.node.viewId?.endsWith("contact_selector") == true })
        assertEquals("Search…", screen.byId(r, "search_bar_inner_layout")?.label)
        assertEquals("Search…", screen.byId(r, "menuitem_search")?.label)
    }

    @Test fun chatMessagesBecomeSenderLines() {
        val pkg = "com.whatsapp"
        val root = ScreenNode(children = buildList {
            add(ScreenNode(
                text = "Rahul",
                bounds = ScreenRect(180, 120, 500, 190),
                viewId = "$pkg:id/conversation_contact_name",
            ))
            addAll(messageNodes(pkg, "See you at 6", "9:12", top = 300, own = false))
            addAll(messageNodes(pkg, "On my way", "9:13", top = 480, own = true, status = "Read"))
            // Fallback by bubble side when status is absent.
            addAll(messageNodes(pkg, "Outside now", "9:14", top = 660, own = true, status = null))
            add(ScreenNode(
                text = "Message",
                editable = true,
                bounds = ScreenRect(40, 2100, 880, 2220),
                viewId = "$pkg:id/entry",
            ))
            add(ScreenNode(
                desc = "Voice message",
                clickable = true,
                bounds = ScreenRect(900, 2100, 1040, 2220),
                viewId = "$pkg:id/voice_note_btn",
            ))
        })
        val r = read(pkg, root)
        val screen = wa(pkg)

        val expected = listOf(
            "Rahul: See you at 6 | 9:12",
            "You: On my way | 9:13",
            "You: Outside now | 9:14",
        )
        assertEquals(expected, screen.messages(r))
        val msgLines = r.lines.filter { it.node.viewId == "$pkg:id/message_text" }
        assertEquals(expected, msgLines.map { it.label })
        assertTrue(msgLines.all { it.kind == ItemKind.TEXT && !it.tappable })
        assertEquals("On my way", msgLines[1].node.text)
    }

    @Test fun groupBubblesUseTheNameInside() {
        val pkg = "com.whatsapp"
        val root = ScreenNode(children = buildList {
            add(ScreenNode(
                text = "Weekend Plan",
                bounds = ScreenRect(180, 120, 620, 190),
                viewId = "$pkg:id/conversation_contact_name",
            ))
            addAll(messageNodes(pkg, "Leaving at 7", "10:01", top = 300, own = false, groupSender = "Priya"))
            addAll(messageNodes(pkg, "Sounds good", "10:02", top = 520, own = true, status = "Sent"))
            addAll(messageNodes(pkg, "Bringing snacks", "10:03", top = 700, own = false, groupSender = "Vikram"))
        })
        val r = read(pkg, root)

        assertEquals(
            listOf(
                "Priya: Leaving at 7 | 10:01",
                "You: Sounds good | 10:02",
                "Vikram: Bringing snacks | 10:03",
            ),
            wa(pkg).messages(r),
        )
    }

    @Test fun headerReadsChatName() {
        val pkg = "com.whatsapp"
        val direct = read(pkg, ScreenNode(children = listOf(
            ScreenNode(
                text = "+91 94247 86497",
                bounds = ScreenRect(180, 120, 720, 190),
                viewId = "$pkg:id/conversation_contact_name",
            ),
        )))
        assertEquals("+91 94247 86497", wa(pkg).header(direct))

        val nested = read(pkg, ScreenNode(children = listOf(
            ScreenNode(
                clickable = true,
                bounds = ScreenRect(160, 100, 820, 220),
                children = listOf(
                    ScreenNode(
                        text = "Neha Kapoor",
                        bounds = ScreenRect(180, 120, 620, 180),
                        viewId = "$pkg:id/conversation_contact_name",
                    ),
                    ScreenNode(text = "online", bounds = ScreenRect(180, 182, 340, 214)),
                ),
            ),
        )))
        assertEquals("Neha Kapoor", wa(pkg).header(nested))
    }

    @Test fun severalMatchesAsk() {
        val pkg = "com.whatsapp"
        val screen = wa(pkg)

        val exactWins = read(pkg, ScreenNode(children = listOf(
            ScreenNode(text = "CHATS", bounds = ScreenRect(28, 260, 200, 310), viewId = "$pkg:id/title"),
            chatRow(pkg, "Rahul", top = 330, date = "10:00", lastMsg = "Hey"),
            chatRow(pkg, "Rahul Sharma", top = 540, date = "09:00", lastMsg = "Call me"),
        )))
        val exactPick = screen.pickChat(exactWins, "rahul")
        assertTrue(exactPick is ChatPick.One)
        assertEquals("Rahul", (exactPick as ChatPick.One).line.parts.first())

        val multiplePartial = read(pkg, ScreenNode(children = listOf(
            ScreenNode(text = "CHATS", bounds = ScreenRect(28, 260, 200, 310), viewId = "$pkg:id/title"),
            chatRow(pkg, "Rahul Sharma", top = 330, date = "09:00", lastMsg = "Call me"),
            chatRow(pkg, "Rahul's birthday", top = 540, date = "Yesterday", lastMsg = "Cake at 8"),
        )))
        val several = screen.pickChat(multiplePartial, "rahul")
        assertEquals(ChatPick.Several(listOf("Rahul Sharma", "Rahul's birthday")), several)

        val underMessages = read(pkg, ScreenNode(children = listOf(
            ScreenNode(text = "CHATS", bounds = ScreenRect(28, 260, 200, 310), viewId = "$pkg:id/title"),
            chatRow(pkg, "Mom", top = 330, date = "10:00", lastMsg = "Reached"),
            ScreenNode(text = "MESSAGES", bounds = ScreenRect(28, 550, 260, 600), viewId = "$pkg:id/title"),
            chatRow(pkg, "Rahul", top = 620, date = "09:00", lastMsg = "Mentioned Rahul"),
        )))
        assertEquals(ChatPick.None, screen.pickChat(underMessages, "rahul"))
        assertEquals(ChatPick.None, screen.pickChat(exactWins, "nonexistent"))
    }

    @Test fun numberMatchesFormattedHeader() {
        val pkg = "com.whatsapp"
        val r = read(pkg, ScreenNode(children = listOf(
            ScreenNode(text = "CONTACTS", bounds = ScreenRect(28, 260, 260, 310), viewId = "$pkg:id/title"),
            chatRow(pkg, "+91 94247 86497", top = 330, date = "11:20", lastMsg = "Hello"),
            chatRow(pkg, "Office", top = 540, date = "08:00", lastMsg = "Standup"),
        )))
        val pick = wa(pkg).pickChat(r, "9424786497")
        assertTrue(pick is ChatPick.One)
        assertEquals("+91 94247 86497", (pick as ChatPick.One).line.parts.first())
    }

    @Test fun lastOutgoingMatchesTrimmedText() {
        val pkg = "com.whatsapp"
        val r = read(pkg, ScreenNode(children = buildList {
            add(ScreenNode(
                text = "Asha",
                bounds = ScreenRect(180, 120, 420, 190),
                viewId = "$pkg:id/conversation_contact_name",
            ))
            addAll(messageNodes(pkg, "First", "11:30", top = 300, own = true, status = "Read"))
            addAll(messageNodes(pkg, "I'll be late 🙏\nsorry", "11:37", top = 480, own = true, status = "Pending"))
            addAll(messageNodes(pkg, "No worries", "11:38", top = 660, own = false))
        }))
        assertEquals("I'll be late 🙏 sorry", wa(pkg).lastOutgoing(r))

        val incomingOnly = read(pkg, ScreenNode(children = messageNodes(pkg, "Hi", "11:38", top = 300, own = false)))
        assertNull(wa(pkg).lastOutgoing(incomingOnly))
    }

    @Test fun worksForBothPackages() {
        assertEquals(listOf("com.whatsapp", "com.whatsapp.w4b"), WhatsAppScreen.PKGS)
        for (pkg in WhatsAppScreen.PKGS) {
            val screen = wa(pkg)
            assertEquals(pkg, screen.pkg)
            val r = read(pkg, ScreenNode(children = buildList {
                add(ScreenNode(
                    text = "Karan",
                    bounds = ScreenRect(180, 120, 420, 190),
                    viewId = "$pkg:id/conversation_contact_name",
                ))
                addAll(messageNodes(pkg, "Ping", "12:00", top = 300, own = true, status = "Sent"))
                add(ScreenNode(
                    desc = "Send",
                    clickable = true,
                    bounds = ScreenRect(900, 2100, 1040, 2220),
                    viewId = "$pkg:id/send",
                ))
            }))
            assertEquals("Karan", screen.header(r))
            assertEquals(listOf("You: Ping | 12:00"), screen.messages(r))
            assertEquals("Ping", screen.lastOutgoing(r))
            assertEquals("Send", screen.byId(r, "send")?.label)
        }
    }

    @Test fun chatLinesParseSenderTextAndTime() {
        val pkg = "com.whatsapp"
        val r = read(pkg, ScreenNode(children = buildList {
            add(ScreenNode(
                text = "MAHENDRA BAGHEL",
                bounds = ScreenRect(180, 120, 620, 190),
                viewId = "$pkg:id/conversation_contact_name",
            ))
            addAll(messageNodes(pkg, "test 1 from NovaAgent", "16:17", top = 300, own = true, status = "Sent"))
            addAll(messageNodes(pkg, "Hello nova", "16:17", top = 480, own = false))
        }))
        assertEquals(
            listOf(
                ChatLine("You", "test 1 from NovaAgent", "16:17"),
                ChatLine("MAHENDRA BAGHEL", "Hello nova", "16:17"),
            ),
            wa(pkg).chatLines(r),
        )
    }
}
