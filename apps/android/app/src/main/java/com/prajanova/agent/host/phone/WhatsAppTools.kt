package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.platform.apps.AppEntry
import java.time.LocalDateTime

private const val MAX_BACK_PRESSES = 3
private const val MAX_MESSAGES = 10
private const val SEND_WAIT_MS = 2_000L
private const val CONFIRM_WAIT_MS = 4_000L
private val WHITESPACE_RE = Regex("\\s+")

/** Result of navigating WhatsApp to a chat by name. */
sealed interface ChatOpen {
    data class Opened(val name: String, val screen: ScreenReading.Outline) : ChatOpen
    data class Several(val names: List<String>) : ChatOpen
    data object NotFound : ChatOpen
    data class Failed(val why: String) : ChatOpen
}

private fun findWhatsApp(env: ToolEnv): AppEntry? {
    val installed = env.apps.apps.value
    return WhatsAppScreen.PKGS.firstNotNullOfOrNull { pkg -> installed.firstOrNull { it.packageName == pkg } }
}

private fun normalizeMessage(text: String): String = text.replace(WHITESPACE_RE, " ").trim()

/** Opens WhatsApp (or WhatsApp Business) and navigates via its own search to [name]. */
suspend fun openWhatsAppChat(env: ToolEnv, name: String): ChatOpen {
    val app = findWhatsApp(env) ?: return ChatOpen.Failed(ToolTexts.NO_WHATSAPP)
    val pkg = app.packageName
    val wa = AppScreens.forPkg(pkg) as WhatsAppScreen

    var relaunched = false

    suspend fun launchAndRead(): ScreenReading.Outline? {
        env.appActions.launch(app)
        env.screen.appOpened()
        return env.screen.readWhenReady(pkg)
    }

    fun openedIfMatches(screen: ScreenReading.Outline): ChatOpen.Opened? {
        val header = wa.header(screen) ?: return null
        return if (wa.matchesName(header, name)) ChatOpen.Opened(header, screen) else null
    }

    var screen = launchAndRead() ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
    openedIfMatches(screen)?.let { return it }

    var backs = 0
    var searchBar = wa.byId(screen, "search_bar_inner_layout")
    while (searchBar == null && backs < MAX_BACK_PRESSES) {
        env.screen.press("back")
        backs++
        val after = env.screen.read()
        val front = if (after is ScreenReading.Outline && after.pkg.isNotEmpty()) after.pkg else env.screen.frontPackage()
        if (front != null && front != pkg) {
            if (relaunched) return ChatOpen.Failed(ToolTexts.WHATSAPP_LEFT)
            relaunched = true
            screen = launchAndRead() ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
            openedIfMatches(screen)?.let { return it }
            backs = 0
            searchBar = wa.byId(screen, "search_bar_inner_layout")
            continue
        }
        screen = env.screen.readWhenReady(pkg) ?: run {
            if (relaunched) return ChatOpen.Failed(ToolTexts.WHATSAPP_LEFT)
            relaunched = true
            launchAndRead() ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
        }
        openedIfMatches(screen)?.let { return it }
        searchBar = wa.byId(screen, "search_bar_inner_layout")
    }
    if (searchBar == null) return ChatOpen.Failed(ToolTexts.WHATSAPP_NO_SEARCH)

    if (!env.screen.tap(searchBar.id)) return ChatOpen.Failed(ToolTexts.WHATSAPP_NO_SEARCH)
    val searchScreen = env.screen.readWhenReady(
        pkg,
        until = { r -> wa.byId(r, "search_input") != null || r.lines.any { it.kind == ItemKind.INPUT } },
    ) ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_NO_SEARCH)
    val input = wa.byId(searchScreen, "search_input")
        ?: searchScreen.lines.firstOrNull { it.kind == ItemKind.INPUT }
        ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_NO_SEARCH)
    if (!env.screen.type(input.id, name)) return ChatOpen.Failed(ToolTexts.WHATSAPP_NO_SEARCH)

    val results = env.screen.readWhenReady(pkg) ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
    val picked = when (val pick = wa.pickChat(results, name)) {
        is ChatPick.One -> pick.line
        is ChatPick.Several -> return ChatOpen.Several(pick.names)
        ChatPick.None -> return ChatOpen.NotFound
    }
    val pickedName = wa.chatName(picked)
    if (!env.screen.tap(picked.id)) return ChatOpen.Failed(ToolTexts.whatsappWrongChat(pickedName))

    val chatScreen = env.screen.readWhenReady(pkg, until = { wa.header(it) != null })
        ?: return ChatOpen.Failed(ToolTexts.whatsappWrongChat(pickedName))
    val header = wa.header(chatScreen) ?: return ChatOpen.Failed(ToolTexts.whatsappWrongChat(pickedName))
    if (!wa.matchesName(header, pickedName)) return ChatOpen.Failed(ToolTexts.whatsappWrongChat(pickedName))
    return ChatOpen.Opened(header, chatScreen)
}

