package com.prajanova.agent.app.flutter

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prajanova.agent.app.AppGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Watching voice and slot topics sends the idle state and never creates the lazy objects. */
@RunWith(RobolectricTestRunner::class)
class LazyTopicsTest {
    @Test
    fun voiceAndSlotTopicsDoNotCreateTheirObjects() = runBlocking {
        val env = HostEnv(ApplicationProvider.getApplicationContext<Application>())
        val voice = VoiceBridge(env) { error("must not create the voice controller") }
        val state = voice.topics.getValue("voice.state")(emptyMap()).first() as Map<*, *>
        assertEquals("Idle", state["phase"])
        assertEquals(mapOf("in" to 0.0, "out" to 0.0), voice.topics.getValue("voice.levels")(emptyMap()).first())
        val slot = ModelsBridge().topics.getValue("models.slot")(emptyMap()).first() as Map<*, *>
        assertEquals("Unloaded", slot["state"])
        assertNull(AppGraph.voiceControllerIfCreated())
        assertNull(AppGraph.modelSlotIfCreated())
    }
}
