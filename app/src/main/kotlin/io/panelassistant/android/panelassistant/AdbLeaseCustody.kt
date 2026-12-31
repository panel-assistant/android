package io.panelassistant.android.panelassistant

import io.panelassistant.android.isValidPanelBootIdentity
import io.panelassistant.android.kernelBootIdentity
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** An acknowledged ARM's nonce, kept with the installation and scoped to the current boot. */
internal class AdbLeaseCustody(noBackupFilesDir: File, private val bootIdentity: () -> String? = ::kernelBootIdentity) {
    private val directory = noBackupFilesDir.toPath()
    private val file = directory.resolve("network-adb-lease-custody.v1")

    fun read(): String? = runCatching {
        val boot = bootIdentity()?.takeIf(::isValidPanelBootIdentity) ?: return null
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != boot.length + 65L) return null
        val record = Files.readAllBytes(file).toString(Charsets.US_ASCII)
        record.removePrefix("$boot ").takeIf(NONCE::matches)
    }.getOrNull()

    fun remember(nonce: String) {
        val boot = bootIdentity()?.takeIf(::isValidPanelBootIdentity) ?: return
        if (!NONCE.matches(nonce)) return
        runCatching {
            val temporary = Files.createTempFile(directory, ".adb-lease-", ".tmp")
            try {
                FileOutputStream(temporary.toFile()).use {
                    it.write("$boot $nonce".toByteArray(Charsets.US_ASCII))
                    it.fd.sync()
                }
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                syncDirectory()
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    fun clear() {
        runCatching { if (Files.deleteIfExists(file)) syncDirectory() }
    }

    private fun syncDirectory() {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    }

    private companion object {
        val NONCE = Regex("[0-9a-f]{64}")
    }
}