private fun formatChat(wa: WhatsAppScreen, header: String, screen: ScreenReading.Outline): String {
    val lines = wa.chatLines(screen).takeLast(MAX_MESSAGES).asReversed()
    if (lines.isEmpty()) return ToolTexts.whatsappChatEmpty(header)
    val body = lines.mapIndexed { idx, line ->
        val whenPart = if (line.time.isNotBlank()) " (${line.time})" else ""
        "${idx + 1}. ${line.sender}$whenPart: ${line.text}"
    }.joinToString("\n")
    return "Chat: $header (open on screen)\nNewest first. \"You\" is the user.\n$body"
}

/** Reads the open WhatsApp chat, or opens one by name, and returns its last 10 visible messages. */
object ReadWhatsAppChat : AgentTool {
    override val spec = CoreHolder.spec("read_whatsapp_chat")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val chat = call.args["chat"]?.trim().orEmpty()
        if (findWhatsApp(env) == null) return PreparedStep.Unavailable(ToolTexts.NO_WHATSAPP)
        return PreparedStep.Ready(ToolTexts.whatsappReadDesc(chat)) {
            if (chat.isEmpty()) {
                val front = env.screen.frontPackage()
                if (front != null && front !in WhatsAppScreen.PKGS) return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                val screen = env.screen.read() as? ScreenReading.Outline ?: return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                val pkg = screen.pkg.ifEmpty { front.orEmpty() }
                val wa = AppScreens.forPkg(pkg) as? WhatsAppScreen ?: return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                val header = wa.header(screen) ?: return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                formatChat(wa, header, screen)
            } else {
                when (val opened = openWhatsAppChat(env, chat)) {
                    is ChatOpen.Opened -> {
                        val wa = AppScreens.forPkg(opened.screen.pkg) as WhatsAppScreen
                        formatChat(wa, opened.name, opened.screen)
                    }
                    is ChatOpen.Several -> ToolTexts.whatsappSeveral(opened.names)
                    ChatOpen.NotFound -> ToolTexts.whatsappNotFound(chat)
                    is ChatOpen.Failed -> opened.why
                }
            }
        }
    }
}

/** Opens a WhatsApp chat by name, types [text], waits for Send to replace the mic, taps Send and verifies it appeared. */
object SendWhatsApp : AgentTool {
    override val spec = CoreHolder.spec("send_whatsapp")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val chat = call.args.getValue("chat").trim()
        val text = call.args.getValue("text").trim()
        if (chat.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("chat is empty"))
        if (text.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("message is empty"))
        if (findWhatsApp(env) == null) return PreparedStep.Unavailable(ToolTexts.NO_WHATSAPP)
        return PreparedStep.Ready(ToolTexts.whatsappSendDesc(chat, text)) {
            when (val opened = openWhatsAppChat(env, chat)) {
                is ChatOpen.Several -> ToolTexts.whatsappSeveral(opened.names)
                ChatOpen.NotFound -> ToolTexts.whatsappNotFound(chat)
                is ChatOpen.Failed -> opened.why
                is ChatOpen.Opened -> {
                    val pkg = opened.screen.pkg
                    val wa = AppScreens.forPkg(pkg) as WhatsAppScreen
                    val entry = wa.byId(opened.screen, "entry") ?: return@Ready ToolTexts.WHATSAPP_NO_ENTRY
                    if (!env.screen.type(entry.id, text)) return@Ready ToolTexts.WHATSAPP_NO_ENTRY
                    val readyToSend = env.screen.readWhenReady(
                        pkg,
                        timeoutMs = SEND_WAIT_MS,
                        until = { wa.byId(it, "send") != null },
                    ) ?: return@Ready ToolTexts.WHATSAPP_NO_SEND
                    val sendBtn = wa.byId(readyToSend, "send") ?: return@Ready ToolTexts.WHATSAPP_NO_SEND
                    if (!env.screen.tap(sendBtn.id)) return@Ready ToolTexts.WHATSAPP_NO_SEND
                    val wanted = normalizeMessage(text)
                    val after = env.screen.readWhenReady(
                        pkg,
                        timeoutMs = CONFIRM_WAIT_MS,
                        until = { wa.lastOutgoing(it) == wanted },
                    )
                    if (after != null) {
                        val newestIncoming = wa.chatLines(after).lastOrNull { it.sender != "You" }
                        ToolTexts.whatsappSent(opened.name, text, newestIncoming)
                    } else {
                        ToolTexts.WHATSAPP_SEND_UNCONFIRMED
                    }
                }
            }
        }
    }
}
