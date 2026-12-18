package com.prajanova.agent.memory

import com.prajanova.agent.brain.llm.LlmRequest

/**
 * Finds lasting facts in one message of the user's. Only the user's own words ever come here (never web pages, files,
 * screens or the model's replies), so nothing else can plant a memory.
 */
internal object FactFinder {
    const val MAX_FACT_CHARS = 160
    private const val MAX_MESSAGE_CHARS = 600
    private const val MAX_KEYS = 40

    private val ABOUT_ME = Regex("\\b(i|i['’]?m|i['’]ve|i['’]d|me|my|mine|we|our|remember)\\b", RegexOption.IGNORE_CASE)
    private val QUESTION = Regex(
        "^(what|when|where|which|who|whose|why|how|is|are|am|do|does|did|can|could|will|would|should|have|has|tell|show|suggest)\\b[^.!]*\\??$",
        RegexOption.IGNORE_CASE,
    )
    private val SECRET = Regex("\\b(password|passcode|passwd|pin|otp|cvv|cvc)\\b|(?:\\d[ -]?){12,}", RegexOption.IGNORE_CASE)
    private val FORGET = Regex("^(please\\s+)?(forget|delete|remove)\\b", RegexOption.IGNORE_CASE)
    private val EXPLICIT = Regex("^(?:please\\s+)?remember\\s+(?:that\\s+)?(?!to\\b)(.+)$", RegexOption.IGNORE_CASE)
    private val LINE = Regex("^[-*\\s]*([A-Za-z][A-Za-z0-9_ ]{1,40}?)\\s*[:=]\\s*(.+)$")
    private val NEGATION = Regex("\\b(not|never|no)\\b|n['’]t\\b", RegexOption.IGNORE_CASE)
    private val DONT = Regex("n['’]t\\b|\\bnever\\b", RegexOption.IGNORE_CASE)
    private val WORD = Regex("[\\p{L}\\p{N}]+")

    /** Cheap check, so most turns never pay for a model call. Passwords, PINs and card numbers are never stored. */
    fun worthAsking(message: String): Boolean {
        val m = message.trim()
        return ABOUT_ME.containsMatchIn(m) && !QUESTION.matches(m) && !FORGET.containsMatchIn(m) && !SECRET.containsMatchIn(m)
    }

    fun request(message: String, keys: List<String>): LlmRequest = LlmRequest(
        system = """
            You pick out lasting facts about the user from one message: who they are, family, pets, health, likes, dislikes, habits, plans with dates, where their things are, how they want answers.
            Write one line per fact as key: fact. The key is a short topic in snake_case. Write the fact with the user's own words, starting with "User".
            If a fact is about one of the known keys, use that same key.
            Write NONE when the message is a request, a command, a question, small talk, or only true for a moment.
            Message: I work night shifts and I hate coriander
            job: User works night shifts
            food_dislikes: User hates coriander
            Message: my exam is on Friday at 9
            exam: User's exam is on Friday at 9
            Message: set my alarm for 7
            NONE
            Message: I am bored
            NONE
        """.trimIndent(),
        user = "Known keys: ${keys.take(MAX_KEYS).joinToString(", ").ifEmpty { "none" }}\nMessage: ${message.take(MAX_MESSAGE_CHARS)}",
        maxTokens = 96,
        temperature = 0.0,
    )

    /** Key to fact. A fact with words the user didn't say is dropped: a small model makes things up. */
    fun parse(reply: String, message: String): Map<String, String> {
        val said = stems(message)
        val facts = LinkedHashMap<String, String>()
        for (line in reply.lines()) {
            val (rawKey, rawFact) = LINE.find(line.trim())?.destructured ?: continue
            val fact = rawFact.trim().take(MAX_FACT_CHARS)
            if (fact.equals("none", ignoreCase = true)) continue
            if ((stems(fact) - FRAME).any { w -> said.none { sameWord(it, w) } }) continue
            // Never store the opposite of what was said.
            if (NEGATION.containsMatchIn(fact) && !NEGATION.containsMatchIn(message)) continue
            if (DONT.containsMatchIn(message) && !NEGATION.containsMatchIn(fact)) continue
            facts[rawKey.trim().lowercase().replace(Regex("\\s+"), "_")] = fact
        }
        if (facts.isEmpty()) {
            // "Remember that ..." is an order: keep the user's words even if the model saw no fact in them.
            EXPLICIT.find(message.trim())?.let { m ->
                val fact = m.groupValues[1].take(MAX_FACT_CHARS)
                facts[words(fact).take(4).joinToString("_")] = fact
            }
        }
        return facts.filterKeys { it.isNotBlank() }
    }

    /** Also true for spellings of one long word ("practise", "practice"). */
    private fun sameWord(a: String, b: String) = a == b || (a.length > 5 && b.length > 5 && a.take(5) == b.take(5))

    fun words(text: String): List<String> = WORD.findAll(text.lowercase()).map { it.value }.toList()

    /** Words without common endings, so "hates" matches "hate" and "practises" matches "practise". */
    fun stems(text: String): Set<String> = words(text).map { w ->
        if (w.length <= 3) w else w.removeSuffix("ing").removeSuffix("es").removeSuffix("ed").removeSuffix("s").removeSuffix("e")
    }.toSet()

    /** Words the rewrite "User is ..." may add without the user having said them. */
    private val FRAME = stems("user users s is are was has have had the a an their they them name named called want who doesn don to of in at on and for it be")
}
