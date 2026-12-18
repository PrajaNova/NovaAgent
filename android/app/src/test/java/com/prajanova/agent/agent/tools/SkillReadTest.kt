package com.prajanova.agent.agent.tools

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolRegistry
import com.prajanova.agent.agent.exec.ContactResolver
import com.prajanova.agent.agent.exec.PreparedStep.Ready
import com.prajanova.agent.agent.exec.SystemActions
import com.prajanova.agent.agent.exec.ToolExecutor
import com.prajanova.agent.apps.AppActions
import com.prajanova.agent.apps.AppEntry
import com.prajanova.agent.apps.AppRepository
import com.prajanova.agent.apps.FakeAppSource
import com.prajanova.agent.notes.NotesDb
import com.prajanova.agent.notes.NotesRepository
import com.prajanova.agent.skills.Skill
import com.prajanova.agent.skills.SkillCatalog
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SkillReadTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(app, NotesDb::class.java).allowMainThreadQueries().build()
    private val now = LocalDateTime.of(2026, 12, 16, 10, 0)
    private val noActions = object : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }
    private val catalog = SkillCatalog(
        listOf(
            Skill("find_my_file", "Find my file", "Find a file.", listOf("find_files"), "1. Call find_files."),
            Skill("bedtime", "Bedtime", "Wind down.", listOf("set_alarm"), "1. Set the alarm."),
        ),
    )
    private val exec = ToolExecutor(
        context = app,
        registry = ToolRegistry(),
        apps = AppRepository(FakeAppSource(emptyList()), CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined),
        appActions = noActions,
        contacts = ContactResolver(app),
        system = SystemActions(app),
        notes = NotesRepository(db.dao()) { 1L },
        reminders = { error("unused") },
        io = Dispatchers.Unconfined,
        skills = catalog,
    )

    @After fun tearDown() = db.close()

    private suspend fun read(id: String): String {
        val step = exec.prepare(listOf(ToolCall("skill_read", mapOf("id" to id))), now).single() as Ready
        assertFalse(step.needsConfirm)
        return exec.runAll(listOf(step)).single()
    }

    @Test fun returnsTheBodyForAKnownId() = runTest {
        assertEquals("1. Call find_files.", read("find_my_file"))
    }

    @Test fun unknownIdListsValidIds() = runTest {
        assertEquals("No skill 'nope'. Skills: find_my_file, bedtime", read("nope"))
    }

    @Test fun isCoreAndLast() {
        assertTrue(SkillRead.core)
        assertEquals("skill_read", ALL_TOOLS.last().spec.name)
    }
}
