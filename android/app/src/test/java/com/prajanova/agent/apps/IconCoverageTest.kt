package com.prajanova.agent.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IconCoverageTest {
    /** A [size]×[size] alpha image with [paint](x, y) pixels opaque. */
    private fun image(size: Int, paint: (Int, Int) -> Boolean) =
        IntArray(size * size) { i -> if (paint(i % size, i / size)) 255 else 0 }

    @Test fun insetOpaqueSquareIsFull() {
        // The "United" case: a solid square in the middle of the layer, not filling the bitmap.
        val img = image(20) { x, y -> x in 5..14 && y in 5..14 }
        assertEquals(1f, IconCoverage.coverage(img, 20), 1e-6f)
        assertEquals(IconCoverage.Decision.TRY_LUMINANCE, IconCoverage.decide(IconCoverage.coverage(img, 20)))
    }

    @Test fun outlineGlyphIsUsedAsIs() {
        val img = image(20) { x, y -> (x in 5..14 && (y == 5 || y == 14)) || (y in 5..14 && (x == 5 || x == 14)) }
        val c = IconCoverage.coverage(img, 20)
        assertEquals(36f / 100f, c, 1e-6f)
        assertEquals(IconCoverage.Decision.USE, IconCoverage.decide(c))
    }

    @Test fun filledDiscStaysAGlyph() {
        // About pi/4 of its box: a round icon must not be mistaken for a square.
        val img = image(40) { x, y -> (x - 19.5) * (x - 19.5) + (y - 19.5) * (y - 19.5) <= 15.0 * 15.0 }
        assertEquals(IconCoverage.Decision.USE, IconCoverage.decide(IconCoverage.coverage(img, 40)))
    }

    @Test fun faintPixelsDoNotCount() {
        val img = IntArray(100) { 60 }
        assertEquals(0f, IconCoverage.coverage(img, 10), 1e-6f)
    }

    @Test fun nearlyEmptyLayerFallsBackToLetter() {
        val img = image(20) { x, y -> x == 3 && y == 3 }
        assertEquals(0f, IconCoverage.coverage(img, 20), 1e-6f)
        assertEquals(IconCoverage.Decision.LETTER, IconCoverage.decide(0f))
        assertEquals(0f, IconCoverage.coverage(IntArray(0), 0), 1e-6f)
    }

    @Test fun luminanceResultMustBeAGlyph() {
        assertTrue(IconCoverage.usable(0.4f))
        assertFalse(IconCoverage.usable(0.9f)) // still a square
        assertFalse(IconCoverage.usable(0f)) // nothing left
    }
}
