package io.panelassistant.android.http

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.ServiceVendorSoftware
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.i18n.CatalogueLoader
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
import io.panelassistant.android.testsupport.TestSources
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
    @Test fun storedOwnerIsPrivateBeforeObservationAndAcrossFailedStartupReads() {
        val profile = object : DeviceProfile by fakeProfile(id = OWNER) {
            override val vendorHomePackages = setOf("com.vendor.current.home")
        }
        val stored = VendorIdentity(
            FINGERPRINT,
            VendorApp(OWNER, VendorApp.ROLE_DEVICE_OWNER, "2.0 $OWNER", 20L, 100L),
        )
        val previous = stored.copy(app = stored.app!!.copy(versionName = "1.0", versionCode = 10L))
        val recovered = VendorIdentity("vendor/panel:11/recovered", VendorApp(
            profile.vendorHomePackages.single(), VendorApp.ROLE_VENDOR_HOME, "3.0", 30L, null,
        ))
        val record = VendorSoftwareLedger.encode(VendorSoftwareState(
            stored, 200L, listOf(VendorTransition(200L, previous, stored, mapOf("profile" to OWNER))),
        ))
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            withBuildFields(FINGERPRINT) {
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

                            suspend fun capture(): Report {
                                val response = client.get("/api/v1/status")
                                assertEquals(HttpStatusCode.OK, response.status)
                                return Report(response.bodyAsText(), diagnostics(vendorStore.context, profile))
                            }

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

                            val authenticated = authenticatedStatuses(fixture)
                            readFails = false
                            service.observe()
                            scheduler.advanceUntilIdle()
                            reports["after a successful later read"] = capture()

                            val disclosures = reports.flatMap { (phase, report) ->
                                listOf("LAN status" to report.status, "diagnostics" to report.diagnostics)
                                    .filter { (_, value) -> OWNER in value }
                                    .map { (caller, _) -> "$caller $phase" }
                            }
                            assertTrue("Stored owner disclosed by $disclosures", disclosures.isEmpty())

                            for ((phase, report) in reports) {
                                val status = JSONObject(report.status)
                                val hardware = status.getJSONObject("panel_assistant_hardware")
                                assertFalse(phase, hardware.has("build_fingerprint"))
                                assertEquals("?", status.getJSONObject("webview").getString("profile_id"))
                                assertTrue(phase, report.diagnostics.contains("[profile] id=? revision=test-revisio"))
                                assertTrue(phase, report.diagnostics.contains("[build] fingerprint=?"))
                            }
                            for (status in authenticated) {
                                assertEquals(OWNER, status.getJSONObject("webview").getString("profile_id"))
                                val hardware = status.getJSONObject("panel_assistant_hardware")
                                assertEquals(FINGERPRINT, hardware.getString("build_fingerprint"))
                                val baseline = hardware.getJSONObject("vendor_software")
                                assertEquals(OWNER, baseline.getString("package"))
                                assertEquals("2.0 $OWNER", baseline.getString("version_name"))
                                val change = hardware.getJSONObject("vendor_change")
                                assertEquals(OWNER, change.getJSONObject("checks").getString("profile"))
                                assertEquals(OWNER, change.getJSONObject("from").getJSONObject("vendor").getString("package"))
                                assertEquals(FINGERPRINT, change.getJSONObject("to").getString("fingerprint"))
                            }

                            assertEquals(3, observeReads)
                            assertEquals(1, checks)
                            assertEquals(2, vendorStore.writes)
                            val current = checkNotNull(VendorSoftwareLedger.decode(vendorStore.store.load()))
                            assertEquals(recovered, current.baseline)
                            assertEquals(stored, current.transitions.last().from)
                            assertEquals(mapOf("home" to "ok"), current.transitions.last().checks)
                            assertEquals(30L, JSONObject(reports.getValue("after a successful later read").status)
                                .getJSONObject("panel_assistant_hardware").getJSONObject("vendor_software")
                                .getLong("version_code"))
                        }
                    } finally {
                        scope.cancel()
                    }
                }
            }
        }
    }

    @Test fun unobservedStartupKeepsTheVendorBlockAbsentAndPrivateStatusExact() {
        assertOrdinaryStartup(hasBaseline = false)
    }

    @Test fun storedFingerprintOnlyBaselineKeepsOrdinaryPublicBuildAndProfile() {
        assertOrdinaryStartup(hasBaseline = true)
    }

    private fun assertOrdinaryStartup(hasBaseline: Boolean) {
        val profile = fakeProfile(id = "normal-profile")
        val fingerprint = "vendor/panel:11/normal"
        val record = if (hasBaseline) {
            VendorSoftwareLedger.encode(VendorSoftwareState(VendorIdentity(fingerprint, null), 200L, emptyList()))
        } else null
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            withBuildFields(fingerprint) {
                VendorReportStore(fixture, record).use { vendorStore ->
                    testApplication {
                        application { fixture.mount(this) }
                        val response = client.get("/api/v1/status")
                        assertEquals(HttpStatusCode.OK, response.status)
                        val publicStatus = JSONObject(response.bodyAsText())
                        val publicHardware = publicStatus.getJSONObject("panel_assistant_hardware")
                        assertEquals(if (hasBaseline) profile.id else "?", publicStatus.getJSONObject("webview").getString("profile_id"))
                        assertEquals(if (hasBaseline) fingerprint else "", publicHardware.optString("build_fingerprint"))
                        val authenticated = authenticatedStatuses(fixture)
                        for (status in authenticated) {
                            assertEquals(profile.id, status.getJSONObject("webview").getString("profile_id"))
                            assertEquals(fingerprint, status.getJSONObject("panel_assistant_hardware").getString("build_fingerprint"))
                        }
                        for (status in listOf(publicStatus) + authenticated) {
                            val hardware = status.getJSONObject("panel_assistant_hardware")
                            assertEquals(hasBaseline, hardware.has("vendor_software"))
                            if (hasBaseline) assertTrue(hardware.isNull("vendor_software"))
                            assertFalse(hardware.has("vendor_change"))
                        }
                        val report = diagnostics(vendorStore.context, profile)
                        assertTrue(report.contains("[build] fingerprint=${if (hasBaseline) fingerprint else "?"}"))
                        assertTrue(report.contains("[profile] id=${if (hasBaseline) profile.id else "?"}"))
                        assertEquals(hasBaseline, report.contains("[vendor-baseline]"))
                        assertEquals(0, vendorStore.writes)
                    }
                }
            }
        }
    }

    private fun diagnostics(context: Context, profile: DeviceProfile): String = DiagReader.dump(
        context, profile, privilege = PrivilegedRouteObservation(false, false),
        capabilityRows = emptyList(), english = catalogue.strings(AppLocale.ENGLISH),
    )

    private suspend fun authenticatedStatuses(fixture: PaneldServerHttpFixture): List<JSONObject> {
        val reply = checkNotNull(fixture.server.managementRequest("status", JSONObject(), {}, HaApiSessionProvider {
            error("Status moves no blobs")
        }))
        assertEquals("applied", reply.outcome)
        return listOf(reply.result as JSONObject, JSONObject(fixture.server.managementSnapshot().status))
    }

    private data class Report(val status: String, val diagnostics: String)

    private companion object {
        const val OWNER = "com.private.previous.deviceowner"
        const val FINGERPRINT = "vendor/panel:11/$OWNER"
        // Source-text reason: diagnostics consumes the shipped catalogue as mounted status does.
        val catalogue = CatalogueLoader { TestSources.asset(it).readText() }

        fun withBuildFields(fingerprint: String, block: () -> Unit) {
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            Class.forName(Build::class.java.name)
            val fields = mapOf("FINGERPRINT" to fingerprint, "TYPE" to "user", "SUPPORTED_ABIS" to arrayOf("arm64-v8a"))
            val originals = fields.map { (name, value) ->
                val field = Build::class.java.getDeclaredField(name)
                val owner = unsafe.staticFieldBase(field)
                val offset = unsafe.staticFieldOffset(field)
                Triple(owner, offset, unsafe.getObject(owner, offset)).also { unsafe.putObject(owner, offset, value) }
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
internal class VendorReportStore(fixture: PaneldServerHttpFixture, record: String? = null) : AutoCloseable {
    val context = object : ContextWrapper(fixture.context) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = fixture.directory.name
        override fun getDatabasePath(name: String): File = File(fixture.directory, name)
        override fun getFilesDir(): File = fixture.directory
        override fun getCacheDir(): File = fixture.directory
        override fun getNoBackupFilesDir(): File = fixture.directory
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getPackageManager(): PackageManager = error("Android package roster unavailable")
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
