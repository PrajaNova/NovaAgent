package dev.draco.launcher.apps

/** A launchable activity. [id] is `"$packageName/$activityName#$userSerial"`. */
data class AppEntry(
    val id: String,
    val label: String,
    val packageName: String,
    val activityName: String,
    val userSerial: Long,
    val isWork: Boolean,
) {
    /** Precomputed so search never re-normalizes labels. */
    val searchKey: String = AppSearch.normalize(label)
}

data class AppMatch(val app: AppEntry, val tier: Int)
