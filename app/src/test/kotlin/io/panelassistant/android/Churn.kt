package io.panelassistant.android

import java.io.File
import org.junit.Assert.fail

/**
 * Runs an owner through many cycles and fails when something it holds keeps climbing.
 *
 * The check compares levels, never elapsed time: after a warm-up it samples each gauge at even
 * points and compares the median of the first quarter with the median of the last. A pool that fills
 * once is flat; one thread, file or row kept per cycle is not.
 *
 * `-PchurnFactor=50` multiplies the cycles for a long run and also turns on the heap check, which
 * is too noisy at the ordinary count.
 */
internal object Churn {
    private const val SAMPLES = 20
    private const val HEAP_ALLOWANCE = 4L * 1024 * 1024
    /** Pools the whole test process shares: they shrink and grow with other tests, not with this owner. */
    private val SHARED_POOLS = listOf("DefaultDispatcher-worker", "kotlinx.coroutines.DefaultExecutor", "process reaper")
    val factor: Int = System.getProperty("hapaneld.churnFactor")?.toInt() ?: 1

    /** Something counted: [allowance] is how far the level may drift for reasons other than the churn. */
    class Gauge(val name: String, val allowance: Long = 0, val read: () -> Long)

    fun threads(allowance: Long = 4) = Gauge("threads", allowance) {
        lowest { Thread.getAllStackTraces().keys.count { thread -> SHARED_POOLS.none(thread.name::startsWith) }.toLong() }
    }

    fun openFiles(allowance: Long = 8) =
        Gauge("open files", allowance) { lowest {
            checkNotNull(File("/proc/self/fd").list()) { "this machine cannot count open files" }.size.toLong()
        } }

    /** [cycle] receives its index. Gauges are read only between cycles. */
    fun assertFlat(cycles: Int, vararg gauges: Gauge, cycle: (Int) -> Unit) {
        val total = cycles * factor
        val warmUp = total / 5
        repeat(warmUp, cycle)
        val step = ((total - warmUp) / SAMPLES).coerceAtLeast(1)
        val heap = Gauge("heap bytes", HEAP_ALLOWANCE) { usedHeap() }
        val watched = if (factor > 1) gauges.toList() + heap else gauges.toList()
        val series = watched.map { mutableListOf<Long>() }
        var index = warmUp
        repeat(SAMPLES) {
            repeat(step) { cycle(index++) }
            watched.forEachIndexed { i, gauge -> series[i] += gauge.read() }
        }
        val climbing = watched.mapIndexedNotNull { i, gauge ->
            val climb = median(series[i].takeLast(SAMPLES / 4)) - median(series[i].take(SAMPLES / 4))
            println("churn ${gauge.name}: climb=$climb over ${step * SAMPLES} cycles ${series[i]}")
            if (climb > gauge.allowance) "${gauge.name} climbed by $climb over ${step * SAMPLES} cycles: ${series[i]}" else null
        }
        if (climbing.isNotEmpty()) {
            val alive = Thread.getAllStackTraces().keys.groupingBy { it.name.replace(Regex("\\d+"), "#") }.eachCount()
            fail((climbing + "threads now: $alive").joinToString("\n"))
        }
    }

    private fun median(values: List<Long>) = values.sorted()[values.size / 2]

    /** A thread or socket that is already ending may take a moment to go, so the lowest of a few reads counts. */
    private fun lowest(read: () -> Long): Long = (1..10).minOf { if (it > 1) Thread.sleep(5); read() }

    private fun usedHeap(): Long {
        repeat(3) { System.gc(); Thread.sleep(20) }
        return Runtime.getRuntime().run { totalMemory() - freeMemory() }
    }
}
