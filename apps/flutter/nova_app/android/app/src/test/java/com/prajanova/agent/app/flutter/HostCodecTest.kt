package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ChatMedia
import com.prajanova.agent.chat.FileCardModel
import com.prajanova.agent.chat.HomeUiState
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.core.Source
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.platform.attach.Attachment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nova_ffi.ReplyStats

class HostCodecTest {

    @Test
    fun chatStateCarriesHeaderAndKeyedItems() {
        val s = HomeUiState(
            query = "hi",
            chatId = "c1",
            thread = listOf(
                ThreadItem.UserMsg(3L, "set a timer", attachment = "a.pdf"),
                ThreadItem.AgentItem(3L, AgentCard.Answer("Done", Source.LOCAL, "set a timer")),
            ),
            actionableTurnId = 3L,
            phoneBrainNudge = true,
            attachment = Attachment("a.pdf", Attachment.Kind.PDF, File("/x"), pages = 2),
            attachmentIsNew = true,
        )
        val m = HostCodec.chatState(s)
        assertEquals("c1", m["chatId"])
        assertEquals("phone", m["chatBrain"])
        assertTrue(m.containsKey("skill"))
        assertNull(m["skill"])
        assertEquals(3L, m["actionableTurnId"])
        assertEquals(true, m["phoneBrainNudge"])
        assertEquals("hi", m["query"])
        assertEquals(mapOf("name" to "a.pdf", "kind" to "PDF", "pages" to 2L, "label" to "a.pdf · 2 pages"), m["attachment"])
        val items = m["items"] as List<*>
        val user = items[0] as Map<*, *>
        assertEquals("user", user["type"])
        assertEquals("user:3", user["key"])
        assertEquals("a.pdf", user["attachment"])
        val agent = items[1] as Map<*, *>
        assertEquals("agent:3", agent["key"])
        assertEquals(
            mapOf("type" to "answer", "text" to "Done", "input" to "set a timer", "moreOnScreen" to false),
            agent["card"],
        )
    }

    @Test
    fun confirmCardCarriesVerbTargetDangerAndId() {
        val send = AgentCard.Confirm(
            lines = listOf("Send Mom: hi"),
            steps = emptyList(),
            cancelPrimary = true,
            voiceConfirmable = false,
            id = 7L,
            shownAtMs = 1234L,
            call = ToolCall("message", mapOf("to" to "Mom", "text" to "hi")),
            alwaysLabel = "Message to Mom",
        )
        val m = HostCodec.card(5L, send)
        assertEquals("confirm", m["type"])
        assertEquals("confirm:5:7", m["id"])
        assertEquals("Send", m["verb"])
        assertEquals("Mom", m["target"])
        assertEquals(false, m["danger"])
        assertEquals("Message to Mom", m["alwaysLabel"])
        assertEquals(true, m["cancelPrimary"])
        assertEquals(false, m["voiceConfirmable"])
        assertEquals(1234L, m["shownAtMs"])
        assertEquals(listOf("Send Mom: hi"), m["lines"])

        val delete = HostCodec.card(5L, send.copy(call = ToolCall("delete_note", mapOf("title" to "Shopping")), alwaysLabel = null))
        assertEquals("Delete", delete["verb"])
        assertEquals(true, delete["danger"])
        assertEquals("Shopping", delete["target"])
        assertNull(delete["alwaysLabel"])
        assertEquals(true, HostCodec.confirmLabel(ToolCall("whatsapp", mapOf("action" to "delete"))).danger)
        assertEquals("Allow", HostCodec.confirmLabel(null).verb)
    }

