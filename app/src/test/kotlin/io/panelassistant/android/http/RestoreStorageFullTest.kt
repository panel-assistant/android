package io.panelassistant.android.http

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.panelassistant.android.backup.CompanionRestore
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.backup.WakeWordBackup
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.util.DISK_FULL_ERRNO
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.OTHER_ERRNO
import io.panelassistant.android.util.failedWrite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import sun.misc.Unsafe

/** A restore on a panel that is short of storage: what admits it, and what it answers when the disk fills part-way. */
class RestoreStorageFullTest {
    @Test fun aFullDiskAtAnyStepBeforeTheRestoreAppliesIsAnsweredAsStorage() {
        val plain = archive()
        val answers = listOf(
            Triple("receiving", plain, Regex("panel-restore-.*\\.upload")),
            Triple("decrypting", PanelBackup.seal(plain, PASSPHRASE), Regex("panel-restore-.*\\.plain")),
            Triple("entity state", archive(ENTITY_STATE, ENTITY_FILTER_BACKUP_ENTRY, ENTITY_OVERRIDES_BACKUP_ENTRY), Regex("entity-filter-restore-.*")),
            Triple("panel state", archive(""""state":{"entry":"$STATE_BACKUP_ENTRY","size":$ENTRY_SIZE,"rows":1}""", STATE_BACKUP_ENTRY), Regex("app-state-restore-.*")),
            Triple("profiles", archive(""""profiles":{"entry":"$PROFILE_BACKUP_ENTRY","size":$ENTRY_SIZE}""", PROFILE_BACKUP_ENTRY), Regex("profile-restore-.*")),
            Triple("Companion files", archive(companion(""""entry":"companion/0","size":$ENTRY_SIZE"""), "companion/0"), Regex("companion-restore-.*")),
            Triple("legacy Companion files", manifest(companion(""""b64":"cGF5bG9hZA=="""")).toByteArray(), Regex("companion-restore-.*")),
            Triple("wake words", archive(""""wake_words":${WakeWordBackup.manifestFragment(ENTRY_SIZE, 1)}""", WakeWordBackup.ENTRY), Regex("wake-word-restore-.*")),
        ).associate { (step, bundle, stagedName) ->
            step to restore(bundle) { file ->
                if (stagedName.matches(file.name)) FailingOutput(DISK_FULL_ERRNO) else file.outputStream()
            }
        }
        val refused = HttpStatusCode.InsufficientStorage to """{"ok":false,"error":"insufficient-storage"}"""
        assertEquals(emptyMap<String, Any>(), answers.filterValues { it != refused })
    }

    @Test fun aWrongPassphraseADamagedBundleAndAnotherWriteErrorKeepTheirOwnAnswer() {
        val sealed = PanelBackup.seal(archive(), PASSPHRASE)
        val damaged = sealed.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val otherError: (File) -> OutputStream = { file ->
            if (file.name.endsWith(".plain")) FailingOutput(OTHER_ERRNO) else file.outputStream()
        }
        for ((name, answer) in listOf(
            "wrong passphrase" to restore(sealed, passphrase = "another"),
            "damaged" to restore(damaged),
            "cut short" to restore(sealed.copyOf(sealed.size - 1)),
            "write error" to restore(sealed, openStaging = otherError),
        )) {
            assertEquals("$name: ${answer.second}", HttpStatusCode.BadRequest, answer.first)
            assertEquals(name, "wrong passphrase or corrupt bundle", JSONObject(answer.second).getString("error"))
        }
    }

    @Test fun aSmallBackupIsAdmittedByItsDeclaredSizeWhenLittleIsFree() {
        val bundle = archive()
        val (status, body) = restore(bundle, freeBytes = 64L * 1024L * 1024L)
        assertEquals(body, HttpStatusCode.OK, status)
    }

    @Test fun aDeclaredSizeIsAdmittedOnlyWithRoomForItsCopiesAndTheLargestExtraction() {
        val bundle = archive()
        val needed = 3L * bundle.size + CompanionRestore.MAX_AGGREGATE_BYTES
        assertEquals(HttpStatusCode.OK, restore(bundle, freeBytes = needed).first)
        assertEquals(HttpStatusCode.InsufficientStorage, restore(bundle, freeBytes = needed - 1L).first)
    }

    @Test fun aFileOverTheFixedLimitIsTooLargeHoweverLittleIsFree() {
        val tooLarge = HttpStatusCode.PayloadTooLarge to """{"ok":false,"error":"bundle-too-large"}"""
        val file = ByteArray(65 * 1024 * 1024)
        for (free in listOf(0L, 132L * 1024L * 1024L, Long.MAX_VALUE)) assertEquals("$free free", tooLarge, restore(file, freeBytes = free))
    }

    @Test fun aBodyWithoutADeclaredSizeKeepsTheFixedReserve() {
        assertEquals(HttpStatusCode.InsufficientStorage, restore(archive(), freeBytes = 64L * 1024L * 1024L, declared = false).first)
        assertEquals(HttpStatusCode.OK, restore(archive(), freeBytes = 80L * 1024L * 1024L, declared = false).first)
    }

    /** Post [bundle] as a preview, which stages everything an apply does, and prove the panel is as it was. */
    private fun restore(
        bundle: ByteArray,
        passphrase: String = PASSPHRASE,
        freeBytes: Long = Long.MAX_VALUE,
        declared: Boolean = true,
        openStaging: (File) -> OutputStream = { it.outputStream() },
    ): Pair<HttpStatusCode, String> = PaneldServerHttpFixture().use { fixture ->
        fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Before")
        val cache = object : File(fixture.directory.path) { override fun getUsableSpace() = freeBytes }
        val before = cache.list().orEmpty().toSortedSet()
        val scope = CoroutineScope(SupervisorJob())
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            get(null) as Unsafe
        }
        val route = RestoreRoutes(
            cacheDir = cache,
            config = fixture.config,
            reader = BackupArchiveReader(cache, openStaging) { setOf(COMPANION) },
            profileAdmin = null,
            ensureCompanionHelper = { error("a refused restore must not prepare the helper") },
            capabilities = { Capabilities() },
            scope = scope,
            // No collaborators, so a restore that reached its apply step would fail loudly.
            executor = unsafe.allocateInstance(RestoreExecutor::class.java) as RestoreExecutor,
            wakeWords = null,
        )
        lateinit var answer: Pair<HttpStatusCode, String>
        try {
            testApplication {
                application { routing { post("/api/v1/restore") { route.handle(call.op()) } } }
                val response = client.post("/api/v1/restore?dry_run=1") {
                    header("X-Backup-Passphrase", passphrase)
                    setBody(if (declared) bundle else object : OutgoingContent.WriteChannelContent() {
                        override suspend fun writeTo(channel: ByteWriteChannel) { channel.writeFully(bundle) }
                    })
                }
                answer = response.status to response.bodyAsText()
            }
        } finally {
            scope.cancel()
        }
        assertEquals("nothing was applied", "Before", fixture.config.friendlyName)
        assertEquals("every temporary file was removed", before, cache.list().orEmpty().toSortedSet())
        assertFalse("the operation lane was released", InstallProgress.running)
        answer
    }

    /** What a write Android refuses looks like: an [IOException] caused by the errno. */
    private class FailingOutput(private val errno: Int) : OutputStream() {
        override fun write(byte: Int): Unit = throw failedWrite(errno)
    }

    private companion object {
        const val PASSPHRASE = "pass phrase"
        const val COMPANION = "io.homeassistant.companion.android.minimal"
        const val ENTRY = "payload"
        const val ENTRY_SIZE = ENTRY.length.toLong()
        const val ENTITY_STATE = """"entity_state":{"filter_ids_entry":"$ENTITY_FILTER_BACKUP_ENTRY","filter_ids_size":$ENTRY_SIZE,""" +
            """"overrides_entry":"$ENTITY_OVERRIDES_BACKUP_ENTRY","overrides_size":$ENTRY_SIZE}"""

        fun companion(payload: String) =
            """"companion":{"pkg":"$COMPANION","files":[{"rel":"${CompanionRestore.DATABASE_FILE}",$payload}]}"""

        fun manifest(section: String) = """{"kind":"ha-paneld-backup","schema":${SettingsRegistry.SCHEMA},""" +
            """"config":{"friendly_name":"After"}${if (section.isEmpty()) "" else ",$section"}}"""

        fun archive(section: String = "", vararg entries: String): ByteArray = ByteArrayOutputStream().also { output ->
            PanelBackup.writeArchiveBytes(output, manifest(section), entries.map { it to ENTRY.toByteArray() })
        }.toByteArray()
    }
}
