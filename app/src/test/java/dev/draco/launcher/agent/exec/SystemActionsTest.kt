package dev.draco.launcher.agent.exec

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.agent.exec.ContactLookup.Found
import dev.draco.launcher.agent.exec.ContactLookup.NoPermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@Suppress("DEPRECATION") // ShadowPackageManager.addResolveInfoForIntent
@RunWith(RobolectricTestRunner::class)
class SystemActionsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val actions = SystemActions(app)
    private val resolver = ContactResolver(app)
    private val pm get() = shadowOf(app.packageManager)

    private fun resolveInfo(pkg: String) = ResolveInfo().apply {
        activityInfo = ActivityInfo().apply {
            packageName = pkg
            name = "$pkg.Main"
            exported = true
        }
    }

    @Test fun numberIsFoundWithoutPermission() {
        val found = resolver.resolve("+91 98765 43210") as Found
        assertEquals("+919876543210", found.option.number)
    }

    @Test fun numberNormalisesPunctuation() {
        assertEquals("5551234567", (resolver.resolve("(555) 123-4567") as Found).option.number)
    }

    @Test fun nameWithoutPermission() {
        assertEquals(NoPermission, resolver.resolve("mom"))
    }

    @Test fun askGeminiFiresAssist() {
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_ASSIST), resolveInfo("com.google.android.googlequicksearchbox"))
        assertTrue(actions.askGemini())
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_ASSIST, started.action)
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun askGeminiNoAssistant() {
        assertFalse(actions.askGemini())
    }

    @Test fun sendToClaudeTargetsPackage() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage("com.anthropic.claude")
        pm.addResolveInfoForIntent(send, resolveInfo("com.anthropic.claude"))
        assertTrue(actions.sendToClaude("hi"))
        val started = shadowOf(app).nextStartedActivity
        assertEquals("com.anthropic.claude", started.`package`)
        assertEquals("hi", started.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test fun sendToClaudeBlankUsesLaunchIntent() {
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName("com.anthropic.claude", "com.anthropic.claude.Main"))
        pm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage("com.anthropic.claude"),
            resolveInfo("com.anthropic.claude"),
        )
        assertTrue(actions.sendToClaude("  "))
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_MAIN, started.action)
    }

    @Test fun sendToClaudeNotInstalled() {
        assertFalse(actions.sendToClaude("hi"))
    }
}