    @Test
    fun streamCardNestsToolCardWithStreamShownAtAndSteps() {
        val stream = AgentCard.Stream(
            input = "text mom",
            text = "Sure",
            toolCard = AgentCard.ChooseContact(
                ToolCall("message", mapOf("to" to "Mom")),
                listOf(ContactOption("Mom", "+1", "Mobile")),
                id = 4L,
            ),
            toolCardShownAtMs = 900L,
            queuedTools = 1,
            status = "Finding Mom",
            tainted = true,
            media = listOf(ChatMedia.File(FileCardModel("a.png", "1 KB", "image/png", "/sdcard/a.png"))),
            failed = AgentCard.Stream.Failure("Out of memory", retryable = false, action = TurnAction.USE_DEFAULT_MODEL),
            stats = ReplyStats(2u, 100u, 40u, 20u, 300uL, 900uL),
            skillId = "rewrite",
        )
        val steps = listOf(StepUi("Reading", "done"), StepUi("Finding Mom", "running"), StepUi("1 more action", "todo"))
        val m = HostCodec.card(9L, stream, steps)
        assertEquals("stream", m["type"])
        assertEquals("rewrite", m["skillId"])
        assertEquals(1L, m["queuedTools"])
        assertEquals(true, m["tainted"])
        assertEquals(900L, m["toolCardShownAtMs"])
        val tool = m["toolCard"] as Map<*, *>
        assertEquals("chooseContact", tool["type"])
        assertEquals("stream-contact:9:4", tool["id"])
        assertEquals(900L, tool["shownAtMs"])
        assertEquals(listOf(mapOf("name" to "Mom", "number" to "+1", "label" to "Mobile")), tool["options"])
        assertEquals(
            listOf(
                mapOf("label" to "Reading", "state" to "done"),
                mapOf("label" to "Finding Mom", "state" to "running"),
                mapOf("label" to "1 more action", "state" to "todo"),
            ),
            m["steps"],
        )
        assertEquals(listOf(mapOf("name" to "a.png", "sizeLabel" to "1 KB", "mime" to "image/png", "path" to "/sdcard/a.png")), m["media"])
        assertEquals(mapOf("message" to "Out of memory", "retryable" to false, "action" to "USE_DEFAULT_MODEL"), m["failed"])
        assertEquals(
            mapOf("rounds" to 2L, "promptTokens" to 100L, "reusedTokens" to 40L, "outTokens" to 20L, "prefillMs" to 300L, "decodeMs" to 900L),
            m["stats"],
        )
    }

    @Test
    fun otherCardsEncode() {
        assertEquals(mapOf("type" to "working", "label" to "Thinking…", "canStop" to true), HostCodec.card(1L, AgentCard.Working("Thinking…", true)))
        assertEquals(mapOf("type" to "done", "text" to "Ok", "collapsed" to true), HostCodec.card(1L, AgentCard.Done("Ok", true)))
        assertEquals(mapOf("type" to "status", "text" to "Stopped"), HostCodec.card(1L, AgentCard.Status("Stopped")))
        assertEquals(mapOf("type" to "fallback", "message" to "No", "input" to "x"), HostCodec.card(1L, AgentCard.Fallback("No", "x")))
        val perm = HostCodec.card(2L, AgentCard.NeedsPermission("android.permission.READ_CONTACTS", "Allow contacts", "call mom", 3L, 50L))
        assertEquals("perm-req:2:3", perm["id"])
        assertEquals(3L, perm["requestSeq"])
        assertEquals(50L, perm["shownAtMs"])
    }

    @Test
    fun rowAndModelEncode() {
        val model = LlmModel(id = "m", name = "M", url = "https://x/m.gguf", sizeBytes = 10L, builtIn = true, minTotalRamGb = 6, maxContextTokens = 4096)
        val m = HostCodec.row(ModelRowUi(model, ModelRow.Downloading(42), active = true, maybeTooBig = false, hasToken = true, memoryNeedBytes = 99L, downloadedBytes = 4L, totalBytes = 10L))
        assertEquals(mapOf("state" to "Downloading", "percent" to 42L), m["row"])
        assertEquals(true, m["active"])
        assertEquals(true, m["hasToken"])
        assertEquals(99L, m["memoryNeedBytes"])
        val mm = m["model"] as Map<*, *>
        assertEquals("m", mm["id"])
        assertEquals(6L, mm["minTotalRamGb"])
        assertEquals(4096L, mm["maxContextTokens"])
        assertFalse(mm.containsKey("token"))
        assertEquals(mapOf("state" to "Error", "message" to "boom"), HostCodec.row(ModelRowUi(model, ModelRow.Error("boom"), false, false))["row"])
    }

