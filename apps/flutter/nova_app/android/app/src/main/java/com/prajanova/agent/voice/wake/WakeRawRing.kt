package com.prajanova.agent.voice.wake

/** Fixed-capacity ring buffer of mono PCM float samples, thread-safe for a reader snapshot. */
class WakeRawRing(val capacity: Int) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val buf = FloatArray(capacity)
    private var head = 0
    private var size = 0

    @Synchronized
    fun append(samples: FloatArray) {
        if (samples.isEmpty()) return
        val offset = if (samples.size > capacity) samples.size - capacity else 0
        val count = samples.size - offset
        val first = (capacity - head).coerceAtMost(count)
        System.arraycopy(samples, offset, buf, head, first)
        val rest = count - first
        if (rest > 0) {
            System.arraycopy(samples, offset + first, buf, 0, rest)
        }
        head = (head + count) % capacity
        size = (size + count).coerceAtMost(capacity)
    }

    @Synchronized
    fun snapshot(): FloatArray {
        val out = FloatArray(size)
        if (size == 0) return out
        val start = (head - size + capacity) % capacity
        val first = (capacity - start).coerceAtMost(size)
        System.arraycopy(buf, start, out, 0, first)
        val rest = size - first
        if (rest > 0) {
            System.arraycopy(buf, 0, out, first, rest)
        }
        return out
    }
}
