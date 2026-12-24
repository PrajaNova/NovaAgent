package com.prajanova.agent.host.phone

import com.prajanova.agent.host.apptools.whatsapp.WhatsAppScreen
import com.prajanova.agent.host.apptools.youtube.YouTubeScreen

object AppScreens {
    val ALL: List<AppScreen> = listOf(YouTubeScreen) + WhatsAppScreen.PKGS.map(::WhatsAppScreen)

    fun forPkg(pkg: String): AppScreen? = ALL.firstOrNull { it.pkg == pkg }
}