    @Test
    fun taskRoundTripsAndCarriesDerivedFields() {
        val t = ScheduledTask(id = 4, request = "news", time = "08:00", days = "daily", mode = "ask_me", lastRunMs = 5L)
        val m = HostCodec.task(t, describe = "Every day at 08:00: news", actionKey = null, nextRunMs = 77L)
        assertEquals(4L, m["id"])
        assertEquals("Every day at 08:00: news", m["describe"])
        assertEquals(t.whenText, m["whenText"])
        assertEquals(77L, m["nextRunMs"])
        assertTrue(m.containsKey("actionKey"))
        assertEquals(t, HostCodec.taskFrom(m))
    }

    @Test
    fun searchEntryCarriesSnippetOnlyWhenMatched() {
        val hit = HostCodec.chatEntry(com.prajanova.agent.core.ChatEntity("c1", "Pasta", 5L, snippet = "Your timer is running"))
        assertEquals("Your timer is running", hit["snippet"])
        assertFalse(HostCodec.chatEntry(com.prajanova.agent.core.ChatEntity("c1", "Pasta", 5L)).containsKey("snippet"))
    }

    @Test
    fun settingsCarryTheNewKeysWithTheirDefaults() {
        val m = HostCodec.settings(com.prajanova.agent.core.LauncherSettings())
        assertEquals(true, m["voiceBubble"])
        assertEquals(true, m["keepModelLoaded"])
        assertEquals(true, m["replyStats"])
        assertEquals(false, m["hostedTypedChats"])
        val off = HostCodec.settings(
            com.prajanova.agent.core.LauncherSettings(voiceBubble = false, keepModelLoaded = false, replyStats = false, hostedTypedChats = true),
        )
        assertEquals(listOf(false, false, false, true), listOf(off["voiceBubble"], off["keepModelLoaded"], off["replyStats"], off["hostedTypedChats"]))
    }

    @Test
    fun replyStatsOffDropsStreamStats() {
        val stream = AgentCard.Stream(input = "hi", text = "Hello", running = false, stats = ReplyStats(1u, 10u, 0u, 5u, 1uL, 2uL))
        assertTrue(HostCodec.card(1L, stream)["stats"] is Map<*, *>)
        assertNull(HostCodec.card(1L, stream, showStats = false)["stats"])
        val s = HomeUiState(
            chatSkill = com.prajanova.agent.core.Skill("rewrite", "Rewrite", "Fix text.", emptyList(), "1. Fix.", pickable = true, hint = "Paste text"),
            thread = listOf(ThreadItem.AgentItem(1L, stream)),
        )
        val encoded = HostCodec.chatState(s, showStats = false)
        assertEquals(mapOf("id" to "rewrite", "name" to "Rewrite", "hint" to "Paste text"), encoded["skill"])
        val item = (encoded["items"] as List<*>).single() as Map<*, *>
        assertNull((item["card"] as Map<*, *>)["stats"])
    }

    @Test
    fun streamCardCarriesUndoWhenFinishedAndDigest() {
        val undo = AgentCard.Stream.Undo("Undo torch", ToolCall("flashlight", mapOf("state" to "off")))
        val digest = listOf(
            com.prajanova.agent.host.apptools.notifications.DigestSection(
                "messages",
                "Messages",
                listOf(
                    com.prajanova.agent.host.apptools.notifications.DigestItem("Sam", "Still on for 6?", replyTo = "Sam"),
                    com.prajanova.agent.host.apptools.notifications.DigestItem("Bank", "Statement ready"),
                ),
            ),
        )
        val done = HostCodec.card(1L, AgentCard.Stream(input = "torch", text = "On", running = false, undo = undo, digest = digest))
        assertEquals(mapOf("label" to "Undo torch"), done["undo"])
        assertEquals(
            listOf(
                mapOf(
                    "kind" to "messages",
                    "title" to "Messages",
                    "items" to listOf(
                        mapOf("title" to "Sam", "text" to "Still on for 6?", "replyTo" to "Sam"),
                        mapOf("title" to "Bank", "text" to "Statement ready"),
                    ),
                ),
            ),
            done["digest"],
        )
        assertNull(HostCodec.card(1L, AgentCard.Stream(input = "torch", running = true, undo = undo))["undo"])
        assertEquals(emptyList<Any>(), HostCodec.card(1L, AgentCard.Stream(input = "x"))["digest"])
    }

