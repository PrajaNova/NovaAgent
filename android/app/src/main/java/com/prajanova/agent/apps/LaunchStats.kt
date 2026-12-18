package com.prajanova.agent.apps

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Counts launches made from this launcher, on the phone only. Per app it keeps a count and the sequence
 * number of its latest launch, so ties go to the more recent one without depending on the wall clock.
 */
class LaunchStats(private val dataStore: DataStore<Preferences>) {

    suspend fun record(id: String) {
        dataStore.edit { p ->
            val seq = (p[SEQ] ?: 0L) + 1
            p[SEQ] = seq
            val count = intPreferencesKey(COUNT + id)
            p[count] = (p[count] ?: 0) + 1
            p[longPreferencesKey(LAST + id)] = seq
        }
    }

    /** Every launched id, most launched first; ties go to the more recent launch. */
    val ranked: Flow<List<String>> = dataStore.data.map { p ->
        val rows = ArrayList<Triple<String, Int, Long>>()
        for ((key, value) in p.asMap()) {
            if (!key.name.startsWith(COUNT) || value !is Int) continue
            val id = key.name.substring(COUNT.length)
            rows += Triple(id, value, p[longPreferencesKey(LAST + id)] ?: 0L)
        }
        rows.sortWith(compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third })
        rows.map { it.first }
    }

    /** The top [RECENT] ids of [ranked]. */
    val recent: Flow<List<String>> = ranked.map { it.take(RECENT) }

    companion object {
        const val RECENT = 4
        private const val COUNT = "c:"
        private const val LAST = "t:"
        private val SEQ = longPreferencesKey("seq")
    }
}
