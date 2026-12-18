package com.prajanova.agent.apps

/**
 * Decides whether a rendered monochrome layer is a usable glyph. Some apps ship an opaque bitmap as their
 * monochrome layer, which would draw as a solid square; those get re-drawn with luminance as alpha and, if
 * still a square (or empty), fall back to the letter.
 */
object IconCoverage {
    /** At or above this share of opaque pixels the layer is treated as a filled square. */
    const val OPAQUE = 0.85f

    /** Below this share there is nothing visible to draw. */
    const val EMPTY = 0.02f

    /** A pixel counts as covered at this alpha (0–255) or above. */
    const val ALPHA_THRESHOLD = 128

    enum class Decision { USE, TRY_LUMINANCE, LETTER }

    /**
     * How solidly the glyph fills its own bounding box, 0–1, for a row-major image [width] pixels wide whose
     * [alphas] are 0–255. Measured inside the opaque area's bounds so an opaque square inset in the layer
     * still reads as full (about 1) while outlines and discs stay lower. Returns 0 when under [EMPTY] of the
     * image is covered at all.
     */
    fun coverage(alphas: IntArray, width: Int): Float {
        if (alphas.isEmpty() || width <= 0) return 0f
        var n = 0
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
        for (i in alphas.indices) {
            if (alphas[i] < ALPHA_THRESHOLD) continue
            n++
            val x = i % width
            val y = i / width
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        if (n.toFloat() / alphas.size < EMPTY) return 0f
        val box = (maxX - minX + 1) * (maxY - minY + 1)
        return n.toFloat() / box
    }

    /** What to do with a layer drawn as-is with this coverage. */
    fun decide(coverage: Float): Decision = when {
        coverage >= OPAQUE -> Decision.TRY_LUMINANCE
        coverage < EMPTY -> Decision.LETTER
        else -> Decision.USE
    }

    /** Whether a luminance-to-alpha re-draw with this coverage is a usable glyph. */
    fun usable(coverage: Float): Boolean = coverage >= EMPTY && coverage < OPAQUE
}