    @Test
    fun voiceModelSendsTheKnownTotalWhileMissing() {
        assertEquals(mapOf("id" to "KWS_EN", "state" to "Missing", "total" to 17_626_723L), HostCodec.voiceModel("KWS_EN", null, 17_626_723L))
        assertEquals(
            mapOf("id" to "VAD", "state" to "Downloading", "bytes" to 5L, "total" to 10L),
            HostCodec.voiceModel("VAD", com.prajanova.agent.voice.models.ModelState.Downloading(5L, 10L), 99L),
        )
    }

    @Test
    fun taskNameRoundTripsAndIsOptional() {
        val t = ScheduledTask(id = 4, request = "news", time = "08:00", days = "daily", name = "Morning news")
        val m = HostCodec.task(t, describe = "d", actionKey = null)
        assertEquals("Morning news", m["name"])
        assertEquals(t, HostCodec.taskFrom(m))
        assertEquals("", HostCodec.taskFrom(m - "name").name)
    }

    @Test
    fun hostedTestEncodes() {
        assertEquals(mapOf("ok" to true), HostCodec.hostedTest(uniffi.nova_ffi.FfiHostedTest.Ok("m")))
        assertEquals(
            mapOf("ok" to false, "error" to "Hosted model: server not reachable"),
            HostCodec.hostedTest(uniffi.nova_ffi.FfiHostedTest.Failed("Hosted model: server not reachable")),
        )
    }

    @Test
    fun screenStateCarriesTaskAndFrontLabel() {
        val idle = PermBridge.encodeScreen(true, true, "com.x", "X", null)
        assertEquals(mapOf("enabled" to true, "connected" to true, "frontPackage" to "com.x", "frontLabel" to "X", "task" to null), idle)
        val running = PermBridge.encodeScreen(
            true, true, "com.x", "X",
            com.prajanova.agent.platform.accessibility.ScreenTask.Live(app = "X", goal = "book", step = 2, label = "X: tapped 8 pm"),
        )
        assertEquals(mapOf("label" to "X: tapped 8 pm", "step" to 2L, "app" to "X", "goal" to "book", "handBack" to null), running["task"])
        val paused = PermBridge.encodeScreen(
            true, true, "com.x", "X",
            com.prajanova.agent.platform.accessibility.ScreenTask.Live(app = "X", goal = "book", step = 2, label = "X: tapped 8 pm"),
            handBack = com.prajanova.agent.platform.accessibility.HandBack.SignIn,
        )
        assertEquals(
            mapOf(
                "reason" to "SignIn",
                "title" to com.prajanova.agent.platform.accessibility.HandBack.SignIn.title,
                "message" to com.prajanova.agent.platform.accessibility.HandBack.SignIn.text,
            ),
            (paused["task"] as Map<*, *>)["handBack"],
        )
        val starting = PermBridge.encodeScreen(true, true, null, null, com.prajanova.agent.platform.accessibility.ScreenTask.Live("X", "book", 0, "Looking at X"))
        assertNull((starting["task"] as Map<*, *>)["step"])
        val waiting = PermBridge.encodeScreen(true, true, null, null, com.prajanova.agent.platform.accessibility.ScreenTask.Live("X", "book", 3, "X: typed", waitingForYou = true))
        assertEquals("Waiting for your OK in NovaAgent", (waiting["task"] as Map<*, *>)["label"])
    }
}
