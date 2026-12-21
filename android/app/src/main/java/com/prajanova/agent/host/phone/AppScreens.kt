package com.prajanova.agent.host.phone

object AppScreens {
    val ALL: List<AppScreen> = listOf(YouTubeScreen)

    fun forPkg(pkg: String): AppScreen? = ALL.firstOrNull { it.pkg == pkg }
}
