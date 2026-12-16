package dev.draco.launcher.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOutlineTest {
    private fun outline(pkg: String, root: ScreenNode) = ScreenOutline.build(pkg, root)

    @Test fun listsOnlyUsefulNodesNumberedFromOne() {
        val root = ScreenNode(children = listOf(
            ScreenNode(), // empty layout: skipped
            ScreenNode(text = "Search", editable = true),
            ScreenNode(text = "Fastest", clickable = true),
            ScreenNode(text = "12 min via NH48"),
            ScreenNode(scrollable = true),
        ))
        val r = outline("com.google.android.apps.maps", root) as ScreenReading.Outline
        assertEquals(
            "1. input \"Search\"\n2. button \"Fastest\"\n3. text \"12 min via NH48\"\n4. list",
            r.text,
        )
        assertEquals(listOf(1, 2, 3, 4), r.lines.map { it.id })
    }

    @Test fun passwordFieldsAreMarkedAndTheirTextIsNeverShown() {
        val root = ScreenNode(children = listOf(ScreenNode(text = "hunter2", password = true, editable = true)))
        val r = outline("com.example", root) as ScreenReading.Outline
        assertTrue(r.text, r.text.contains(ScreenOutline.PASSWORD_MARK))
        assertTrue(r.text, !r.text.contains("hunter2"))
    }

    @Test fun paymentAndSecurityAppsAreDeniedWithoutReadingAnything() {
        val root = ScreenNode(children = listOf(ScreenNode(text = "Pay", clickable = true)))
        assertTrue(outline("com.phonepe.app", root) is ScreenReading.Denied)
        assertTrue(outline("com.google.android.permissioncontroller", root) is ScreenReading.Denied)
    }

    @Test fun capsLinesAndLabelLength() {
        val many = ScreenNode(children = (1..100).map { ScreenNode(text = "item $it".padEnd(200, 'x'), clickable = true) })
        val r = outline("com.example", many) as ScreenReading.Outline
        assertEquals(ScreenOutline.MAX_LINES, r.lines.size)
        assertTrue(r.lines.all { it.label.length <= ScreenOutline.MAX_LABEL })
    }

    @Test fun anEmptyScreenIsEmpty() {
        assertEquals(ScreenReading.Empty, outline("com.example", ScreenNode(children = listOf(ScreenNode()))))
    }
}
