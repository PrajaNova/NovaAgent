package com.prajanova.agent.core

data class ChatTurn(
    val fromUser: Boolean,
    val text: String,
    val tainted: Boolean = false,
    val fromFile: Boolean = false,
)
