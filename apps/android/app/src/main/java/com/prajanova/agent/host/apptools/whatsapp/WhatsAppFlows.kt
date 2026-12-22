package com.prajanova.agent.host.apptools.whatsapp

import android.content.Intent
import android.net.Uri
import android.util.Log
import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.ItemKind
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.readWhenReady
import com.prajanova.agent.platform.apps.AppEntry
import java.net.URLEncoder

/** Result of navigating WhatsApp to a chat. */
sealed interface ChatOpen {
    data class Opened(val name: String, val screen: ScreenReading.Outline) : ChatOpen
    data class Several(val names: List<String>) : ChatOpen
    data object NotFound : ChatOpen
    data class Failed(val why: String) : ChatOpen
}

/** Deterministic screen flows for WhatsApp and WhatsApp Business. */
object WhatsAppFlows {
    private const val MAX_BACK_PRESSES = 3
    private const val SEND_WAIT_MS = 2_000L
    private const val CONFIRM_WAIT_MS = 4_000L
    private const val SEND_RECHECK_COUNT = 3
    private const val SEND_RECHECK_DELAY_MS = 1_000L
    private const val MIN_PHONE_DIGITS = 8
    private val WHITESPACE_RE = Regex("\\s+")

    fun findWhatsApp(env: ToolEnv): AppEntry? {
        val installed = env.apps.apps.value
        return WhatsAppScreen.PKGS.firstNotNullOfOrNull { pkg -> installed.firstOrNull { it.packageName == pkg } }
    }

    fun isPhoneNumber(contact: String): Boolean = contact.count { it.isDigit() } >= MIN_PHONE_DIGITS

