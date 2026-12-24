package com.prajanova.agent.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeDumpPruneTest {

    @Test
    fun keepsNewestFilesByModificationTimeAcrossRestarts() {
        val dir = File("build/wake-dump-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            // Simulate older run segments seg_11..seg_20 with older timestamps.
            for (i in 11..20) {
                File(dir, "seg_$i.wav").apply {
                    writeBytes(byteArrayOf(0))
                    setLastModified(1_000L * i)
                }
            }
            // Simulate new run segment seg_1 with a newer timestamp than seg_20.
            File(dir, "seg_1.wav").apply {
                writeBytes(byteArrayOf(1))
                setLastModified(50_000L)
            }

            VoiceService.pruneWakeDumps(dir, maxFiles = 10)

            val remaining = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val expected = (12..20).map { "seg_$it.wav" }.toSet() + "seg_1.wav"
            assertEquals(expected, remaining)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun breaksTimestampTiesByNumericSegmentOrder() {
        val dir = File("build/wake-dump-tie-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            for (i in 1..12) {
                File(dir, "seg_$i.wav").apply {
                    writeBytes(byteArrayOf(0))
                    setLastModified(10_000L)
                }
            }

            VoiceService.pruneWakeDumps(dir, maxFiles = 10)

            val remaining = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val expected = (3..12).map { "seg_$it.wav" }.toSet()
            assertEquals(expected, remaining)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pruneNeverDeletesRawDumps() {
        val dir = File("build/wake-dump-raw-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(dir, "raw_20261223-120000.wav").apply {
                writeBytes(byteArrayOf(9))
                setLastModified(100L)
            }
            for (i in 1..12) {
                File(dir, "seg_$i.wav").apply {
                    writeBytes(byteArrayOf(0))
                    setLastModified(1_000L * i)
                }
            }

            VoiceService.pruneWakeDumps(dir, maxFiles = 10)

            val remaining = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
            val expected = (3..12).map { "seg_$it.wav" }.toSet() + "raw_20261223-120000.wav"
            assertEquals(expected, remaining)
        } finally {
            dir.deleteRecursively()
        }
    }
}
