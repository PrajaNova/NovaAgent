package com.prajanova.agent.platform.apps

import com.prajanova.agent.core.CoreHolder

object AppSearch {
    const val EXACT = 0
    const val PREFIX = 1
    const val WORD_PREFIX = 2
    const val CONTAINS = 3
    const val SUBSEQUENCE = 4

    fun normalize(s: String): String = CoreHolder.appSearchNormalize(s)

    fun filter(query: String, apps: List<AppEntry>): List<AppMatch> = CoreHolder.appSearchFilter(query, apps)
}
