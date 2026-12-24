package com.prajanova.agent.host.phone

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.host.phone.ContactLookup.Ambiguous
import com.prajanova.agent.host.phone.ContactLookup.Found
import com.prajanova.agent.host.phone.ContactLookup.NotFound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Serves canned rows for any query, standing in for the contacts provider. */
class FakeContactsProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
        val c = MatrixCursor(arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL))
        rows.forEach { c.addRow(arrayOf<Any?>(it.first, it.second, Phone.TYPE_MOBILE, null)) }
        return c
    }
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    companion object { var rows: List<Pair<String, String>> = emptyList() }
}

@RunWith(RobolectricTestRunner::class)
class ContactResolverTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val resolver = ContactResolver(app)

    @Before fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        Robolectric.buildContentProvider(FakeContactsProvider::class.java).create(ContactsContract.AUTHORITY)
        FakeContactsProvider.rows = emptyList()
    }

    @Test fun oneMatchIsFound() {
        FakeContactsProvider.rows = listOf("Mom" to "555 0100")
        val f = resolver.resolve("mom") as Found
        assertEquals("Mom", f.option.name)
        assertEquals("555 0100", f.option.number)
        assertTrue(f.option.label.isNotEmpty())
    }

    @Test fun twoNumbersAreAmbiguous() {
        FakeContactsProvider.rows = listOf("Mom" to "555 0100", "Mom" to "555 0199")
        assertEquals(2, (resolver.resolve("Mom") as Ambiguous).options.size)
    }

    @Test fun duplicateNumberIsFound() {
        FakeContactsProvider.rows = listOf("Mom" to "555 0100", "Mom" to "5550100")
        assertTrue(resolver.resolve("Mom") is Found)
    }

    @Test fun exactMatchBeatsPartial() {
        FakeContactsProvider.rows = listOf("Mommy's Office" to "555 0111", "Mom" to "555 0100")
        assertEquals("Mom", (resolver.resolve("mom") as Found).option.name)
    }

    @Test fun noRowsIsNotFound() {
        assertEquals(NotFound, resolver.resolve("nobody"))
    }
}
