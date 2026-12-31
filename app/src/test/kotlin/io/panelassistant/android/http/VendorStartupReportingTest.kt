package io.panelassistant.android.http

import io.panelassistant.android.panelassistant.LocalAdbAsset
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.test.mock.MockPackageManager
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.ServiceVendorSoftware
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.persistence.AtomicFactoryCache
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateNamespacePersistence
import io.panelassistant.android.platform.AndroidVendorSoftwareStore
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareLedger
import io.panelassistant.android.platform.VendorSoftwareMonitor
import io.panelassistant.android.platform.VendorSoftwareState
import io.panelassistant.android.platform.VendorTransition
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.testsupport.packagedCatalogues
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

@OptIn(ExperimentalCoroutinesApi::class)
class VendorStartupReportingTest {
    @Test fun diagnosticsInventoryReportsOnlyRegularCacheFilesAndFailsSoft() {
        PaneldServerHttpFixture().use { fixture ->
            var cacheDirectory = { fixture.directory }
            VendorReportStore(fixture, cacheDirectory = { cacheDirectory() }).use { vendorStore ->
                withBuildFields(LIVE_FINGERPRINT, LIVE_DISPLAY) {
                    fun inventory(): String = DiagReader.dump(
                        vendorStore.context, fakeProfile(),
                        privilege = PrivilegedRouteObservation(false, false),
                        capabilityRows = emptyList(), english = catalogue.strings(AppLocale.ENGLISH),
                    ).lineSequence().single { it.startsWith("[adb recovery cache]") }

                    assertEquals(
                        "[adb recovery cache] state=absent retained_count=0 retained_bytes=0 staging_count=0 staging_bytes=0 " +
                            "managed_count=0 managed_bytes=0 outstanding_leases=0",
                        inventory(),
                    )
                    val asset = LocalAdbAsset({ fixture.directory }, { "managed".toByteArray() }) { file, mode ->
                        Files.setAttribute(file.toPath(), "unix:mode", mode)
                    }
                    repeat(2) { asset.prepareLeased() }
                    val recovery = File(fixture.directory, "adb-recovery")
                    val retained = File(recovery, "helper-${"a".repeat(64)}").apply { writeText("four") }
                    File(recovery, "helper-${"b".repeat(64)}").writeText("five!")
                    File(recovery, ".helper-publish.tmp").writeText("abc")
                    File(recovery, "helper-partial").writeText("unrelated")
                    File(recovery, ".helper-unrelated.tmp").writeText("unrelated")
                    File(recovery, "helper-${"c".repeat(64)}").mkdir()
                    Files.createSymbolicLink(File(recovery, "helper-${"d".repeat(64)}").toPath(), retained.toPath())
                    assertEquals(
                        "[adb recovery cache] state=present retained_count=2 retained_bytes=9 staging_count=1 staging_bytes=3 " +
                            "managed_count=1 managed_bytes=7 outstanding_leases=2",
                        inventory(),
                    )

                    val moved = File(fixture.directory, "replacement")
                    Files.move(recovery.toPath(), moved.toPath())
                    Files.createSymbolicLink(recovery.toPath(), moved.toPath())
                    try {
                        assertEquals("[adb recovery cache] state=unknown", inventory())
                    } finally {
                        Files.delete(recovery.toPath())
                    }

                    cacheDirectory = { throw SecurityException() }
                    assertEquals("[adb recovery cache] state=inaccessible", inventory())
                    cacheDirectory = { error("Unavailable") }
                    assertEquals("[adb recovery cache] state=unknown", inventory())
                }
            }
        }
    }

