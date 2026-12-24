package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.host.phone.ScheduleTask
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RuleFormTest {
    @Test
    fun aTaskThatOnlyNotifiesSendsNothing() {
        org.junit.Assert.assertFalse(RuleForm(action = "agent", deliver = "notify").sends)
        org.junit.Assert.assertTrue(RuleForm(action = "agent", deliver = "Boss").sends)
        org.junit.Assert.assertTrue(RuleForm(action = "send_text", contact = "Mom").sends)
    }

    private val reply = ScheduledTask(
        id = 4, request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp",
        action = "write_reply", note = "tell her I'm asleep", windowFrom = "22:00", windowTo = "08:00",
    )

    @Test fun aSavedRuleComesBackUnchanged() {
        val checked = ScheduleTask.check(RuleForm.from(reply).toArgs()) as ScheduleTask.Checked
        assertEquals(reply.copy(id = 0), checked.task)
    }

    @Test fun switchingToATimeDropsTheReplyAndWindow() {
        val f = RuleForm.from(reply).withTrigger("time")
        assertEquals("send_text", f.action)
        assertEquals("", f.windowFrom)
        assertEquals(ScheduleTask.Ask("What should I send?"), ScheduleTask.check(f.toArgs()))
        val ok = ScheduleTask.check(f.copy(text = "Goodnight").toArgs()) as ScheduleTask.Checked
        assertEquals("Mom", ok.task.contact)
        assertEquals("07:00", ok.task.time)
    }

    @Test fun aTaskNeedsNoContact() {
        val f = RuleForm(request = "give me work news", contact = "Mom")
        assertEquals(null, f.toArgs()["contact"])
        assertEquals("agent", (ScheduleTask.check(f.toArgs()) as ScheduleTask.Checked).task.action)
    }
}
