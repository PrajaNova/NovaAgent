package com.prajanova.agent.voice

import java.util.Locale

enum class SpokenDecision { YES, NO }

/**
 * Whole-utterance matcher for spoken confirmation and cancellation (English only).
 *
 * Leading/trailing punctuation is trimmed and internal commas are replaced with spaces before
 * collapsing whitespace and matching whole phrases (so `"Yes, do it"` matches `"yes do it"`, while
 * `"Yes, but wait"` remains unmatched and returns `null`).
 */
object SpokenConfirm {
    private val EDGE_PUNCT = Regex("""^[\s.,!?"'`]+|[\s.,!?"'`]+$""")
    private val WHITESPACE = Regex("""\s+""")

    private val YES_PHRASES = setOf(
        "yes", "yeah", "yes do it", "do it", "confirm",
    )

    private val NO_PHRASES = setOf(
        "no", "nope", "cancel", "stop", "deny",
    )

    fun parse(transcript: String): SpokenDecision? {
        val norm = transcript
            .replace(EDGE_PUNCT, "")
            .replace(',', ' ')
            .trim()
            .replace(WHITESPACE, " ")
            .lowercase(Locale.ROOT)
        return when (norm) {
            in YES_PHRASES -> SpokenDecision.YES
            in NO_PHRASES -> SpokenDecision.NO
            else -> null
        }
    }
}

/** Whole-utterance matcher for Talk-mode exit phrases. */
object TalkEndPhrases {
    private val EDGE_PUNCT = Regex("""^[\s.,!?"'`]+|[\s.,!?"'`]+$""")
    private val WHITESPACE = Regex("""\s+""")
    private val PHRASES = setOf("stop", "bye", "goodbye", "that's all")

    fun isEndPhrase(transcript: String): Boolean {
        val norm = transcript
            .replace(EDGE_PUNCT, "")
            .replace(',', ' ')
            .trim()
            .replace(WHITESPACE, " ")
            .lowercase(Locale.ROOT)
        return norm in PHRASES
    }
}
