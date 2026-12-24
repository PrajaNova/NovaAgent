package com.prajanova.agent.voice.wake

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class WakeRawRingTest {

    @Test
    fun keepsLastSamplesInOrderAfterWrapping() {
        val ring = WakeRawRing(capacity = 5)
        assertArrayEquals(floatArrayOf(), ring.snapshot(), 0f)

        ring.append(floatArrayOf())
        assertArrayEquals(floatArrayOf(), ring.snapshot(), 0f)

        ring.append(floatArrayOf(1f, 2f, 3f))
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), ring.snapshot(), 0f)

        ring.append(floatArrayOf(4f, 5f, 6f, 7f))
        assertArrayEquals(floatArrayOf(3f, 4f, 5f, 6f, 7f), ring.snapshot(), 0f)

        // Chunk larger than capacity keeps only its final capacity samples.
        ring.append(floatArrayOf(10f, 11f, 12f, 13f, 14f, 15f, 16f))
        assertArrayEquals(floatArrayOf(12f, 13f, 14f, 15f, 16f), ring.snapshot(), 0f)
    }

    @Test
    fun exactMultipleOfCapacityPreservesOrder() {
        val ring = WakeRawRing(capacity = 4)
        ring.append(floatArrayOf(1f, 2f))
        ring.append(floatArrayOf(3f, 4f))
        assertArrayEquals(floatArrayOf(1f, 2f, 3f, 4f), ring.snapshot(), 0f)

        ring.append(floatArrayOf(5f, 6f, 7f, 8f))
        assertArrayEquals(floatArrayOf(5f, 6f, 7f, 8f), ring.snapshot(), 0f)
    }
}
