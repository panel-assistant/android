package io.panelassistant.android.util

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * The steps a power cut or a full disk can interrupt when the app saves a small file. A file that the next start must
 * find is written through these, so a test can stop between any two of them (`testsupport/PowerCut.kt`).
 */
internal interface DurableFiles {
    fun createDirectory(directory: File): Boolean
    fun writeAndSync(file: File, bytes: ByteArray)
    fun copyAndSync(source: File, target: File)
    fun atomicRename(source: File, target: File): Boolean
    fun delete(file: File): Boolean
    fun syncDirectory(directory: File)
}

internal object DeviceFiles : DurableFiles {
    override fun createDirectory(directory: File): Boolean = directory.isDirectory || directory.mkdir()

    override fun writeAndSync(file: File, bytes: ByteArray) = synced(file) { it.write(bytes) }

    override fun copyAndSync(source: File, target: File) = source.inputStream().use { input ->
        synced(target) { input.copyTo(it) }
    }

    private fun synced(file: File, write: (FileOutputStream) -> Unit) = FileOutputStream(file).use { output ->
        write(output)
        output.fd.sync()
    }

    override fun atomicRename(source: File, target: File): Boolean = source.renameTo(target)

    override fun delete(file: File): Boolean = file.delete()

    override fun syncDirectory(directory: File) {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { channel ->
            channel.force(true)
        }
    }
}

/** Creates each missing directory down to [directory], syncing its parent after each one so the new entry
 *  survives an interruption. */
internal fun createDirectoriesDurably(directory: File, files: DurableFiles): Boolean {
    if (directory.isDirectory) return true
    val missing = generateSequence(directory) { it.parentFile }
        .takeWhile { !it.exists() }
        .toList()
    missing.asReversed().forEach { candidate ->
        val parent = candidate.parentFile ?: return false
        if (!files.createDirectory(candidate)) return false
        files.syncDirectory(parent)
    }
    return directory.isDirectory
}

/**
 * Replaces [target]: whenever the power fails, the next start finds the old bytes or all of [bytes], and once this
 * returns it finds [bytes]. Throws when a step is refused; the old bytes are then still there, unless only the last
 * sync failed. One caller at a time for one [target].
 */
internal fun DurableFiles.replace(target: File, bytes: ByteArray) {
    val parent = target.parentFile ?: throw IOException("${target.name} has no directory")
    val staged = File(parent, ".${target.name}.tmp")
    if (!createDirectoriesDurably(parent, this)) throw IOException("could not create ${parent.name}")
    try {
        writeAndSync(staged, bytes)
        if (!atomicRename(staged, target)) throw IOException("could not replace ${target.name}")
        syncDirectory(parent)
    } finally {
        if (staged.exists()) delete(staged)
    }
}