    fun openLink(env: ToolEnv, pkg: String, url: String): Boolean = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .setPackage(pkg)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        env.ctx.startActivity(intent)
        true
    } catch (_: Throwable) {
        false
    }

    /** If WhatsApp is in front and inside a chat, returns that chat's header and screen. */
    fun currentOpenChat(env: ToolEnv): ChatOpen.Opened? {
        val front = env.screen.frontPackage()
        if (front != null && front !in WhatsAppScreen.PKGS) return null
        val screen = env.screen.read() as? ScreenReading.Outline ?: return null
        val pkg = screen.pkg.ifEmpty { front.orEmpty() }
        val wa = AppScreens.forPkg(pkg) as? WhatsAppScreen ?: return null
        val header = wa.header(screen) ?: return null
        return ChatOpen.Opened(header, screen)
    }

    /** Opens WhatsApp (or WhatsApp Business) and navigates via its own search to [name]. */
    suspend fun openChat(env: ToolEnv, name: String): ChatOpen {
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

    /** Opens a chat by phone number using `https://wa.me/<digits>` inside the WhatsApp package. */
    suspend fun openChatByNumber(
        env: ToolEnv,
        contact: String,
        text: String? = null,
        linkOpener: (ToolEnv, String, String) -> Boolean = WhatsAppFlows::openLink,
    ): ChatOpen {
        val app = findWhatsApp(env) ?: return ChatOpen.Failed(ToolTexts.NO_WHATSAPP)
        val pkg = app.packageName
        val wa = AppScreens.forPkg(pkg) as WhatsAppScreen
        val digits = contact.filter { it.isDigit() }
        val url = if (!text.isNullOrBlank()) {
            val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
            "https://wa.me/$digits?text=$encoded"
        } else {
            "https://wa.me/$digits"
        }
        if (!linkOpener(env, pkg, url)) return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
        env.screen.appOpened()
        val screen = env.screen.readWhenReady(
            pkg,
            until = { wa.header(it) != null || wa.byId(it, "send") != null },
        ) ?: return ChatOpen.Failed(ToolTexts.WHATSAPP_UNREADABLE)
        val header = wa.header(screen) ?: contact
        return ChatOpen.Opened(header, screen)
    }

    /** Sends [text] in the already-open chat and rechecks up to 3 times (1 s apart) before reporting unconfirmed. */
    suspend fun sendInOpenChat(
        env: ToolEnv,
        opened: ChatOpen.Opened,
        text: String,
        alreadyFilled: Boolean = false,
        delayMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    ): Pair<Boolean, String> {
        val pkg = opened.screen.pkg
        val wa = AppScreens.forPkg(pkg) as WhatsAppScreen
        val wanted = text.replace(WHITESPACE_RE, " ").trim()
        fun countWanted(r: ScreenReading.Outline): Int =
            wa.chatLines(r).count {
                it.text.replace(WHITESPACE_RE, " ").trim().equals(wanted, ignoreCase = true)
            }
        val beforeCount = countWanted(opened.screen)

        val readyToSend = if (alreadyFilled && wa.byId(opened.screen, "send") != null) {
            opened.screen
        } else {
            val entry = wa.byId(opened.screen, "entry") ?: return false to ToolTexts.WHATSAPP_NO_ENTRY
            if (!env.screen.type(entry.id, text)) return false to ToolTexts.WHATSAPP_NO_ENTRY
            env.screen.readWhenReady(
                pkg,
                timeoutMs = SEND_WAIT_MS,
                until = { wa.byId(it, "send") != null },
            ) ?: return false to ToolTexts.WHATSAPP_NO_SEND
        }
        val sendBtn = wa.byId(readyToSend, "send") ?: return false to ToolTexts.WHATSAPP_NO_SEND
        if (!env.screen.tap(sendBtn.id)) return false to ToolTexts.WHATSAPP_NO_SEND

        var lastRead: ScreenReading.Outline? = null
        fun matchesWanted(r: ScreenReading.Outline): Boolean {
            lastRead = r
            return countWanted(r) > beforeCount
        }

        var confirmed = env.screen.readWhenReady(
            pkg,
            timeoutMs = CONFIRM_WAIT_MS,
            until = ::matchesWanted,
        ) != null
        var checks = 0
        while (!confirmed && checks < SEND_RECHECK_COUNT) {
            checks++
            delayMs(SEND_RECHECK_DELAY_MS)
            val reread = env.screen.read() as? ScreenReading.Outline
            if (reread != null && matchesWanted(reread)) {
                confirmed = true
            }
        }
        return if (confirmed) {
            true to ToolTexts.whatsappSent(opened.name, text)
        } else {
            val tail = lastRead?.let { wa.chatLines(it).takeLast(3).asReversed() }.orEmpty()
                .joinToString(" || ") { "${it.sender}|${it.text}|${it.time}" }
            Log.i("NovaTool", "send unconfirmed to ${opened.name}; last lines: $tail")
            false to ToolTexts.whatsappSendUnconfirmed(opened.name)
        }
    }

    /** Formats the last [count] visible messages of [screen] newest first with a summary header line. */
    fun readOpenChat(wa: WhatsAppScreen, header: String, screen: ScreenReading.Outline, count: Int): String {
        val lines = wa.chatLines(screen).takeLast(count.coerceIn(1, 10)).asReversed()
        if (lines.isEmpty()) return ToolTexts.whatsappChatEmpty(header)
        val newestIncoming = lines.firstOrNull { it.sender != "You" }
        val firstLine = if (newestIncoming != null) {
            val whenPart = if (newestIncoming.time.isNotBlank()) " (${newestIncoming.time})" else ""
            "${newestIncoming.sender}'s last message$whenPart: ${newestIncoming.text}"
        } else {
            val newest = lines.first()
            val whenPart = if (newest.time.isNotBlank()) " (${newest.time})" else ""
            "You sent the last message$whenPart: ${newest.text}"
        }
        val body = lines.mapIndexed { idx, line ->
            val whenPart = if (line.time.isNotBlank()) " (${line.time})" else ""
            "${idx + 1}. ${line.sender}$whenPart: ${line.text}"
        }.joinToString("\n")
        return "$firstLine\nNewest first:\n$body"
    }
}
