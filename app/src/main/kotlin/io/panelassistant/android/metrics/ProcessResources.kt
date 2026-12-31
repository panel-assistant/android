package io.panelassistant.android.metrics

import java.io.File

/** What this process holds at one moment. A reading the device refuses is null, never zero. */
internal data class ProcessResourceReading(
    val threads: Long?,
    val openFiles: Long?,
    val memoryKb: Long?,
    val javaHeapKb: Long?,
    val nativeHeapKb: Long?,
)

/**
 * The app's own threads, open files and memory since this process started, so a leak that needs weeks
 * to matter shows as a slope in the panel's logs. It keeps the first settled, the highest and the latest
 * reading only: the hourly log line is the history.
 */
internal class ProcessResources(private val read: () -> ProcessResourceReading) {
    private var first: ProcessResourceReading? = null
    private var peak: ProcessResourceReading? = null
    private var latest: ProcessResourceReading? = null

    /** Takes one reading and returns the line that reports it. */
    @Synchronized
    fun sample(processAgeMs: Long): String {
        val now = read()
        if (processAgeMs >= SETTLED_MS) first = first ?: now
        peak = peak?.highest(now) ?: now
        latest = now
        return line(processAgeMs)
    }

    /** Each value is `latest (first settled reading, highest reading)`. */
    private fun line(processAgeMs: Long): String {
        fun field(name: String, unitKb: Long = 1, value: (ProcessResourceReading) -> Long?): String {
            fun shown(reading: ProcessResourceReading?) = reading?.let(value)?.let { (it / unitKb).toString() } ?: "?"
            return "$name=${shown(latest)} (first ${shown(first)}, highest ${shown(peak)})"
        }
        return listOf(
            "[app resources] running_h=${processAgeMs / 3_600_000}",
            field("threads") { it.threads },
            field("open_files") { it.openFiles },
            field("memory_mb", 1024) { it.memoryKb },
            field("java_heap_mb", 1024) { it.javaHeapKb },
            field("native_heap_mb", 1024) { it.nativeHeapKb },
        ).joinToString(" ")
    }

    private fun ProcessResourceReading.highest(other: ProcessResourceReading) = ProcessResourceReading(
        threads = listOfNotNull(threads, other.threads).maxOrNull(),
        openFiles = listOfNotNull(openFiles, other.openFiles).maxOrNull(),
        memoryKb = listOfNotNull(memoryKb, other.memoryKb).maxOrNull(),
        javaHeapKb = listOfNotNull(javaHeapKb, other.javaHeapKb).maxOrNull(),
        nativeHeapKb = listOfNotNull(nativeHeapKb, other.nativeHeapKb).maxOrNull(),
    )

    companion object {
        /** Late enough that the first reading, which later ones are compared with, includes the dashboard. */
        const val SETTLED_MS = 600_000L

        /** One per process, so a service that restarts inside it does not hide what the last one kept. */
        val shared = ProcessResources(::readThisProcess)

        fun processAgeMs(): Long =
            android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()

        internal fun threadsOf(status: String): Long? =
            status.lineSequence().firstOrNull { it.startsWith("Threads:") }?.substringAfter(':')?.trim()?.toLongOrNull()

        private fun readThisProcess(): ProcessResourceReading {
            val runtime = Runtime.getRuntime()
            return ProcessResourceReading(
                threads = runCatching { threadsOf(File("/proc/self/status").readText()) }.getOrNull(),
                openFiles = runCatching { File("/proc/self/fd").list()?.size?.toLong() }.getOrNull(),
                memoryKb = runCatching { android.os.Debug.getPss() }.getOrNull()?.takeIf { it > 0 },
                javaHeapKb = (runtime.totalMemory() - runtime.freeMemory()) / 1024,
                nativeHeapKb = runCatching { android.os.Debug.getNativeHeapAllocatedSize() / 1024 }.getOrNull()?.takeIf { it > 0 },
            )
        }
    }
}
