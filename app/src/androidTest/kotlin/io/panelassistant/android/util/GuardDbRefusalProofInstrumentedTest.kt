package io.panelassistant.android.util

import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.dashboard.HistoricalCatalogFixture
import io.panelassistant.android.persistence.CleanDatabaseProof
import java.io.File
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The evidence a person approves before a refused update is acted on must describe the real database folder. */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class GuardDbRefusalProofInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = HistoricalCatalogFixture.isolatedContext(instrumentation.targetContext, "refusal-proof")
    private val root = context.filesDir.parentFile!!
    private val databases by lazy { context.getDatabasePath("ha-paneld.db").parentFile!! }
    private val staging = GuardDbAppStaging(context.filesDir, ::inspection)
    private lateinit var prepared: GuardDbPreparedArm
    private lateinit var databaseBytes: ByteArray

    @Before fun prepareRefusal() {
        root.deleteRecursively()
        write(File(context.filesDir, "guard-db-candidate-a.apk"), "candidate a")
        write(File(context.filesDir, "guard-db-candidate-b.apk"), "candidate b")
        prepared = GuardDbPreparedArm.create(
            GuardDbArmManifest(
                session = "1".repeat(64),
                bootNonce = "2".repeat(64),
                a = checkNotNull(staging.load(GuardDbMaintenanceProtocol.Role.A)),
                b = checkNotNull(staging.load(GuardDbMaintenanceProtocol.Role.B)),
                overallBudgetMs = GuardDbMaintenanceProtocol.MIN_OVERALL_BUDGET_MS,
                settingsAuthority = checkNotNull(guardDbSettingsAuthorityStore(context).materializeExact()),
                securityAuthorityEpoch = 1L,
            ),
            CleanDatabaseProof(1L, "3".repeat(64), A_SCHEMA, 1L, "4".repeat(64), "5".repeat(64)),
        )
        val database = context.getDatabasePath("ha-paneld.db")
        SQLiteDatabase.openOrCreateDatabase(database, null).use { db ->
            // The platform's default mode varies by release and may leave a journal beside the database.
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { check(it.moveToFirst() && it.getString(0) == "delete") }
            db.execSQL("CREATE TABLE setting(name TEXT)")
            db.version = A_SCHEMA + 1
        }
        Os.chmod(database.path, "600".toInt(8))
        databaseBytes = database.readBytes()
        write(File(databases, "zulu.bin"), "last file", "640")
        write(File(databases, "alpha.bin"), "payload 1")
        check(databases.list()!!.toSet() == setOf("zulu.bin", "ha-paneld.db", "alpha.bin")) { databases.list()!!.toList() }
    }

    @After fun cleanUp() {
        root.deleteRecursively()
    }

    @Test fun refusalProofFingerprintsTheWholeDatabaseDirectory() {
        assertEquals("every file, in name order", expected(), fingerprint())

        File(databases, "alpha.bin").writeText("payload 2")
        assertEquals("changed contents of the same length", expected(alpha = "payload 2"), fingerprint())

        Os.chmod(File(databases, "zulu.bin").path, "600".toInt(8))
        assertEquals("changed mode", expected(alpha = "payload 2", zuluMode = "600"), fingerprint())

        // A link to a readable file: its target would hash, so only its own type rules it out.
        Os.symlink(File(databases, "alpha.bin").path, File(databases, "link.bin").path)
        assertNull("an entry that is not a regular file", fingerprint())
    }

    @Test fun refusalProofFingerprintsTheLinkCount() {
        val alpha = File(databases, "alpha.bin")
        // Android refuses hard links to every app, so the emulator's root shell makes this one.
        UiDevice.getInstance(instrumentation).executeShellCommand("su 0 ln ${alpha.path} ${File(root, "outside.bin").path}")
        assumeTrue("this image has no root shell to make a hard link", Os.lstat(alpha.path).st_nlink == 2L)

        assertEquals("a second link outside the folder", expected(alphaLinks = 2), fingerprint())
    }

    private fun fingerprint(): String? = proveExactARefusalUnderB(
        context,
        prepared,
        staging,
        inspectStaged = ::inspection,
        readInstalled = { prepared.bSha256 to prepared.bVersionCode },
    )?.databaseInventorySha256

    /** The fingerprint of the fixture as arranged, except for the named differences. */
    private fun expected(alpha: String = "payload 1", alphaLinks: Int = 1, zuluMode: String = "640"): String {
        val id = Process.myUid()
        fun facts(mode: String, links: Int, content: ByteArray) =
            "${mode.toInt(8)}:$id:$id:$links:${content.size}:${sha256(content)}\n"
        return sha256(
            (
                "9:alpha.bin:" + facts("600", alphaLinks, alpha.toByteArray()) +
                    "12:ha-paneld.db:" + facts("600", 1, databaseBytes) +
                    "8:zulu.bin:" + facts(zuluMode, 1, "last file".toByteArray())
                ).toByteArray(),
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun write(file: File, content: String, mode: String = "600") {
        file.writeText(content)
        Os.chmod(file.path, mode.toInt(8))
    }

    /** What Android's package reader would report for a staged candidate; B is one version and one schema newer. */
    private fun inspection(file: File): GuardDbCandidateInspection {
        val newer = if (file.name == "guard-db-candidate-b.apk") 1 else 0
        val authority = checkNotNull(guardDbSettingsAuthorityStore(context).materializeExact())
        return GuardDbCandidateInspection(
            bytes = file.length(),
            sha256 = sha256(file.readBytes()),
            versionCode = 568L + newer,
            signerSha256 = AppInstaller.HA_PANELD.certSha256,
            contractMinimum = 11,
            contractMaximum = A_SCHEMA + newer,
            expectedSchema = A_SCHEMA + newer,
            settingsAuthorityVersion = authority.version,
            settingsAuthorityBytes = authority.bytes,
            settingsAuthoritySha256 = authority.sha256,
        )
    }

    private companion object {
        const val A_SCHEMA = 14
    }
}
