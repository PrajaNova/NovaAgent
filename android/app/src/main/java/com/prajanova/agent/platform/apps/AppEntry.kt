package com.prajanova.agent.platform.apps

import android.content.pm.ApplicationInfo

/** Drawer chip groups, from `ApplicationInfo.category`. */
enum class AppCategory { SOCIAL, PRODUCTIVITY, MEDIA, GAMES, MAPS, NEWS, OTHER }

/** Maps an `ApplicationInfo.CATEGORY_*` value; audio, video and image all count as MEDIA. */
fun categoryOf(androidCategory: Int): AppCategory = when (androidCategory) {
    ApplicationInfo.CATEGORY_SOCIAL -> AppCategory.SOCIAL
    ApplicationInfo.CATEGORY_PRODUCTIVITY -> AppCategory.PRODUCTIVITY
    ApplicationInfo.CATEGORY_AUDIO, ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_IMAGE -> AppCategory.MEDIA
    ApplicationInfo.CATEGORY_GAME -> AppCategory.GAMES
    ApplicationInfo.CATEGORY_MAPS -> AppCategory.MAPS
    ApplicationInfo.CATEGORY_NEWS -> AppCategory.NEWS
    else -> AppCategory.OTHER
}

/** A launchable activity. [id] is `"$packageName/$activityName#$userSerial"`. */
data class AppEntry(
    val id: String,
    val label: String,
    val packageName: String,
    val activityName: String,
    val userSerial: Long,
    val isWork: Boolean,
    val category: AppCategory = AppCategory.OTHER,
) {
    /** Precomputed so search never re-normalizes labels. */
    val searchKey: String = AppSearch.normalize(label)
}

data class AppMatch(val app: AppEntry, val tier: Int)
