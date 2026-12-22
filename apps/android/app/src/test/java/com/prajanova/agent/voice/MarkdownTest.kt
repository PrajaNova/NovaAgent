package com.prajanova.agent.voice

import com.prajanova.agent.ui.chat.isSafeHttpUrl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureTimeMillis

class MarkdownTest {

    @Test
    fun bulletWithBoldAndText() {
        val blocks = Markdown.parse("- **Percentage:** 80%")
        assertEquals(
            listOf(
                MdBlock.Bullet(
                    items = listOf(
                        listOf(
                            MdSpan.Bold(listOf(MdSpan.Text("Percentage:"))),
                            MdSpan.Text(" 80%"),
                        ),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun fencedCodeBlock() {
        val input = """
            ```kotlin
            val x = 1
            println(x)
            ```
        """.trimIndent()
        val blocks = Markdown.parse(input)
        assertEquals(
            listOf(MdBlock.Code(lang = "kotlin", text = "val x = 1\nprintln(x)")),
            blocks,
        )
    }

    @Test
    fun unclosedFenceReadsUntilEndWithoutThrowing() {
        val input = "```python\nprint(1)\nprint(2)"
        val blocks = Markdown.parse(input)
        assertEquals(
            listOf(MdBlock.Code(lang = "python", text = "print(1)\nprint(2)")),
            blocks,
        )
    }

    @Test
    fun inlineCode() {
        val blocks = Markdown.parse("use `x` here")
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Text("use "),
                        MdSpan.InlineCode("x"),
                        MdSpan.Text(" here"),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun linkSpan() {
        val blocks = Markdown.parse("[a](https://x.y)")
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.Link("a", "https://x.y")))),
            blocks,
        )
    }

    @Test
    fun headingLevel1AndSubheadings() {
        assertEquals(
            listOf(MdBlock.Heading(1, listOf(MdSpan.Text("H")))),
            Markdown.parse("# H"),
        )
        assertEquals(
            listOf(MdBlock.Heading(3, listOf(MdSpan.Text("Sub")))),
            Markdown.parse("### Sub"),
        )
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.Text("####### Too deep")))),
            Markdown.parse("####### Too deep"),
        )
    }

    @Test
    fun numberedList() {
        val blocks = Markdown.parse("1. a\n2. b")
        assertEquals(
            listOf(
                MdBlock.Numbered(
                    start = 1,
                    items = listOf(
                        listOf(MdSpan.Text("a")),
                        listOf(MdSpan.Text("b")),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun quoteBlock() {
        val blocks = Markdown.parse("> q")
        assertEquals(
            listOf(MdBlock.Quote(listOf(MdSpan.Text("q")))),
            blocks,
        )
    }

    @Test
    fun horizontalRule() {
        assertEquals(listOf(MdBlock.Rule), Markdown.parse("---"))
        assertEquals(listOf(MdBlock.Rule), Markdown.parse("***"))
    }

    @Test
    fun unclosedBoldIsLiteralText() {
        val blocks = Markdown.parse("**unclosed")
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.Text("**unclosed")))),
            blocks,
        )
    }

    @Test
    fun italicAndUnderscoreInIdentifiers() {
        val blocks = Markdown.parse("*em* and foo_bar_baz")
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Italic(listOf(MdSpan.Text("em"))),
                        MdSpan.Text(" and foo_bar_baz"),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun hugeInputParsesWithin200Ms() {
        val line = "- **Item:** `code` and *italic* with [link](https://example.com/a/b)"
        val input = (1..10_000).joinToString("\n") { i ->
            if (i % 100 == 0) "# Heading $i" else line
        }
        // Warm up JIT slightly on a tiny input, then measure 10k lines.
        Markdown.parse("# Warmup\n- **x:** `y`")
        var count = 0
        val elapsedMs = measureTimeMillis {
            count = Markdown.parse(input).size
        }
        assertTrue("Expected >= 100 blocks, got $count", count >= 100)
        assertTrue("Expected < 200 ms, took $elapsedMs ms", elapsedMs < 200)
    }

    @Test
    fun pathologicalUnclosedDelimitersDoNotBacktrack() {
        val input = "**".repeat(3000) + "*".repeat(3000) + "`".repeat(3000) + "[a ".repeat(3000)
        val elapsedMs = measureTimeMillis {
            val blocks = Markdown.parse(input)
            assertTrue(blocks.isNotEmpty())
        }
        assertTrue("Expected < 200 ms, took $elapsedMs ms", elapsedMs < 200)
    }

    @Test
    fun repeatedUnclosedLinkUrlsParseLinearly() {
        Markdown.parse("[a](https://warmup.example)")
        val input = "[a](x ".repeat(10_000)
        val elapsedMs = measureTimeMillis {
            val blocks = Markdown.parse(input)
            assertEquals(listOf(MdBlock.Paragraph(listOf(MdSpan.Text(input)))), blocks)
        }
        assertTrue("Expected < 200 ms, took $elapsedMs ms", elapsedMs < 200)
    }

    @Test
    fun validLinkAfterUnclosedLinkUrlIsParsed() {
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Text("[a](unclosed "),
                        MdSpan.Link("b", "https://example.com"),
                    ),
                ),
            ),
            Markdown.parse("[a](unclosed [b](https://example.com)"),
        )
        val prefix = "[a]( ".repeat(5_000)
        val elapsedMs = measureTimeMillis {
            val blocks = Markdown.parse(prefix + "[b](https://example.com)")
            assertEquals(
                listOf(
                    MdBlock.Paragraph(
                        listOf(
                            MdSpan.Text(prefix),
                            MdSpan.Link("b", "https://example.com"),
                        ),
                    ),
                ),
                blocks,
            )
        }
        assertTrue("Expected < 200 ms, took $elapsedMs ms", elapsedMs < 200)
    }

    @Test
    fun tripleMarkersInsideItalic() {
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Italic(
                            listOf(
                                MdSpan.Text("a "),
                                MdSpan.Bold(listOf(MdSpan.Italic(listOf(MdSpan.Text("b"))))),
                                MdSpan.Text(" c"),
                            ),
                        ),
                    ),
                ),
            ),
            Markdown.parse("*a ***b*** c*"),
        )
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Italic(
                            listOf(
                                MdSpan.Text("a "),
                                MdSpan.Bold(listOf(MdSpan.Text("b"))),
                            ),
                        ),
                    ),
                ),
            ),
            Markdown.parse("*a **b***"),
        )
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Text("*a "),
                        MdSpan.Bold(listOf(MdSpan.Italic(listOf(MdSpan.Text("b"))))),
                    ),
                ),
            ),
            Markdown.parse("*a ***b***"),
        )
    }

    @Test
    fun blankLinesInsideBulletListContinueSameList() {
        assertEquals(
            listOf(
                MdBlock.Bullet(
                    items = listOf(
                        listOf(MdSpan.Text("a")),
                        listOf(MdSpan.Text("b")),
                        listOf(MdSpan.Text("c")),
                    ),
                ),
            ),
            Markdown.parse("- a\n\n- b\n\n\n- c"),
        )
        assertEquals(
            listOf(
                MdBlock.Bullet(items = listOf(listOf(MdSpan.Text("a")))),
                MdBlock.Paragraph(listOf(MdSpan.Text("para"))),
            ),
            Markdown.parse("- a\n\npara"),
        )
    }

    @Test
    fun blankLinesInsideNumberedListContinueSameList() {
        assertEquals(
            listOf(
                MdBlock.Numbered(
                    start = 1,
                    items = listOf(
                        listOf(MdSpan.Text("a")),
                        listOf(MdSpan.Text("b")),
                        listOf(MdSpan.Text("c")),
                    ),
                ),
            ),
            Markdown.parse("1. a\n\n2. b\n\n\n3. c"),
        )
        assertEquals(
            listOf(
                MdBlock.Numbered(start = 1, items = listOf(listOf(MdSpan.Text("a")))),
                MdBlock.Bullet(items = listOf(listOf(MdSpan.Text("b")))),
            ),
            Markdown.parse("1. a\n\n- b"),
        )
    }

    @Test
    fun multiBacktickInlineCodeSpan() {
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.InlineCode("`x`")))),
            Markdown.parse("`` `x` ``"),
        )
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.InlineCode("``foo``")))),
            Markdown.parse("``` ``foo`` ```"),
        )
        assertEquals(
            listOf(MdBlock.Paragraph(listOf(MdSpan.InlineCode("a`b")))),
            Markdown.parse("``a`b``"),
        )
        assertEquals(
            listOf(
                MdBlock.Paragraph(
                    listOf(
                        MdSpan.Italic(
                            listOf(
                                MdSpan.Text("a "),
                                MdSpan.InlineCode("`*`"),
                                MdSpan.Text(" b"),
                            ),
                        ),
                    ),
                ),
            ),
            Markdown.parse("*a `` `*` `` b*"),
        )
    }

    @Test
    fun unclosedMultiBacktickRunsParseLinearly() {
        val input = (1..500).joinToString(" ") { "`".repeat(it) }
        val elapsedMs = measureTimeMillis {
            val blocks = Markdown.parse(input)
            assertTrue(blocks.isNotEmpty())
        }
        assertTrue("Expected < 200 ms, took $elapsedMs ms", elapsedMs < 200)
    }

    @Test
    fun httpUrlFilterAllowsOnlyHttpAndHttps() {
        assertTrue(isSafeHttpUrl("https://example.com/path?q=1"))
        assertTrue(isSafeHttpUrl("HTTP://example.com"))
        assertFalse(isSafeHttpUrl("javascript:alert(1)"))
        assertFalse(isSafeHttpUrl("file:///sdcard/secret.txt"))
        assertFalse(isSafeHttpUrl("tel:+15551234"))
        assertFalse(isSafeHttpUrl(""))
    }
}
