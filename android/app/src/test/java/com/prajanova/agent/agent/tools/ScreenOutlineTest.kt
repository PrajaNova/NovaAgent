package com.prajanova.agent.agent.tools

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
            "1. input \"Search\"\n2. button \"Fastest\"\n- \"12 min via NH48\"",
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

    @Test fun theModelSeesShortLabelsWhileLinesKeepTheFullOne() {
        val long = "word ".repeat(30).trim()
        val r = outline("com.example", ScreenNode(children = listOf(ScreenNode(text = long, clickable = true)))) as ScreenReading.Outline
        assertEquals("1. button \"${long.take(ScreenOutline.MAX_SHOWN)}…\"", r.text)
        assertEquals(long, r.lines.single().label)
    }

    @Test fun aRowTakesItsNameFromItsChildrenWhichAreThenNotRepeated() {
        val row = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Display"), ScreenNode(text = "Brightness")))
        val r = outline("com.example", ScreenNode(children = listOf(row, ScreenNode(text = "Footer")))) as ScreenReading.Outline
        assertEquals("1. button \"Display, Brightness\"\n- \"Footer\"", r.text)
    }

    @Test fun textInsideAButtonCarriesTheButtonsOwnWordsForTheRiskCheck() {
        val button = ScreenNode(desc = "Delete chat", clickable = true, children = listOf(ScreenNode(text = "Mom")))
        val r = outline("com.example", ScreenNode(children = listOf(button))) as ScreenReading.Outline
        assertTrue(r.lines.single { it.label == "Mom" }.tapText.contains("Delete chat"))
    }

    @Test fun aWrapperAroundOtherButtonsHidesNothing() {
        val wrapper = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Hello"), ScreenNode(text = "Send", clickable = true)))
        val r = outline("com.example", ScreenNode(children = listOf(wrapper))) as ScreenReading.Outline
        assertEquals("1. button\n2. text \"Hello\"\n3. button \"Send\"", r.text)
        assertEquals("", r.lines.first().name)
    }

    @Test fun tapTextHasEveryWordOnTheButtonNotJustTheShownLabel() {
        fun first(n: ScreenNode) = (outline("com.example", n) as ScreenReading.Outline).lines.first()
        assertTrue(first(ScreenNode(text = "\uE001", desc = "Send", clickable = true)).tapText.contains("Send"))
        assertTrue(first(ScreenNode(desc = "Order 123", clickable = true, children = listOf(ScreenNode(text = "Pay now")))).tapText.contains("Pay now"))
        assertTrue(first(ScreenNode(text = "x".repeat(300) + " delete", clickable = true)).tapText.contains("delete"))
    }

    @Test fun switchesShowTheirStateIncludingInsideARow() {
        val row = ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Wi-Fi"), ScreenNode(checked = true)))
        val r = outline("com.example", ScreenNode(children = listOf(row, ScreenNode(text = "Dark", clickable = true, checked = false)))) as ScreenReading.Outline
        assertTrue(r.text, r.text.startsWith("1. button \"Wi-Fi\" (on)\n"))
        assertTrue(r.text, r.text.endsWith("button \"Dark\" (off)"))
    }

    @Test fun bankAndWalletAppsAreDenied() {
        assertTrue(ScreenOutline.denied("com.dbs.sg.digibank"))
        assertTrue(ScreenOutline.denied("com.samsung.android.wallet"))
        assertTrue(!ScreenOutline.denied("com.android.settings"))
    }

    @Test fun anEmptyScreenIsEmpty() {
        assertEquals(ScreenReading.Empty, outline("com.example", ScreenNode(children = listOf(ScreenNode()))))
    }
}
