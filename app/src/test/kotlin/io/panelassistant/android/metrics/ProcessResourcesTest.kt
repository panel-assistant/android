package io.panelassistant.android.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessResourcesTest {
    private val hour = 3_600_000L

    @Test
    fun aClimbShowsAgainstTheFirstAndHighestReading() {
        val readings = ArrayDeque(
            listOf(
                ProcessResourceReading(100, 300, 200 * 1024, 40 * 1024, 60 * 1024),
                ProcessResourceReading(140, 420, 260 * 1024, 90 * 1024, 80 * 1024),
                ProcessResourceReading(120, 410, 250 * 1024, 50 * 1024, 85 * 1024),
            ),
        )
        val resources = ProcessResources { readings.removeFirst() }
        resources.sample(ProcessResources.SETTLED_MS)
        resources.sample(1 * hour)

        assertEquals(
            "[app resources] running_h=50 threads=120 (first 100, highest 140) open_files=410 (first 300, highest 420) " +
                "memory_mb=250 (first 200, highest 260) java_heap_mb=50 (first 40, highest 90) native_heap_mb=85 (first 60, highest 85)",
            resources.sample(50 * hour),
        )
    }

    @Test
    fun aRefusedReadingIsUnknownAndNeverZero() {
        val readings = ArrayDeque(
            listOf(
                ProcessResourceReading(null, 300, null, 1024, null),
                ProcessResourceReading(90, null, null, 2048, null),
            ),
        )
        val resources = ProcessResources { readings.removeFirst() }
        resources.sample(hour)

        assertEquals(
            "[app resources] running_h=1 threads=90 (first ?, highest 90) open_files=? (first 300, highest 300) " +
                "memory_mb=? (first ?, highest ?) java_heap_mb=2 (first 1, highest 2) native_heap_mb=? (first ?, highest ?)",
            resources.sample(hour),
        )
    }

    @Test
    fun aReadingTakenWhileTheAppIsStillStartingIsNotTheOneLaterReadingsAreComparedWith() {
        val readings = ArrayDeque(listOf(50L, 100L).map { ProcessResourceReading(it, it, it * 1024, it * 1024, it * 1024) })
        val resources = ProcessResources { readings.removeFirst() }
        resources.sample(ProcessResources.SETTLED_MS - 1)

        assertEquals("threads=100 (first 100, highest 100)", resources.sample(hour).substringAfter("running_h=1 ").substringBefore(" open_files"))
    }

    @Test
    fun threadsComeFromTheKernelsStatusFile() {
        assertEquals(107L, ProcessResources.threadsOf("Name:\tassistant\nState:\tS\nThreads:\t107\nSigQ:\t1/2\n"))
        assertNull(ProcessResources.threadsOf("Name:\tassistant\n"))
    }
}
