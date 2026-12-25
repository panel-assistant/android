package io.panelassistant.android.util

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.persistence.canonicalGuardDbSettingsAuthority
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The settings record that database maintenance hands to the helper, on a real Android filesystem. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class GuardDbSettingsAuthorityInstrumentedTest {
    // Not cacheDir: Android gives files made there a separate cache group, which the store refuses.
    private val root = File(
        ApplicationProvider.getApplicationContext<Context>().filesDir,
        "settings-authority-${System.nanoTime()}",
    )
    private val canonical = canonicalGuardDbSettingsAuthority()

    @After
    fun removeRecords() {
        root.deleteRecursively()
    }

    @Test
    fun canonicalAuthorityPublicationRequiresADurableVerifiedReplacement() {
        val stale = canonical.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        val replaced = recordIn("replaced").apply {
            writeBytes(stale)
            Os.chmod(path, OWNER_READ_WRITE)
        }
        replaced.inputStream().use { openedBefore ->
            val published = GuardDbSettingsAuthorityStore(replaced.parentFile!!).materializeExact()
            assertEquals("a stale record is replaced by the canonical one", canonicalReceipt(replaced), published)
            assertArrayEquals("the published record holds the canonical bytes", canonical, replaced.readBytes())
            assertArrayEquals(
                "a reader that already had the old record open still sees all of it", stale, openedBefore.readBytes(),
            )
        }

        val unflushed = recordIn("unflushed")
        var visibleAtSync = false
        val unflushedStore = GuardDbSettingsAuthorityStore(unflushed.parentFile!!, syncDirectory = {
            visibleAtSync = unflushed.readBytes().contentEquals(canonical)
            false
        })
        assertNull("a record whose replacement was not flushed is refused", unflushedStore.materializeExact())
        assertTrue("only the flush failed; the new record was already in place", visibleAtSync)

        val corrupted = recordIn("corrupted")
        val corruptedStore = GuardDbSettingsAuthorityStore(corrupted.parentFile!!, syncDirectory = {
            RandomAccessFile(corrupted, "rw").use { it.write(stale) }
            true
        })
        assertNull("a record that reads back differently is refused", corruptedStore.materializeExact())
        assertArrayEquals("only the content differed at readback", stale, corrupted.readBytes())
    }

    @Test
    fun loadAcceptsOnlyTheExpectedPrivateSingleLinkRegularFile() {
        val record = recordIn("metadata")
        val directory = record.parentFile!!
        val store = GuardDbSettingsAuthorityStore(directory)
        store.materializeExact()
        val receipt = canonicalReceipt(record)
        assertEquals("a private regular file with one name is accepted", receipt, store.load())

        listOf("400", "640", "700").forEach { mode ->
            Os.chmod(record.path, mode.toInt(8))
            assertArrayEquals("mode $mode leaves the same readable bytes", canonical, record.readBytes())
            assertNull("mode $mode is refused", store.load())
        }
        Os.chmod(record.path, OWNER_READ_WRITE)
        assertEquals("the same file is accepted again at mode 600", receipt, store.load())

        val link = recordIn("linked")
        Os.symlink(record.path, link.path)
        assertArrayEquals("the symbolic link reads the same bytes", canonical, link.readBytes())
        assertNull("a symbolic link is refused", GuardDbSettingsAuthorityStore(link.parentFile!!).load())

        // An app can neither give its file away nor hard link it, so these vary one field of the real metadata.
        fun loadSeeing(change: (StructStat) -> StructStat) =
            GuardDbSettingsAuthorityStore(directory, readMetadata = { change(Os.lstat(it)) }).load()
        assertEquals("the real metadata, copied, is accepted", receipt, loadSeeing { it.with() })
        assertNull("another owner is refused", loadSeeing { it.with(uid = it.st_uid + 1) })
        assertNull("another group is refused", loadSeeing { it.with(gid = it.st_gid + 1) })
        assertNull("a second hard link is refused", loadSeeing { it.with(links = 2) })
        assertNull(
            "a private file that is not a regular file is refused",
            loadSeeing { it.with(mode = OsConstants.S_IFIFO or OWNER_READ_WRITE) },
        )
    }

    private fun StructStat.with(
        mode: Int = st_mode, links: Long = st_nlink, uid: Int = st_uid, gid: Int = st_gid,
    ) = StructStat(
        st_dev, st_ino, mode, links, uid, gid, st_rdev, st_size, st_atime, st_mtime, st_ctime, st_blksize, st_blocks,
    )

    private fun recordIn(directory: String) =
        File(File(root, directory).apply { check(mkdirs()) }, "guard-db-settings-authority-v2")

    private fun canonicalReceipt(record: File) = GuardDbSettingsAuthority(
        version = 2,
        file = record,
        bytes = canonical.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) },
    )

    private companion object {
        const val OWNER_READ_WRITE = 0x180 // 0600
    }
}
