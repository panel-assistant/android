package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.releaseServedEntityFilter
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.servedEntityFilterState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class PanelAssistantEntityFilterManagementTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun defaultManagementFacadeLeavesTheOperationUnknownWithoutGenericFallthrough() = runTest {
        val fixture = fixture(backgroundScope)
        var genericRequests = 0
        val management = PanelAssistantManagement.of(
            read = { error("not a snapshot") }, write = { _, _ -> error("not settings") },
            serve = { _, _, _ -> genericRequests++; error("typed operation fell through") },
        )
        val requests = PanelAssistantManagementRequests(backgroundScope, management,
            PanelAssistantSession(5, "session", listOf("management", "entity_filter"), "1"), { 0L })
        try {
            requests.onRequest(PanelAssistantSessionEvent.Manage("apply", "session", APPLY, null, 10_000L, args(IDS)))
            runCurrent()
            val answer = JSONObject(requireNotNull(requests.next(1)))
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("unknown_command", answer.getString("code"))
            assertEquals(0, genericRequests)
            assertNull(fixture.config.servedEntityFilterState())
        } finally { requests.close(); fixture.manager.close() }
    }

    @Test fun malformedReleaseArgumentsSurviveParsingAndAreRefusedBeforeDispatch() = runTest {
        val fixture = fixture(backgroundScope)
        val management = PanelAssistantManagement.of(
            read = { error("not a snapshot") }, write = { _, _ -> error("not settings") },
            entityFilters = fixture.handler,
        )
        val session = PanelAssistantSession(5, "session", listOf("management", "entity_filter"), "1",
            connection = HaConnectionAdvertisement(UUID, "b".repeat(32), listOf(ORIGIN)))
        val requests = PanelAssistantManagementRequests(backgroundScope, management, session, { 0L })
        val before = fixture.config.dashboardEntityBackupState()
        try {
            for ((index, value) in listOf(JSONArray(), "invalid", JSONObject.NULL, 1, false).withIndex()) {
                val body = JSONObject().put("kind", "manage").put("command_id", "malformed-$index")
                    .put("session", "session").put("op", RELEASE).put("deadline_ms", 10_000).put("args", value)
                val parsed = PanelAssistantTransportProtocol.sessionEvent(
                    JSONObject().put("type", "event").put("id", 1).put("event", body), 1L,
                ) as PanelAssistantSessionEvent.Manage
                requests.onRequest(parsed)
                runCurrent()

                val answer = JSONObject(requireNotNull(requests.next(1)))
                assertEquals("refused", answer.getString("outcome"))
                assertEquals("invalid_value", answer.getString("code"))
                assertEquals(before, fixture.config.dashboardEntityBackupState())
            }
        } finally { requests.close(); fixture.manager.close() }
    }

    @Test fun inlineApplyNormalizesIdsAndReturnsPendingForRemovals() = runTest {
        val fixture = fixture(backgroundScope)
        try {
            val handover = fixture.handler.request(APPLY, args(listOf("sensor.office", "light.office", "sensor.office"))) { true }!!
            assertEquals("applied", handover.outcome)
            assertFalse((handover.result as JSONObject).getBoolean("pending"))
            val removal = fixture.handler.request(APPLY, args(listOf("sensor.office"))) { true }!!
            assertEquals("applied", removal.outcome)
            assertTrue((removal.result as JSONObject).getBoolean("pending"))
            assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
            assertEquals(listOf("sensor.office"), fixture.config.servedEntityFilterState()!!.wantedIds)
        } finally { fixture.manager.close() }
    }

    @Test fun malformedInlineInputsLeaveTheWholeConfigurationUnchanged() = runTest {
        val fixture = fixture(backgroundScope)
        val before = fixture.config.dashboardEntityBackupState()
        val invalid = listOf(
            JSONObject(), args(IDS).put("hash", "0".repeat(16)), args(IDS).put("hash", "A".repeat(16)),
            args(IDS).put("entity_ids", "sensor.office"), args(IDS).put("entity_ids", JSONArray().put(1)),
            args(IDS).put("entity_ids", JSONArray().put(" sensor.office")), args(IDS).put("entity_ids", JSONArray().put("sensor.a-b")),
            args(IDS).put("blob", JSONObject()), args(IDS).put("learning", true), args(IDS).put("entity_ids", JSONObject.NULL),
        )
        try {
            for (arguments in invalid) {
                assertEquals("invalid_value", fixture.handler.request(APPLY, arguments) { true }!!.code)
                assertEquals(before, fixture.config.dashboardEntityBackupState())
            }
            assertEquals("invalid_value", fixture.handler.request(RELEASE, JSONObject().put("unexpected", true)) { true }!!.code)
            assertNull(fixture.handler.request("entity_filter.audit", JSONObject()) { true })
        } finally { fixture.manager.close() }
    }

    @Test fun oversizedInlineAndRawCountCannotBeHiddenByDeduplication() = runTest {
        val fixture = fixture(backgroundScope)
        try {
            val tooMany = JSONArray(List(50_001) { "sensor.office" })
            assertEquals("invalid_value", fixture.handler.request(APPLY, args(IDS).put("entity_ids", tooMany)) { true }!!.code)
            val large = List(1_100) { "sensor." + "x".repeat(230) + it.toString().padStart(4, '0') }
            assertTrue(args(large).toString().toByteArray().size > 256 * 1024)
            assertEquals("invalid_value", fixture.handler.request(APPLY, args(large)) { true }!!.code)
            assertNull(fixture.config.servedEntityFilterState())
        } finally { fixture.manager.close() }
    }

    @Test fun emptyIdsRemainAnEnabledFilteredSet() = runTest {
        val fixture = fixture(backgroundScope)
        try {
            assertEquals("applied", fixture.handler.request(APPLY, args(emptyList())) { true }!!.outcome)
            assertEquals(emptyList<String>(), fixture.config.servedEntityFilterState()!!.wantedIds)
            assertEquals("e3b0c44298fc1c14", fixture.config.servedEntityFilterState()!!.wantedHash)
        } finally { fixture.manager.close() }
    }

    @Test fun durableFailureIsFailedWhileExpiredAndClosedManagerAreRefused() = runTest {
        val fixture = fixture(backgroundScope)
        val before = fixture.config.dashboardEntityBackupState()
        try {
            assertEquals("expired", fixture.handler.request(APPLY, args(IDS)) { false }!!.code)
            fixture.preferences.commitsSucceed.set(false)
            val failed = fixture.handler.request(APPLY, args(IDS)) { true }!!
            assertEquals("failed", failed.outcome)
            assertEquals("failed", failed.code)
            assertEquals(before, fixture.config.dashboardEntityBackupState())
            fixture.manager.close()
            assertEquals("not_commandable", fixture.handler.request(APPLY, args(IDS)) { true }!!.code)
        } finally { fixture.manager.close() }
    }

    @Test fun aReleaseAlreadyUnderLocalAuthorityIsIdempotent() = runTest {
        val fixture = fixture(backgroundScope)
        try {
            assertEquals("applied", fixture.handler.request(RELEASE, JSONObject()) { true }!!.outcome)
            assertNull(fixture.config.servedEntityFilterState())
        } finally { fixture.manager.close() }
    }

    @Test fun configRechecksApplyAndReleaseAdmissionImmediatelyBeforeTheirWrites() = runTest {
        val fixture = fixture(backgroundScope)
        try {
            val before = fixture.config.dashboardEntityBackupState()
            var calls = 0
            assertEquals(ServedEntityFilterStatus.EXPIRED, fixture.config.commitServedEntityFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS), admit = { ++calls < 2 }).status)
            assertEquals(before, fixture.config.dashboardEntityBackupState())
            assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS)).status)
            val served = fixture.config.dashboardEntityBackupState()
            calls = 0
            assertEquals(ServedEntityFilterStatus.EXPIRED, fixture.config.releaseServedEntityFilter(INSTANCE) { ++calls < 2 }.status)
            assertEquals(served, fixture.config.dashboardEntityBackupState())
            assertEquals(ServedEntityFilterStatus.EXPIRED, fixture.manager.releaseServedFilter(INSTANCE) { false }.status)
            assertEquals(served, fixture.config.dashboardEntityBackupState())
        } finally { fixture.manager.close() }
    }

    @Test fun largeBlobUsesTheAuthenticatedPathAndAlwaysRemovesItsTemporaryFile() = runTest {
        val ids = List(1_100) { "sensor." + "x".repeat(230) + it.toString().padStart(4, '0') }
        val bytes = JSONArray(ids).toString().toByteArray()
        val fixture = fixture(backgroundScope)
        withBlob(bytes) { blobs, requests ->
            val directory = temporary.newFolder()
            val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs, directory)
            try {
                val arguments = blobArgs(ids, bytes).also { it.getJSONObject("blob").remove("type") }
                assertEquals("applied", handler.request(APPLY, arguments) { true }!!.outcome)
                assertEquals(ids, fixture.config.servedEntityFilterState()!!.wantedIds)
                assertEquals(listOf("GET /api/panel_assistant/blob/abcdefghijklmnop Bearer panel-token"), requests)
                assertEquals(emptyList<String>(), directory.listFiles().orEmpty().map { it.name })
            } finally { fixture.manager.close() }
        }
    }

    @Test fun corruptedBlobHashSizeUtf8JsonAndEntitySyntaxAreRefusedAndCleaned() = runTest {
        val fixture = fixture(backgroundScope)
        val before = fixture.config.dashboardEntityBackupState()
        val malformed = listOf(
            byteArrayOf(0xc3.toByte(), 0x28), "['sensor.office']".toByteArray(), "[\"sensor.office\",]".toByteArray(),
            "[\"sensor.office\"] trailing".toByteArray(), "[null]".toByteArray(), "[\"sensor.bad-id\"]".toByteArray(),
        )
        try {
            for (bytes in malformed) withBlob(bytes) { blobs, _ ->
                val directory = temporary.newFolder()
                val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs, directory)
                assertEquals("invalid_value", handler.request(APPLY, blobArgs(listOf("sensor.office"), bytes)) { true }!!.code)
                assertEquals(before, fixture.config.dashboardEntityBackupState())
                assertEquals(0, directory.listFiles().orEmpty().size)
            }
            val bytes = JSONArray(IDS).toString().toByteArray()
            withBlob(bytes) { blobs, _ ->
                val directory = temporary.newFolder()
                val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs, directory)
                val hashMismatch = blobArgs(IDS, bytes).also { it.getJSONObject("blob").put("sha256", "0".repeat(64)) }
                assertEquals("invalid_value", handler.request(APPLY, hashMismatch) { true }!!.code)
                val wrongSize = blobArgs(IDS, bytes).also { it.getJSONObject("blob").put("size", bytes.size + 1) }
                assertEquals("invalid_value", handler.request(APPLY, wrongSize) { true }!!.code)
                assertEquals(0, directory.listFiles().orEmpty().size)
                assertEquals(before, fixture.config.dashboardEntityBackupState())
            }
        } finally { fixture.manager.close() }
    }

    @Test fun rawBlobCountIsBoundedBeforeNormalizationDeduplicatesIt() = runTest {
        val fixture = fixture(backgroundScope)
        val bytes = JSONArray(List(50_001) { "sensor.office" }).toString().toByteArray()
        try {
            withBlob(bytes) { blobs, _ ->
                val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs, temporary.newFolder())
                assertEquals("invalid_value", handler.request(APPLY, blobArgs(listOf("sensor.office"), bytes)) { true }!!.code)
                assertNull(fixture.config.servedEntityFilterState())
            }
        } finally { fixture.manager.close() }
    }

    @Test fun blobReferencesRefuseForeignPathsAndOversizeBeforeFetching() = runTest {
        val fixture = fixture(backgroundScope)
        val bytes = JSONArray(IDS).toString().toByteArray()
        try {
            withBlob(bytes) { blobs, requests ->
                val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs)
                for ((key, value) in listOf("url" to "https://other.test/api/panel_assistant/blob/abcdefghijklmnop", "size" to 13_000_000)) {
                    val arguments = blobArgs(IDS, bytes).also { it.getJSONObject("blob").put(key, value) }
                    assertEquals("invalid_value", handler.request(APPLY, arguments) { true }!!.code)
                }
                assertTrue(requests.isEmpty())
            }
        } finally { fixture.manager.close() }
    }

    @Test fun expiredBlobAfterReceivingAllBytesCannotPublishAndItsFileIsRemoved() = runTest {
        val fixture = fixture(backgroundScope)
        val active = AtomicBoolean(true)
        val bytes = JSONArray(IDS).toString().toByteArray()
        val before = fixture.config.dashboardEntityBackupState()
        try {
            withBlob(bytes, afterRead = { active.set(false) }) { blobs, _ ->
                val directory = temporary.newFolder()
                val handler = PanelAssistantEntityFilterManagement(fixture.config, fixture.manager, blobs, directory)
                assertEquals("expired", handler.request(APPLY, blobArgs(IDS, bytes)) { active.get() }!!.code)
                assertEquals(before, fixture.config.dashboardEntityBackupState())
                assertEquals(0, directory.listFiles().orEmpty().size)
            }
        } finally { fixture.manager.close() }
    }

    @Test fun consumptionIsOnlyAcceptedAsABoundedFirstSetGuard() = runTest {
        val fixture = fixture(backgroundScope)
        val before = fixture.config.dashboardEntityBackupState()
        try {
            for (value in listOf("", "x".repeat(129), "bad/path", true, JSONObject.NULL)) {
                val invalid = args(IDS).put("consumption", value)
                assertEquals("invalid_value", fixture.handler.request(APPLY, invalid) { true }!!.code)
                assertEquals(before, fixture.config.dashboardEntityBackupState())
            }
            assertEquals("invalid_value", fixture.handler.request(APPLY, args(IDS).put("consumption", "render-a")) { true }!!.code)
            assertEquals(before, fixture.config.dashboardEntityBackupState())
        } finally { fixture.manager.close() }
    }

    private fun fixture(scope: CoroutineScope): Fixture {
        val preferences = fakePreferences(initial = mapOf("panel_id" to "typed-filter", "friendly_name" to "Typed filter", "ha_url" to ORIGIN, "home_dashboard" to "/office-panel", "dashboard_entity_learning" to true))
        val config = Config(preferences.instance)
        assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
        assertTrue(config.adoptDashboardEntityInstance(ORIGIN, "/office-panel", UUID, INSTANCE, INSTANCE))
        assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
        val directory = temporary.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun getApplicationContext() = this
        }
        val manager = EntityLearningManager(context, config, scope, onFilterChanged = {})
        return Fixture(config, manager, preferences, PanelAssistantEntityFilterManagement(config, manager))
    }

    private data class Fixture(val config: Config, val manager: EntityLearningManager, val preferences: io.panelassistant.android.FakePreferences, val handler: PanelAssistantEntityFilterManagement)

    private suspend fun withBlob(bytes: ByteArray, afterRead: () -> Unit = {}, block: suspend (PanelAssistantBlobs, MutableList<String>) -> Unit) {
        val requests = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext(PanelAssistantBlobs.PATH) { exchange ->
                requests += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestHeaders.getFirst("Authorization")}"
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                afterRead()
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            start()
        }
        try {
            block(PanelAssistantBlobs({ HaApiSession("http://127.0.0.1:${server.address.port}", "panel-token") }), requests)
        } finally { server.stop(0) }
    }

    private suspend fun PanelAssistantEntityFilterManagement.request(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply? =
        request(op, args, captureSession(PanelAssistantSession(5, "test-session", listOf("management", "entity_filter"), "1",
            connection = HaConnectionAdvertisement(UUID, "b".repeat(32), listOf(ORIGIN)))), admit)

    private fun args(ids: List<String>) = JSONObject().put("hash", EntityFilterProtocol.hash(ids)).put("entity_ids", JSONArray(ids))
    private fun blobArgs(ids: List<String>, bytes: ByteArray) = JSONObject().put("hash", EntityFilterProtocol.hash(ids)).put("blob", JSONObject()
        .put("url", PanelAssistantBlobs.PATH + "abcdefghijklmnop").put("size", bytes.size)
        .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }).put("type", "application/json"))

    private companion object {
        const val APPLY = PanelAssistantEntityFilterManagement.APPLY
        const val RELEASE = PanelAssistantEntityFilterManagement.RELEASE
        const val ORIGIN = "http://ha.test"
        const val UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val INSTANCE = EntityLearningProtocol.hash("ha-instance:$UUID")
        val IDS = listOf("light.office", "sensor.office")
    }
}
