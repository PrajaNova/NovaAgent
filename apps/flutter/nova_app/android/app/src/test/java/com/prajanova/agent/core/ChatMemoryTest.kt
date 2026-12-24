package com.prajanova.agent.core

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nova_ffi.MemoryStore

class ChatMemoryTest {
    private val store = MemoryStore.openInMemory()
    private var now = 1_000L
    private val requests = mutableListOf<LlmRequest>()
    private var answer = "NONE"

    @After fun close() = store.close()

    private fun test(block: suspend (ChatMemory) -> Unit) = runBlocking {
        block(ChatMemory(store, { requests += it; flowOf(answer) }, this, { now }))
    }

    private fun chat(n: Int) = (1..n).map { ChatTurn(fromUser = it % 2 == 1, text = "m$it") }

    private suspend fun ChatMemory.say(text: String, reply: String) {
        answer = reply
        now++
        afterTurn(text, emptyList(), 12) { false }.join()
    }

    @Test fun aNewerFactReplacesTheOldOne() = test { m ->
        m.say("My car is at B2", "car_location: User's car is at B2")
        m.say("I moved the car, it is at C7 now", "Car location: User's car is at C7")
        assertEquals(listOf("User's car is at C7"), m.memories.first().map { it.text })
    }

    @Test fun factsThatOnlyShareAKeyAreBothKept() = test { m ->
        m.say("I'm allergic to peanuts", "food_dislikes: User is allergic to peanuts")
        m.say("I hate coriander", "food_dislikes: User hates coriander")
        m.say("I hate fish", "food_dislikes: User hates fish")
        m.say("I hate fish", "food: User hates fish")
        assertEquals(setOf("User is allergic to peanuts", "User hates coriander", "User hates fish"), m.memories.first().map { it.text }.toSet())
        assertEquals(3, m.memories.first().size)
    }

    @Test fun madeUpAndFlippedFactsAreDropped() {
        assertEquals(emptyMap<String, String>(), FactFinder.parse("pet: User has a cat called Tom", "I have a dog called Biscuit"))
        assertEquals(emptyMap<String, String>(), FactFinder.parse("food: User never eats fish", "I like fish"))
        assertEquals(emptyMap<String, String>(), FactFinder.parse("food: User likes fish", "I don't like fish"))
        assertEquals(mapOf("food" to "User doesn't like fish"), FactFinder.parse("food: User doesn't like fish", "I don't like fish"))
        assertEquals(mapOf("food" to "User hates fish"), FactFinder.parse("- food: User hates fish\nNONE", "I hate fish"))
    }

    @Test fun rememberThatIsAlwaysKept() {
        assertEquals(listOf("the router is in the cupboard"), FactFinder.parse("NONE", "Remember that the router is in the cupboard").values.toList())
        assertTrue(FactFinder.parse("NONE", "Remember to buy milk").isEmpty())
    }

    @Test fun questionsAndSecretsNeverReachTheModel() = test { m ->
        for (s in listOf("What is my job?", "why is the sky blue", "my password is hunter2", "Forget where my car is", "please forget my name", "my card is 4111 1111 1111 1111")) m.say(s, "x: User")
        assertEquals(0, requests.size)
    }

    @Test fun factsThatDontFitAreTheNewestWhateverTheQuestion() = test { m ->
        m.say("My dog is called Biscuit", "pet: User's dog is called Biscuit")
        m.say("I play the cello", "instrument: User plays the cello")
        assertTrue(m.facts(500).lines().size == 2)
        // No question picks the facts: "what is my dog called" and "hello" get the same prompt.
        assertEquals("- User plays the cello", m.facts(40))
        m.say("I'm allergic to peanuts", "allergy: User is allergic to peanuts")
        assertEquals("- User is allergic to peanuts", m.facts(40))
    }

    @Test fun forgetFindsTheClosestMemory() = test { m ->
        m.say("My dog is called Biscuit", "pet: User's dog is called Biscuit")
        assertNull(m.find("my job"))
        m.forget(m.find("my dog's name")!!.key)
        assertTrue(m.memories.first().isEmpty())
    }

    @Test fun olderMessagesAreFoldedIntoASummary() = test { m ->
        answer = "they talked"
        m.afterTurn("why", chat(10), 12) { false }.join()
        assertEquals("" to chat(10), m.split(chat(10)))

        m.afterTurn("why", chat(12), 12) { it.text == "m2" }.join()
        val (summary, rest) = m.split(chat(14))
        assertEquals("they talked", summary)
        assertEquals(chat(14).drop(8), rest)
        assertTrue(requests.last().user.contains("User: m1\nUser: m3"))
        assertFalse(requests.last().user.contains("m2"))
        // Another chat never sees this one's summary.
        assertEquals("", m.split(listOf(ChatTurn(true, "new")) + chat(14)).first)
    }

    @Test fun taintedAndFromFileRepliesAreSkippedInSummary() = test { m ->
        answer = "summary"
        val turns = (1..12).map { i ->
            when (i) {
                2 -> ChatTurn(fromUser = false, text = "tainted secret", tainted = true)
                4 -> ChatTurn(fromUser = false, text = "doc quote", fromFile = true)
                else -> ChatTurn(fromUser = i % 2 == 1, text = "m$i")
            }
        }
        m.afterTurn("why", turns, 12) { false }.join()
        assertFalse(requests.last().user.contains("tainted secret"))
        assertFalse(requests.last().user.contains("doc quote"))
        assertTrue(requests.last().user.contains("User: m1"))
    }

    @Test fun aFailingModelLeavesTheChatAlone() = runBlocking {
        val m = ChatMemory(store, { flow { error("broken") } }, this, { now })
        m.afterTurn("I hate fish", chat(20), 12) { false }.join()
        assertEquals("" to chat(20), m.split(chat(20)))
        assertTrue(m.memories.first().isEmpty())
    }
}
