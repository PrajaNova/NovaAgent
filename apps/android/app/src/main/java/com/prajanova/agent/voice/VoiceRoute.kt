package com.prajanova.agent.voice

/** Which engine hears and speaks for one listen or one reply. */
enum class VoiceRoute {
    /** The active model's own voice (LFM3-Omni): the recording goes into the turn and the model speaks. */
    NATIVE,

    /** The voice pack: Moonshine listens, Supertonic speaks; the turn gets text only. */
    PACK,
}

/** The user's choice in Voice settings. */
enum class VoiceEngineChoice {
    /** The model's own voice when the active model has one, otherwise the voice pack. */
    AUTO,

    /** Always the voice pack. */
    PACK,
    ;

    companion object {
        fun fromName(name: String?): VoiceEngineChoice = entries.firstOrNull { it.name == name } ?: AUTO
    }
}

fun voiceRoute(choice: VoiceEngineChoice, nativeVoice: Boolean): VoiceRoute =
    if (choice == VoiceEngineChoice.AUTO && nativeVoice) VoiceRoute.NATIVE else VoiceRoute.PACK
