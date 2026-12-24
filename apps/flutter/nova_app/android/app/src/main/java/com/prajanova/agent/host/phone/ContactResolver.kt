package com.prajanova.agent.host.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.core.content.ContextCompat
import java.util.Locale

data class ContactOption(val name: String, val number: String, val label: String)

sealed interface ContactLookup {
    data class Found(val option: ContactOption) : ContactLookup
    data class Ambiguous(val options: List<ContactOption>) : ContactLookup
    object NotFound : ContactLookup
    object NoPermission : ContactLookup
}

/**
 * Resolves a spoken or typed name (or a phone number) to a dialable number.
 * [resolve] does a blocking ContentResolver query for names: callers run it on an IO dispatcher.
 */
class ContactResolver(context: Context) {
    private val ctx = context.applicationContext

    fun resolve(who: String): ContactLookup {
        val query = who.trim()
        if (PHONE_REGEX.matches(query)) {
            val number = query.filter { it != ' ' && it != '-' && it != '(' && it != ')' }
            return ContactLookup.Found(ContactOption(number, number, ""))
        }
        if (query.isEmpty()) return ContactLookup.NotFound
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return ContactLookup.NoPermission
        }
        val rows = queryRows(query)
        if (rows.isEmpty()) return ContactLookup.NotFound
        val exact = rows.filter { it.name.equals(query, ignoreCase = true) }
        val chosen = exact.ifEmpty { rows }
        // Same number stored twice (e.g. linked accounts) is not ambiguous.
        val distinct = chosen.distinctBy { it.number.filter { c -> c.isDigit() || c == '+' } }
        return if (distinct.size == 1) ContactLookup.Found(distinct[0]) else ContactLookup.Ambiguous(distinct)
    }

    /** The first email address stored for the contact called [name], or null (no permission, no match, no email). */
    fun emailOf(name: String): String? {
        val q = name.trim()
        if (q.isEmpty() || ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Email.CONTENT_FILTER_URI, Uri.encode(q))
        return try {
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    /** Every contact's primary display name, sorted, blanks dropped, case-insensitive duplicates removed. Blocking: call on IO. */
    fun allNames(): List<String> {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val names = ArrayList<String>()
        try {
            ctx.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                null,
                null,
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim()
                    if (!name.isNullOrEmpty()) names += name
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return names
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    private fun queryRows(query: String): List<ContactOption> {
        val uri = Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(query))
        val projection = arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL)
        val out = ArrayList<ContactOption>()
        try {
            ctx.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val number = c.getString(1) ?: continue
                    val label = Phone.getTypeLabel(ctx.resources, c.getInt(2), c.getString(3)).toString()
                    out += ContactOption(c.getString(0) ?: query, number, label)
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        }
        return out
    }

    private companion object {
        val PHONE_REGEX = Regex("^(?=(?:\\D*\\d){3})[+0-9 ()-]{5,}$")
    }
}