    @Test fun newUnlistedOwnerStaysPrivateBeforeObservationThroughFailedReadsAndRecovery() {
        val profile = object : DeviceProfile by fakeProfile(id = LIVE_OWNER) {
            override val vendorHomePackages = setOf("com.vendor.current.home")
        }
        val stored = VendorIdentity(
            "vendor/panel:11/$STORED_OWNER",
            VendorApp(STORED_OWNER, VendorApp.ROLE_DEVICE_OWNER, "2.0 $STORED_OWNER", 20L, 100L),
        )
        val previous = stored.copy(app = stored.app!!.copy(versionName = "1.0", versionCode = 10L))
        val recovered = VendorIdentity(LIVE_FINGERPRINT, VendorApp(
            LIVE_OWNER, VendorApp.ROLE_DEVICE_OWNER, "3.0", 30L, null,
        ))
        val record = VendorSoftwareLedger.encode(VendorSoftwareState(
            stored, 200L, listOf(VendorTransition(200L, previous, stored, mapOf("profile" to STORED_OWNER))),
        ))
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            withBuildFields(LIVE_FINGERPRINT, LIVE_DISPLAY) {
                VendorReportStore(fixture, record).use { vendorStore ->
                    val scheduler = TestCoroutineScheduler()
                    val scope = CoroutineScope(StandardTestDispatcher(scheduler))
                    val logs = mutableListOf<String>()
                    var observeReads = 0
                    var checks = 0
                    var readFails = true
                    val monitor = VendorSoftwareMonitor(
                        store = vendorStore.store,
                        read = {
                            observeReads++
                            if (readFails) VendorSoftwareMonitor.readIdentity(vendorStore.context, profile.vendorHomePackages)
                            else recovered
                        },
                        checks = { checks++; mapOf("home" to "ok") },
                        now = { 300L },
                        log = { logs += it },
                        vendorHomePackages = { profile.vendorHomePackages },
                    )
                    val service = ServiceVendorSoftware(vendorStore.context, scope, ServiceTeardownBoundary()) { monitor }
                    try {
                        testApplication {
                            application { fixture.mount(this) }

                            suspend fun capture() = client.report(fixture, vendorStore.context, profile)

                            val reports = linkedMapOf("before startup observation" to capture())
                            assertEquals(0, observeReads)

                            service.observe()
                            scheduler.runCurrent()
                            reports["after the failed startup read"] = capture()
                            assertEquals(1, observeReads)

                            scheduler.advanceUntilIdle()
                            reports["after the failed delayed retry"] = capture()
                            assertEquals(2, observeReads)
                            assertEquals(0, checks)
                            assertEquals(0, vendorStore.writes)
                            assertEquals(record, vendorStore.store.load())
                            assertTrue(logs.toString(), logs.isEmpty())

                            readFails = false
                            service.observe()
                            scheduler.advanceUntilIdle()
                            reports["after a successful later read"] = capture()

                            val disclosures = reports.flatMap { (phase, report) ->
                                listOf("LAN status" to report.status, "diagnostics" to report.diagnostics)
                                    .filter { (_, value) -> LIVE_OWNER in value || STORED_OWNER in value }
                                    .map { (caller, _) -> "$caller $phase" }
                            }
                            assertTrue("Vendor owner disclosed by $disclosures", disclosures.isEmpty())

                            for ((phase, report) in reports) {
                                val status = JSONObject(report.status)
                                val hardware = status.getJSONObject("panel_assistant_hardware")
                                assertFalse(phase, hardware.has("firmware"))
                                assertFalse(phase, hardware.has("build_fingerprint"))
                                assertEquals("?", status.getJSONObject("webview").getString("profile_id"))
                                assertTrue(phase, report.diagnostics.lineSequence().any { it == "Firmware=?" })
                                assertTrue(phase, report.diagnostics.contains("[profile] id=? revision=test-revisio"))
                                assertTrue(phase, report.diagnostics.contains("[build] fingerprint=?"))
                                report.authenticated.forEach { assertBuildAndProfile(it, LIVE_FINGERPRINT, LIVE_DISPLAY, LIVE_OWNER) }
                            }
                            for (status in reports.getValue("after the failed delayed retry").authenticated) {
                                val hardware = status.getJSONObject("panel_assistant_hardware")
                                val baseline = hardware.getJSONObject("vendor_software")
                                assertEquals(STORED_OWNER, baseline.getString("package"))
                                assertEquals("2.0 $STORED_OWNER", baseline.getString("version_name"))
                                val change = hardware.getJSONObject("vendor_change")
                                assertEquals(STORED_OWNER, change.getJSONObject("checks").getString("profile"))
                                assertEquals(STORED_OWNER, change.getJSONObject("from").getJSONObject("vendor").getString("package"))
                                assertEquals(stored.fingerprint, change.getJSONObject("to").getString("fingerprint"))
                            }

                            assertEquals(3, observeReads)
                            assertEquals(1, checks)
                            assertEquals(2, vendorStore.writes)
                            val current = checkNotNull(VendorSoftwareLedger.decode(vendorStore.store.load()))
                            assertEquals(recovered, current.baseline)
                            assertEquals(stored, current.transitions.last().from)
                            assertEquals(mapOf("home" to "ok"), current.transitions.last().checks)
                            val recovery = reports.getValue("after a successful later read")
                            assertEquals(30L, JSONObject(recovery.status)
                                .getJSONObject("panel_assistant_hardware").getJSONObject("vendor_software")
                                .getLong("version_code"))
                            for (status in recovery.authenticated) {
                                val hardware = status.getJSONObject("panel_assistant_hardware")
                                assertEquals(LIVE_OWNER, hardware.getJSONObject("vendor_software").getString("package"))
                                assertEquals(LIVE_FINGERPRINT, hardware.getJSONObject("vendor_change")
                                    .getJSONObject("to").getString("fingerprint"))
                            }
                        }
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }
    }

    /** A Shelly update that keeps its version code leaves the recorded name behind; the reported firmware must not follow it. */
    @Test fun shellyFirmwareIsTheInstalledVersionNotTheRecordedOne() = runBlocking {
        val shelly = "cloud.shelly.stargate"
        val profile = object : DeviceProfile by fakeProfile(id = "shelly-x2i") {
            override val vendorHomePackages = setOf(shelly)
        }
        val record = VendorSoftwareLedger.encode(VendorSoftwareState(
            VendorIdentity(HALL_FINGERPRINT, VendorApp(shelly, VendorApp.ROLE_VENDOR_HOME, "2.8.4", 10L, null)), 200L, emptyList(),
        ))
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        val installed = unsafe.allocateInstance(InstalledShelly::class.java) as PackageManager
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            VendorReportStore(fixture, record, packages = installed).use {
                for (status in authenticatedStatuses(fixture)) {
                    val hardware = status.getJSONObject("panel_assistant_hardware")
                    assertEquals("2.8.4", hardware.getJSONObject("vendor_software").getString("version_name"))
                    assertEquals("2.8.5", hardware.getString("firmware"))
                }
            }
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private class InstalledShelly : MockPackageManager() {
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
            if (packageName != "cloud.shelly.stargate") throw PackageManager.NameNotFoundException(packageName)
            return PackageInfo().also { it.versionName = "2.8.5" }
        }
    }

    @Test fun absentRecordAndFailedReadsKeepOrdinaryPublicBuildAndProfile() {
        assertOrdinaryStartup(
            record = null, hasBaseline = false, profileId = "shelly-x2",
            fingerprint = "Shelly/Jenna/Jenna:11/RD2A.211001.002/vJenna.9a5979d:user/release-keys",
            display = "RD2A.211001.002 release-keys",
        )
    }

    @Test fun unreadableRecordAndFailedReadsKeepOrdinaryPublicBuildAndProfile() {
        assertOrdinaryStartup("{\"v\":1", hasBaseline = false, "tuya-tpa10", HALL_FINGERPRINT, HALL_DISPLAY)
    }

    @Test fun storedFingerprintOnlyBaselineKeepsOrdinaryPublicBuildAndProfile() {
        val record = VendorSoftwareLedger.encode(VendorSoftwareState(VendorIdentity(HALL_FINGERPRINT, null), 200L, emptyList()))
        assertOrdinaryStartup(record, hasBaseline = true, "tuya-tpa10", HALL_FINGERPRINT, HALL_DISPLAY)
    }

    private fun assertOrdinaryStartup(
        record: String?, hasBaseline: Boolean, profileId: String, fingerprint: String, display: String,
    ) {
        val profile = fakeProfile(id = profileId)
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            withBuildFields(fingerprint, display) {
                VendorReportStore(fixture, record).use { vendorStore ->
                    val scheduler = TestCoroutineScheduler()
                    val scope = CoroutineScope(StandardTestDispatcher(scheduler))
                    var observeReads = 0
                    val service = ServiceVendorSoftware(vendorStore.context, scope, ServiceTeardownBoundary()) {
                        VendorSoftwareMonitor(
                            store = vendorStore.store,
                            read = {
                                observeReads++
                                VendorSoftwareMonitor.readIdentity(vendorStore.context, profile.vendorHomePackages)
                            },
                            checks = { error("A failed read must not start checks") },
                            log = {},
                        )
                    }
                    try {
                        testApplication {
                            application { fixture.mount(this) }

                            suspend fun capture() = client.report(fixture, vendorStore.context, profile)

                            val before = capture()
                            assertEquals(0, observeReads)
                            service.observe()
                            scheduler.runCurrent()
                            val firstFailure = capture()
                            assertEquals(1, observeReads)
                            scheduler.advanceUntilIdle()
                            val secondFailure = capture()
                            assertEquals(2, observeReads)

                            for (report in listOf(before, firstFailure, secondFailure)) {
                                for (status in listOf(JSONObject(report.status)) + report.authenticated) {
                                    assertBuildAndProfile(status, fingerprint, display, profile.id)
                                    val hardware = status.getJSONObject("panel_assistant_hardware")
                                    assertEquals(hasBaseline, hardware.has("vendor_software"))
                                    if (hasBaseline) assertTrue(hardware.isNull("vendor_software"))
                                    assertFalse(hardware.has("vendor_change"))
                                }
                                assertTrue(report.diagnostics.lineSequence().any { it == "Firmware=$display" })
                                assertTrue(report.diagnostics.lineSequence().any { it == "Android=$ANDROID_RELEASE (API ${Build.VERSION.SDK_INT})" })
                                assertTrue(report.diagnostics.contains("[build] fingerprint=$fingerprint"))
                                assertTrue(report.diagnostics.contains("[profile] id=${profile.id} revision="))
                                assertEquals(hasBaseline, report.diagnostics.contains("[vendor-baseline]"))
                            }
                            assertEquals(0, vendorStore.writes)
                        }
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }
    }

    private fun assertBuildAndProfile(status: JSONObject, fingerprint: String, display: String, profileId: String) {
        val hardware = status.getJSONObject("panel_assistant_hardware")
        assertEquals(display, hardware.getString("firmware"))
        assertEquals(fingerprint, hardware.getString("build_fingerprint"))
        assertEquals(ANDROID_RELEASE, hardware.getString("android_release"))
        assertEquals(profileId, status.getJSONObject("webview").getString("profile_id"))
    }

    private suspend fun HttpClient.report(fixture: PaneldServerHttpFixture, context: Context, profile: DeviceProfile): Report {
        val response = get("/api/v1/status")
        assertEquals(HttpStatusCode.OK, response.status)
        val diagnostics = DiagReader.dump(
            context, profile,
            facts = mapOf("Firmware" to Build.DISPLAY, "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"),
            privilege = PrivilegedRouteObservation(false, false),
            capabilityRows = emptyList(), english = catalogue.strings(AppLocale.ENGLISH),
        )
        return Report(response.bodyAsText(), diagnostics, authenticatedStatuses(fixture))
    }

    private suspend fun authenticatedStatuses(fixture: PaneldServerHttpFixture): List<JSONObject> {
        val reply = checkNotNull(fixture.server.managementRequest("status", JSONObject(), HaApiSessionProvider {
            error("Status moves no blobs")
        }))
        assertEquals("applied", reply.outcome)
        return listOf(reply.result as JSONObject, JSONObject(fixture.server.managementSnapshot().status))
    }

    private data class Report(val status: String, val diagnostics: String, val authenticated: List<JSONObject>)

    private companion object {
        const val STORED_OWNER = "com.private.previous.deviceowner"
        const val LIVE_OWNER = "com.private.new.deviceowner"
        const val LIVE_FINGERPRINT = "vendor/panel:11/$LIVE_OWNER"
        const val LIVE_DISPLAY = "Firmware $LIVE_OWNER"
        const val ANDROID_RELEASE = "11"
        const val HALL_FINGERPRINT = "tuya/tpa10/tpa10:11/RD2A.211001.002/2.6.8-beta.33:userdebug/release-keys"
        const val HALL_DISPLAY = "tpa10-userdebug 11 RD2A.211001.002 2.6.8-beta.33 release-keys"
        val catalogue = packagedCatalogues()

        fun withBuildFields(fingerprint: String, display: String, block: () -> Unit) {
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val fields = mapOf(
                Build::class.java to mapOf(
                    "FINGERPRINT" to fingerprint, "DISPLAY" to display, "TYPE" to "user", "SUPPORTED_ABIS" to arrayOf("arm64-v8a"),
                ),
                Build.VERSION::class.java to mapOf("RELEASE" to ANDROID_RELEASE),
            )
            val originals = fields.flatMap { (type, values) ->
                Class.forName(type.name)
                values.map { (name, value) ->
                    val field = type.getDeclaredField(name)
                    val owner = unsafe.staticFieldBase(field)
                    val offset = unsafe.staticFieldOffset(field)
                    Triple(owner, offset, unsafe.getObject(owner, offset)).also { unsafe.putObject(owner, offset, value) }
                }
            }
            try {
                block()
            } finally {
                originals.forEach { (owner, offset, previous) -> unsafe.putObject(owner, offset, previous) }
            }
        }
    }
}

internal fun PaneldServerHttpFixture.configureVendorStatus(profile: DeviceProfile) {
    useManagementStatus { error("Passive status must not refresh storage") }
    config.attachProfile(profile)
    PaneldServer::class.java.getDeclaredField("configLiveValues").apply { isAccessible = true }
        .set(server, { emptyMap<String, String>() })
}

/** Backs the real AppState namespace preferences with pre-existing test data instead of Android SQLite. */
internal class VendorReportStore(
    fixture: PaneldServerHttpFixture,
    record: String? = null,
    cacheDirectory: () -> File = { fixture.directory },
    packages: PackageManager? = null,
) : AutoCloseable {
    val context = object : ContextWrapper(fixture.context) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = fixture.directory.name
        override fun getDatabasePath(name: String): File = File(fixture.directory, name)
        override fun getFilesDir(): File = fixture.directory
        override fun getCacheDir(): File = cacheDirectory()
        override fun getNoBackupFilesDir(): File = fixture.directory
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getPackageManager(): PackageManager = packages ?: error("Android package roster unavailable")
    }

    private val writer = Executors.newSingleThreadExecutor()
    private val persistedWrites = AtomicInteger()
    val writes get() = persistedWrites.get()
    private val process = AppState::class.java.getDeclaredMethod("process", Context::class.java)
        .apply { isAccessible = true }.invoke(AppState, context)

    init {
        @Suppress("UNCHECKED_CAST")
        val stores = process.javaClass.getDeclaredField("stores").apply { isAccessible = true }
            .get(process) as AtomicFactoryCache<String, SqliteStatePreferences>
        val persistence = object : StateNamespacePersistence {
            override fun initialize(): Map<String, Any> = record?.let { mapOf("record_v1" to it) }.orEmpty()
            override fun persist(mutation: StateMutation): Boolean { persistedWrites.incrementAndGet(); return true }
            override fun replace(snapshot: Map<String, Any>): Boolean { persistedWrites.incrementAndGet(); return true }
        }
        stores.getOrCreate(AndroidVendorSoftwareStore.NAMESPACE) { SqliteStatePreferences(persistence, writer) }
        PaneldServer::class.java.getDeclaredField("appContext").apply { isAccessible = true }.set(fixture.server, context)
    }

    val store = AndroidVendorSoftwareStore(context)

    override fun close() {
        writer.shutdownNow()
        val processes = AppState::class.java.getDeclaredField("processes").apply { isAccessible = true }.get(AppState)
        @Suppress("UNCHECKED_CAST")
        val values = processes.javaClass.getDeclaredField("values").apply { isAccessible = true }
            .get(processes) as MutableMap<String, Any>
        values.remove(context.packageName)
    }
}
