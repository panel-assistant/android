package io.panelassistant.android.testsupport

import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import java.io.File
import java.io.IOException

/**
 * Runs a writer of saved files and shows what the next start can find when the power is cut after any of its steps, or
 * when the storage refuses one of them.
 *
 * [prepare] lays out what is on disk beforehand and [write] is the writer under test. Every step must go through the
 * [DurableFiles] it is given: a write behind its back fails the test, because it could not be interrupted here.
 *
 * What a power cut leaves: bytes that were synced, and names whose directory was synced. Anything later may or may not
 * have arrived. Names arrive in the order they changed, as the ext4 journal replays them; the bytes of an unsynced file
 * may be missing, cut short, all zeros or whole, whether or not its name arrived. That is how a rename without a sync
 * leaves an empty file under the right name. Not covered: f2fs may lose an earlier rename or delete elsewhere while it
 * keeps a file synced later, so no writer may rely on the order of changes to two files without syncing the first.
 */
internal class PowerCut<T>(
    private val prepare: (File) -> Unit = {},
    private val write: (root: File, files: DurableFiles) -> T,
) {
    /** [nextStart] gets each directory a start could find; [Interruption.returned] is null until the writer returned. */
    fun afterEveryStep(nextStart: (Interruption<T>) -> Unit) {
        val run = run(refusal = null)
        for (done in 0..run.steps.size) {
            val returned = run.result.takeIf { done == run.steps.size }
            check(run, done, returned, nextStart)
        }
    }

    /**
     * Refuses each step in turn, once alone and once with the storage full from there on, and gives [nextStart] what
     * the process sees straight afterwards and what a power cut then leaves.
     */
    fun whenEveryStepIsRefused(nextStart: (Interruption<T>) -> Unit) {
        val refusable = run(refusal = null).refusable
        for (step in 0 until refusable) for (staysFull in listOf(false, true)) {
            val run = run(Refusal(step, staysFull))
            check(run, run.steps.size, run.result, nextStart)
        }
    }

    /** What the writer did to storage, for a writer that must stay quiet. */
    fun steps(): List<String> = run(refusal = null).steps.map(Any::toString)

    private class Run<T>(val before: Tree, val steps: List<Step>, val refusable: Int, val result: Result<T>, val refusal: Refusal?)

    private fun run(refusal: Refusal?): Run<T> {
        val root = scratchDirectory("power-cut").toFile()
        try {
            prepare(root)
            val before = Tree.read(root)
            val files = InterruptedFiles(root, refusal)
            val result = runCatching { write(root, files) }
            if (refusal == null) result.getOrThrow()
            val expected = Disk(before).also { files.steps.forEach(it::apply) }.now()
            val actual = Tree.read(root)
            if (expected != actual) throw AssertionError("a file changed outside DurableFiles: expected $expected, found $actual")
            return Run(before, files.steps, files.refusable, result, refusal)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun check(run: Run<T>, done: Int, returned: Result<T>?, nextStart: (Interruption<T>) -> Unit) {
        val disk = Disk(run.before).also { run.steps.take(done).forEach(it::apply) }
        for (tree in disk.afterPowerCut()) {
            val root = scratchDirectory("next-start").toFile()
            try {
                tree.writeTo(root)
                nextStart(Interruption(root, returned))
            } catch (failure: Throwable) {
                val steps = run.steps.take(done).joinToString("\n  ", "  ").ifBlank { "  (none)" }
                throw AssertionError("${run.refusal ?: "power cut"} after steps:\n$steps\nnext start found $tree", failure)
            } finally {
                root.deleteRecursively()
            }
        }
    }
}

/** What the next start finds in [root]. [returned] is what the writer had reported by then, or null if it had not. */
internal class Interruption<T>(val root: File, val returned: Result<T>?)

private data class Refusal(val step: Int, val staysFull: Boolean) {
    override fun toString() = "step ${step + 1} refused" + if (staysFull) " and the storage stays full" else ""
}

private sealed interface Step {
    data class CreateDirectory(val path: String) : Step
    data class Write(val path: String, val bytes: List<Byte>) : Step { override fun toString() = "Write($path, ${bytes.size} bytes)" }
    data class Sync(val path: String) : Step
    data class Rename(val from: String, val to: String) : Step
    data class Delete(val path: String) : Step
    data class SyncDirectory(val path: String) : Step
}

/** Does each step for real, without the slow device syncs, and keeps the list. */
private class InterruptedFiles(private val root: File, private val refusal: Refusal?) : DurableFiles {
    val steps = mutableListOf<Step>()

    /** How many times a step could have been refused. */
    var refusable = 0
        private set

    private fun path(file: File) = file.relativeTo(root).path

    /** A full disk still renames and deletes; a single refusal can hit any step. */
    private fun refused(needsSpace: Boolean): Boolean {
        val step = refusable++
        return refusal != null && (step == refusal.step || (refusal.staysFull && step > refusal.step && needsSpace))
    }

    override fun createDirectory(directory: File): Boolean {
        if (refused(needsSpace = true)) return false
        val existed = directory.isDirectory
        return DeviceFiles.createDirectory(directory).also { if (it && !existed) steps += Step.CreateDirectory(path(directory)) }
    }

    override fun writeAndSync(file: File, bytes: ByteArray) {
        val refuseWrite = refused(needsSpace = true)
        val written = if (refuseWrite) bytes.copyOf(bytes.size / 2) else bytes
        file.writeBytes(written)
        steps += Step.Write(path(file), written.toList())
        if (refuseWrite || refused(needsSpace = true)) throw IOException("No space left on device")
        steps += Step.Sync(path(file))
    }

    override fun copyAndSync(source: File, target: File) = writeAndSync(target, source.readBytes())

    override fun atomicRename(source: File, target: File): Boolean {
        if (refused(needsSpace = false)) return false
        return DeviceFiles.atomicRename(source, target).also { if (it) steps += Step.Rename(path(source), path(target)) }
    }

    override fun delete(file: File): Boolean {
        if (refused(needsSpace = false)) return false
        return DeviceFiles.delete(file).also { if (it) steps += Step.Delete(path(file)) }
    }

    override fun syncDirectory(directory: File) {
        if (refused(needsSpace = false)) throw IOException("Input/output error")
        steps += Step.SyncDirectory(path(directory))
    }
}

/** The files under a directory by relative path; null is a directory. */
private data class Tree(val entries: Map<String, List<Byte>?>) {
    override fun toString() = entries.toSortedMap().entries.joinToString(prefix = "[", postfix = "]") { (path, bytes) ->
        if (bytes == null) "$path/" else "$path (${bytes.size} bytes)"
    }

    fun writeTo(root: File) = entries.toSortedMap().forEach { (path, bytes) ->
        val file = File(root, path)
        if (bytes == null) file.mkdirs() else file.writeBytes(bytes.toByteArray())
    }

    companion object {
        fun read(root: File) = Tree(
            root.walkTopDown().filter { it != root }
                .associate { it.relativeTo(root).path to if (it.isDirectory) null else it.readBytes().toList() },
        )
    }
}

/** Storage as the running app sees it, and as a power cut may leave it. Everything in [before] is safely stored. */
private class Disk(before: Tree) {
    /** Every version of a file that may be found while its bytes are not synced; the last one is what the app wrote. */
    private val versions = mutableListOf<List<List<Byte>>>()

    /** The names after each change, each pointing into [versions]; null is a directory. */
    private val names = mutableListOf(before.entries.mapValues { (_, bytes) -> bytes?.let { file(listOf(it)) } })
    private val lastChangeIn = mutableMapOf<String, Int>()
    private var stored = 0

    private fun file(content: List<List<Byte>>): Int = versions.size.also { versions += content }

    fun apply(step: Step) {
        val now = names.last()
        when (step) {
            is Step.CreateDirectory -> change(now + (step.path to null), step.path)
            is Step.Write -> {
                val existing = now[step.path]
                val torn = listOf(emptyList(), step.bytes.take(step.bytes.size / 2), step.bytes.map { 0.toByte() }, step.bytes)
                if (existing != null) versions[existing] = versions[existing] + torn
                else change(now + (step.path to file(torn)), step.path)
            }
            is Step.Sync -> now.getValue(step.path)!!.let { versions[it] = listOf(versions[it].last()) }
            is Step.Rename -> change(
                now.filterKeys { !it.isAtOrUnder(step.to) }
                    .mapKeys { (path, _) -> if (path.isAtOrUnder(step.from)) step.to + path.removePrefix(step.from) else path },
                step.from, step.to,
            )
            is Step.Delete -> change(now - step.path, step.path)
            is Step.SyncDirectory -> stored = maxOf(stored, lastChangeIn[step.path] ?: 0)
        }
    }

    private fun change(next: Map<String, Int?>, vararg paths: String) {
        names += next
        paths.forEach { lastChangeIn[it.substringBeforeLast('/', "")] = names.lastIndex }
    }

    private fun String.isAtOrUnder(directory: String) = this == directory || startsWith("$directory/")

    fun now() = Tree(names.last().mapValues { (_, file) -> file?.let { versions[it].last() } })

    fun afterPowerCut(): Set<Tree> = names.drop(stored).flatMapTo(mutableSetOf()) { found ->
        found.entries.fold(listOf(Tree(emptyMap()))) { trees, (path, file) ->
            val contents = if (file == null) listOf(null) else versions[file].distinct()
            trees.flatMap { tree -> contents.map { Tree(tree.entries + (path to it)) } }
        }
    }
}
