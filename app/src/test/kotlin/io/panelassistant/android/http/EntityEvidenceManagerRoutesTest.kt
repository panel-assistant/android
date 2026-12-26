package io.panelassistant.android.http

import android.content.Context
import android.database.Cursor
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.BiFunction
import java.util.function.BooleanSupplier
import javax.tools.ToolProvider
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe

/**
 * Full mounted HTTP -> compiled manager -> compiled Store -> actual SQLite JDBC query.
 * Only the Android SQLite platform boundary is adapted. The cold fixture does not establish
 * Android helper opening, manager initialization, native SQLite or CursorWindow behavior.
 */
class EntityEvidenceManagerRoutesTest {
    @Test fun mountedCustodyReadPreservesCommittedIntentOrphansAndIgnoredRowsWithoutInitialization() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog()
            val settings = h.settings()
            val legacy = JSONObject(client.get(PATH).bodyAsText())
            assertFalse(legacy.has("custody"))
            h.resetReads()
            val response = client.get("$PATH?custody=true")
            assertEquals(HttpStatusCode.OK, response.status)
            val body = JSONObject(response.bodyAsText())
            h.assertReceipt(body)
            assertEquals(legacy.getJSONObject("cohort").toString(), body.getJSONObject("cohort").toString())
            val custody = body.getJSONObject("custody")
            assertEquals("ha_instance", custody.getString("intent_scope"))
            val rows = custody.getJSONArray("manual")
            assertEquals(2, rows.length())
            assertEquals("sensor.excluded_orphan", rows.getJSONObject(0).getString("entity_id"))
            assertTrue(rows.getJSONObject(0).getBoolean("excluded"))
            assertEquals("sensor.pinned_orphan", rows.getJSONObject(1).getString("entity_id"))
            assertTrue(rows.getJSONObject(1).getBoolean("pinned"))
            val raw = custody.getJSONObject("raw_settings").getJSONObject("dashboard_entity_overrides")
            assertEquals("string", raw.getString("value_type"))
            assertEquals("sensor.pinned_orphan=pinned", raw.getString("value_text"))
            assertEquals(12L, raw.getLong("updated_at"))
            val ignored = custody.getJSONArray("ignored")
            assertEquals(1, ignored.length())
            assertEquals(SCOPE, ignored.getJSONObject(0).getString("path"))
            assertEquals("0123456789abcdef", ignored.getJSONObject(0).getString("fingerprint"))
            assertEquals(13L, ignored.getJSONObject(0).getLong("ignored_at"))
            assertFalse(body.toString().contains("SECRET_CANARY"))
            assertEquals(64, body.getJSONObject("custody_cohort").getString("sha256").length)
            assertEquals(settings, h.settings())
            h.assertOneScopedRead(includeCustody = true)
            h.assertNoInitializationOpeningOrWrites()
            h.resetReads()
            val disabled = JSONObject(client.get("$PATH?custody=false").bodyAsText())
            assertEquals(legacy.toString(), disabled.toString())
            h.assertOneScopedRead()
        }
    }

    @Test fun custodyReadRetainsFinalGenerationFenceAfterConsumingTheWholeSnapshot() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog()
            h.afterCursorClose.set { h.generation.incrementAndGet() }
            val response = client.get("$PATH?custody=true")
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "scope_changed")
            h.assertOneScopedRead(includeCustody = true)
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun firstSetReadReturnsOwnedIntentWithoutASavedDashboardOrScan() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog(firstSet = true)
            val settings = h.settings()
            if (io.panelassistant.android.BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                h.useConfigDatabaseWithColdLearner()
                startApplication()
                val beforeScreen = h.managedEvidence(JSONObject().put("first_set", true))
                assertEquals(beforeScreen.second.toString(), 200, beforeScreen.first)
                assertEquals("unfiltered", (beforeScreen.second as JSONObject).getString("stream"))
                h.resetReads()
                h.showRendererHold()
            }
            val response = client.get("$PATH?first_set=true")
            assertEquals(HttpStatusCode.OK, response.status)
            val body = JSONObject(response.bodyAsText())
            assertEquals(setOf("available", "instance", "path", "authority", "pending", "stream", "cohort", "custody", "custody_cohort"),
                body.keys().asSequence().toSet())
            assertTrue(body.toString(), body.getBoolean("available"))
            assertEquals(FIRST_INSTANCE, body.getString("instance"))
            assertEquals(SCOPE, body.getString("path"))
            assertEquals("panel", body.getString("authority"))
            assertSame(JSONObject.NULL, body.get("pending"))
            assertEquals("held", body.getString("stream"))
            val custody = body.getJSONObject("custody")
            assertEquals("ha_instance", custody.getString("intent_scope"))
            val manual = custody.getJSONArray("manual")
            assertEquals(2, manual.length())
            assertEquals("sensor.excluded_orphan", manual.getJSONObject(0).getString("entity_id"))
            assertTrue(manual.getJSONObject(0).getBoolean("excluded"))
            assertEquals("sensor.pinned_orphan", manual.getJSONObject(1).getString("entity_id"))
            assertTrue(manual.getJSONObject(1).getBoolean("pinned"))
            val ignored = custody.getJSONArray("ignored").getJSONObject(0)
            assertEquals(PRIOR_SCOPE, ignored.getString("path"))
            assertEquals("0123456789abcdef", ignored.getString("fingerprint"))
            val raw = custody.getJSONObject("raw_settings")
            assertEquals(12, raw.length())
            assertEquals(ORIGIN, raw.getJSONObject("dashboard_entity_instance_origin").getString("value_text"))
            assertEquals(FIRST_UUID, raw.getJSONObject("dashboard_entity_instance_uuid").getString("value_text"))
            assertEquals("+sensor.pinned_orphan", raw.getJSONObject("dashboard_entity_overrides").getString("value_text"))
            val owner = custody.getJSONObject("encoded_owner_match")
            assertTrue(owner.getBoolean("override_instance"))
            assertFalse(owner.getBoolean("filter_target"))
            assertFalse(owner.getBoolean("applied_target"))
            assertFalse(body.toString().contains("SECRET_CANARY"))
            h.assertCohort(body.getJSONObject("cohort"), "native-dashboard-first-set-v1", JSONObject(body.toString()).apply {
                remove("cohort"); remove("custody"); remove("custody_cohort")
            })
            h.assertCohort(body.getJSONObject("custody_cohort"), "native-dashboard-custody-v1",
                JSONObject().put("cohort", body.getJSONObject("cohort")).put("custody", custody))
            assertEquals(settings, h.settings())
            assertEquals(1, h.queries.size)
            assertEquals(1, h.cursorCloses.get())
            h.assertNoInitializationOpeningOrWrites()
            assertEquals(HttpStatusCode.BadRequest, client.get("$PATH?first_set=true&custody=false").status)

            h.releaseRendererHold()
            val released = JSONObject(client.get("$PATH?first_set=true").bodyAsText())
            assertTrue(released.toString(), released.getBoolean("available"))
            assertEquals("unfiltered", released.getString("stream"))
            assertEquals(custody.toString(), released.getJSONObject("custody").toString())
            assertNotEquals(body.getJSONObject("cohort").getString("sha256"), released.getJSONObject("cohort").getString("sha256"))

            val managed = h.managedEvidence(JSONObject().put("first_set", true))
            assertEquals(200, managed.first)
            assertEquals(released.toString(), (managed.second as JSONObject).toString())
            assertEquals(400, h.managedEvidence(JSONObject().put("first_set", "true")).first)
            assertEquals(400, h.managedEvidence(JSONObject().put("first_set", true).put("custody", JSONObject.NULL)).first)
        }
    }

    @Test fun firstSetReadRefusesSettingsThatDoNotDescribeAnOwnedAutomaticFirstSet() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog(firstSet = true)
            val first = h.settings()
            val ownedFilter = mapOf("dashboard_entity_filter_enabled" to true, "dashboard_entity_filter_instance" to FIRST_TARGET)
            val cases = mapOf(
                "off" to mapOf("dashboard_entity_learning" to false),
                "manual" to ownedFilter + ("dashboard_entity_learning" to false),
                "active" to ownedFilter,
                "previously applied" to mapOf("dashboard_entity_learning_applied" to true, "dashboard_entity_applied_instance" to FIRST_TARGET),
                "inactive server authority" to mapOf("dashboard_entity_filter_authority" to "server",
                    "dashboard_entity_server_instance" to FIRST_INSTANCE, "dashboard_entity_server_origin" to ORIGIN),
                "stale dashboard" to mapOf("home_dashboard" to "/other-home/view"),
            )
            for ((case, settings) in cases) {
                h.setSettings(first + settings)
                val response = client.get("$PATH?first_set=true")
                assertEquals(case, HttpStatusCode.OK, response.status)
                val body = JSONObject(response.bodyAsText())
                assertFalse(case, body.getBoolean("available"))
                assertUnavailable(body, "first_set_unavailable")
            }
            assertTrue(h.queries.isEmpty())
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun firstSetReadDiscardsCustodyWhenGenerationChangesDuringTheRead() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog(firstSet = true)
            h.afterCursorClose.set { h.generation.incrementAndGet() }
            val response = client.get("$PATH?first_set=true")
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "scope_changed")
            assertEquals(1, h.cursorCloses.get())
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun firstSetApplyRequiresTheCustodyThatStillExistsWhenItCommits() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog(firstSet = true)
            suspend fun custodyHash(): String = JSONObject(client.get("$PATH?first_set=true").bodyAsText())
                .getJSONObject("custody_cohort").getString("sha256")
            val original = custodyHash()
            h.addManualPin("sensor.added_orphan")
            val settings = h.settings()
            val current = custodyHash()
            assertNotEquals(original, current)

            val refused = h.applyFirstSet(original)
            assertEquals("refused", refused.first)
            assertEquals("not_commandable", refused.second)
            assertEquals(settings, h.settings())
            assertEquals(0, h.rendererChanges.get())

            val applied = h.applyFirstSet(current)
            assertEquals("applied", applied.first)
            assertNull(applied.second)
            assertEquals("server", h.settings()["dashboard_entity_filter_authority"])
            assertEquals(true, h.settings()["dashboard_entity_filter_enabled"])
            assertEquals("", h.settings()["dashboard_entity_filter_ids"])
            assertEquals(settings["dashboard_entity_overrides"], h.settings()["dashboard_entity_overrides"])
            assertEquals(1, h.rendererChanges.get())
        }
    }

    @Test fun aConsumedFirstSetCannotCommitAfterItsRenderIsNoLongerCurrent() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog(firstSet = true)
            val custody = JSONObject(client.get("$PATH?first_set=true").bodyAsText())
                .getJSONObject("custody_cohort").getString("sha256")
            val settings = h.settings()

            assertEquals("refused" to "not_commandable", h.applyFirstSet(custody, "render-a", false))
            assertEquals(settings, h.settings())
            assertEquals(0, h.rendererChanges.get())

            assertEquals("applied" to null, h.applyFirstSet(custody, "render-b", true))
            assertEquals("server", h.settings()["dashboard_entity_filter_authority"])
            assertEquals(settings["dashboard_entity_overrides"], h.settings()["dashboard_entity_overrides"])
            assertEquals(1, h.rendererChanges.get())
        }
    }

    @Test fun queuedFirstSetOnTheAcceptedConnectionRequiresItsAcknowledgedDocumentAtCommit() {
        for (retire in listOf(true, false)) Harness().use { h ->
            h.openCatalog(firstSet = true)
            h.runQueuedFirstSet(retire)
            assertEquals(if (retire) 0 else 1, h.rendererChanges.get())
        }
    }

    // Actual manager and SQL path remain unchanged.
    @Test fun mountedReadReturnsSavedSourceAndCompleteScopedStaticSet() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            // Deliberately before loading the new evidence helper: the pre-feature base fails here
            // with HTTP404, rather than missing-class setup or an assertion on a mirrored helper.
            val cold = client.get(PATH)
            assertEquals(HttpStatusCode.OK, cold.status)
            assertUnavailable(JSONObject(cold.bodyAsText()), "read_failed")
            h.openCatalog()
            val settings = h.settings()
            val response = client.get(PATH)
            assertEquals(HttpStatusCode.OK, response.status)
            h.assertReceipt(JSONObject(response.bodyAsText()))
            assertEquals(settings, h.settings())
            h.assertOneScopedRead()
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun generationOnlyChangeRefusesActualManagerReceipt() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog()
            h.assertReceipt(JSONObject(client.get(PATH).bodyAsText()))
            h.resetReads()
            val settings = h.settings()
            val before = h.generation.get()
            val fired = AtomicInteger()
            h.afterCursorClose.set {
                h.assertConsumedSourceAndIds()
                h.generation.incrementAndGet()
                fired.incrementAndGet()
            }
            val response = client.get(PATH)
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "scope_changed")
            assertEquals(1, fired.get())
            assertEquals(before + 1, h.generation.get())
            assertEquals(settings, h.settings())
            h.assertOneScopedRead()
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun homeOnlyChangeRefusesActualManagerReceipt() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog()
            h.assertReceipt(JSONObject(client.get(PATH).bodyAsText()))
            h.resetReads()
            val settings = h.settings()
            val before = h.generation.get()
            val fired = AtomicInteger()
            h.afterCursorClose.set {
                h.assertConsumedSourceAndIds()
                h.changeHome("/other-home/view")
                fired.incrementAndGet()
            }
            val response = client.get(PATH)
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "scope_changed")
            assertEquals(1, fired.get())
            assertEquals(before, h.generation.get())
            assertEquals(settings + ("home_dashboard" to "/other-home/view"), h.settings())
            h.assertOneScopedRead()
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun unopenedStoreReadDoesNotOpenOrWriteDatabase() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.attachUnopenedCatalog()
            val settings = h.settings()
            val response = client.get(PATH)
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "database_unopened")
            assertEquals(settings, h.settings())
            assertTrue(h.queries.isEmpty())
            assertEquals(0, h.cursorCloses.get())
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    @Test fun queryFailureReturnsUnavailableWithoutOpeningOrWriting() = Harness().use { h ->
        testApplication {
            application { h.mount(this) }
            h.openCatalog()
            h.assertReceipt(JSONObject(client.get(PATH).bodyAsText()))
            h.resetReads()
            h.queryFailure = true
            val settings = h.settings()
            val response = client.get(PATH)
            assertEquals(HttpStatusCode.OK, response.status)
            assertUnavailable(JSONObject(response.bodyAsText()), "read_failed")
            assertEquals(settings, h.settings())
            assertEquals(listOf(INSTANCE, SCOPE, INSTANCE, SCOPE), h.queries.single().args)
            assertEquals(0, h.cursorCloses.get())
            h.assertNoInitializationOpeningOrWrites()
        }
    }

    private data class Query(val sql: String, val args: List<String>)

    private class Harness : AutoCloseable {
        private val directory = scratchDirectory("entity-evidence-manager").toFile()
        private val parent = EntityEvidenceManagerRoutesTest::class.java.classLoader
        private val copiedClassHashes = ConcurrentHashMap<String, String>()
        private lateinit var loader: ClassLoader
        private var fixture: Any? = null
        private var manager: Any? = null
        private var store: Any? = null
        private var connection: Connection? = null
        private var fixtureDirectory: File? = null
        private var fixtureScope: CoroutineScope? = null
        private var initialInitialized = false
        private lateinit var values: MutableMap<String, Any?>
        val generation = AtomicLong(41)
        val queries = CopyOnWriteArrayList<Query>()
        val cursorCloses = AtomicInteger()
        val rendererChanges = AtomicInteger()
        val afterCursorClose = AtomicReference<(() -> Unit)?>(null)
        private val columnsRead = ConcurrentHashMap.newKeySet<String>()
        @Volatile var queryFailure = false

        init {
            try {
                compilePlatformAdapters()
                loader = object : ClassLoader(parent) {
                    override fun loadClass(name: String, resolve: Boolean): Class<*> {
                        val host = EntityEvidenceManagerRoutesTest::class.java.name
                        val isolated = name == DATABASE || name.startsWith("$DATABASE$") || name == HELPER ||
                            (name.startsWith("io.panelassistant.android.") && name != host && !name.startsWith("$host$"))
                        if (!isolated) return super.loadClass(name, resolve)
                        synchronized(this) {
                            val type = findLoadedClass(name) ?: run {
                                val path = name.replace('.', '/') + ".class"
                                val platform = name == DATABASE || name.startsWith("$DATABASE$") || name == HELPER
                                val bytes = if (platform) File(directory, path).readBytes() else {
                                    requireNotNull(parent.getResourceAsStream(path)) { "Missing compiled class $name" }
                                        .use { it.readBytes() }.also { copiedClassHashes[name] = sha256(it) }
                                }
                                defineClass(name, bytes, 0, bytes.size)
                            }
                            if (resolve) resolveClass(type)
                            return type
                        }
                    }
                }
                val fixtureType = loader.loadClass("io.panelassistant.android.http.PaneldServerHttpFixture")
                fixture = fixtureType.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                @Suppress("UNCHECKED_CAST")
                val fixtureValues = field(fixture!!, "values") as MutableMap<String, Any?>
                values = fixtureValues
                values.putAll(mapOf(
                    "ha_url" to "http://fixture.invalid",
                    "home_dashboard" to "/home-one/view",
                    "dashboard_entity_instance" to INSTANCE,
                    "dashboard_entity_dashboard_path" to SCOPE,
                ))
                fixtureDirectory = field(fixture!!, "directory") as File
                fixtureScope = field(fixture!!, "scope") as CoroutineScope
                val server = field(fixture!!, "server")!!
                manager = field(server, "entityLearning")!!
                setField(manager!!, "config", field(fixture!!, "config"))
                setField(manager!!, "effectGeneration", generation)
                val onFilterChanged: () -> Unit = { rendererChanges.incrementAndGet() }
                setField(manager!!, "onFilterChanged", onFilterChanged)
                initialInitialized = field(manager!!, "initialized") as Boolean
                assertFalse("fixture must remain cold", initialInitialized)
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun mount(application: Application) {
            fixture!!.javaClass.getDeclaredMethod("mount", Application::class.java)
                .apply { isAccessible = true }.invoke(fixture, application)
        }

        fun settings(): Map<String, Any?> = values.toMap()
        fun changeHome(path: String) { values["home_dashboard"] = path }
        fun setSettings(settings: Map<String, Any?>) { values.clear(); values.putAll(settings) }

        suspend fun managedEvidence(args: JSONObject): Pair<Int, Any?> {
            val origin = loader.loadClass("io.panelassistant.android.CommandOrigin").getField("Companion").get(null)
                .let { it.javaClass.getMethod("panelAssistant", String::class.java).invoke(it, null) }
            val operations = requireNotNull(field(fixture!!, "operations"))
            val manage = operations.javaClass.methods.single { it.name == "manage" }
            val reply = suspendCoroutine<Any> { continuation ->
                val done: (Any) -> Unit = { continuation.resume(it) }
                manage.invoke(operations, "first-set-read", "dashboard.entities.evidence", args, origin, null, done)
            }
            return (reply.javaClass.getMethod("getStatus").invoke(reply) as Int) to
                reply.javaClass.getMethod("getResult").invoke(reply)
        }

        private var renderer: Any? = null

        /** Config has opened ha-paneld.db, but the disabled learner's own pool has never opened it. */
        fun useConfigDatabaseWithColdLearner() {
            val context = field(fixture!!, "context") as Context
            val process = unsafe.allocateInstance(loader.loadClass("io.panelassistant.android.persistence.AppState\$ProcessState"))
            setField(process, "helper", requireNotNull(store))
            val state = loader.loadClass("io.panelassistant.android.persistence.AppState")
            val cache = state.getDeclaredField("processes").apply { isAccessible = true }.get(null)
            val factory: () -> Any = { process }
            cache.javaClass.methods.single { it.name == "getOrCreate" }.invoke(cache, context.packageName, factory)
            val cold = unsafe.allocateInstance(loader.loadClass(STORE))
            setField(cold, "appContext", context)
            setField(manager!!, "store", cold)
        }

        fun showRendererHold() {
            val type = loader.loadClass("io.panelassistant.android.EntityHoldRig")
            val rig = type.constructors.single { it.parameterCount == 4 }.newInstance(field(fixture!!, "config"), true, 0L, false)
            renderer = rig
            type.getMethod("start").invoke(rig)
        }

        fun releaseRendererHold() {
            renderer?.let { rig ->
                rig.javaClass.getMethod("advance", Long::class.javaPrimitiveType).invoke(rig, 90_000L)
                return
            }
            val hold = loader.loadClass("io.panelassistant.android.dashboard.RendererEntityHold")
            hold.getMethod("release", String::class.java, Long::class.javaPrimitiveType, String::class.java)
                .invoke(hold.getField("INSTANCE").get(null), "entity_bootstrap", 90_001L, "")
        }

        fun addManualPin(id: String) {
            val db = requireNotNull(connection)
            val overrides = FIRST_RAW.getValue("dashboard_entity_overrides") + "\n+$id"
            db.createStatement().use { it.execute("PRAGMA query_only=OFF") }
            try {
                db.prepareStatement("INSERT INTO dashboard_entity(instance,path,entity_id,pinned) VALUES(?,?,?,1)").use {
                    it.setString(1, FIRST_INSTANCE)
                    it.setString(2, SCOPE)
                    it.setString(3, id)
                    it.executeUpdate()
                }
                db.prepareStatement("UPDATE app_state SET value_text=?,updated_at=14,revision=2 WHERE namespace='config' AND state_key='dashboard_entity_overrides'").use {
                    it.setString(1, overrides)
                    it.executeUpdate()
                }
            } finally {
                db.createStatement().use { it.execute("PRAGMA query_only=ON") }
            }
            values["dashboard_entity_overrides"] = overrides
        }

        suspend fun applyFirstSet(custodyHash: String, consumption: String? = null, current: Boolean = true): Pair<String, String?> {
            val hash = sha256(byteArrayOf()).take(16)
            val args = JSONObject().put("entity_ids", JSONArray()).put("hash", hash)
                .put("first_set_target", JSONObject().put("instance", FIRST_INSTANCE).put("path", SCOPE)
                    .put("custody_hash", custodyHash))
            if (consumption != null) args.put("consumption", consumption)
            val bindingType = loader.loadClass("io.panelassistant.android.panelassistant.PanelAssistantEntityFilterBinding")
            val binding = bindingType.getConstructor(String::class.java, String::class.java).newInstance(FIRST_INSTANCE, ORIGIN)
            val handlerType = loader.loadClass("io.panelassistant.android.panelassistant.PanelAssistantEntityFilterManagement")
            val guard: (String, () -> Any) -> Any? = { id, commit ->
                assertEquals(consumption, id)
                if (current) commit() else null
            }
            val handler = handlerType.constructors.single { it.parameterCount == 5 }
                .newInstance(field(fixture!!, "config"), manager, null, null, guard)
            val request = handlerType.methods.single { it.name == "request" }
            val admit: () -> Boolean = { true }
            val reply = requireNotNull(suspendCoroutineUninterceptedOrReturn<Any?> { continuation ->
                request.invoke(handler, "entity_filter.apply", args, binding, admit, continuation)
            })
            return (reply.javaClass.getMethod("getOutcome").invoke(reply) as String) to
                (reply.javaClass.getMethod("getCode").invoke(reply) as String?)
        }

        fun runQueuedFirstSet(retire: Boolean) {
            // Run the accepted transport and document against the same manager classes as the SQLite adapter.
            val caller = loader.loadClass("io.panelassistant.android.dashboard.EntityObserverDocumentBridgeTest")
            val install: (Any) -> Any = { config -> requireNotNull(manager).also { setField(it, "config", config) } }
            val catalogReads = { cursorCloses.get() }
            try {
                caller.getMethod("exerciseQueuedFirstSet", File::class.java, Map::class.java, Function1::class.java,
                    Function0::class.java, Boolean::class.javaPrimitiveType)
                    .invoke(caller.getDeclaredConstructor().newInstance(), directory, values.toMap(), install, catalogReads, retire)
            } catch (failure: java.lang.reflect.InvocationTargetException) {
                throw failure.targetException
            }
        }

        fun attachUnopenedCatalog() {
            check(store == null)
            store = unsafe.allocateInstance(loader.loadClass(STORE))
            setField(manager!!, "store", store)
        }

        fun openCatalog(firstSet: Boolean = false) {
            attachUnopenedCatalog()
            val db = DriverManager.getConnection("jdbc:sqlite::memory:").also { connection = it }
            if (firstSet) values.putAll(FIRST_RAW + mapOf("dashboard_entity_learning" to true, "ha_token" to "fixture-token"))
            seed(db, firstSet)
            // The production read may only query: a mutation through rawQuery also fails in SQLite.
            db.createStatement().use { it.execute("PRAGMA query_only=ON") }
            val databaseType = loader.loadClass(DATABASE)
            databaseType.getField("open").set(null, BooleanSupplier { !db.isClosed })
            databaseType.getField("reader").set(null, BiFunction<String, Array<String>, Cursor> { sql, args -> query(db, sql, args) })
            val platformDatabase = databaseType.getDeclaredConstructor().newInstance()
            // Ordinary onOpen publishes the already-open handle; no helper constructor/open occurs.
            store!!.javaClass.getMethod("onOpen", databaseType).invoke(store, platformDatabase)
        }

        private fun seed(db: Connection, firstSet: Boolean) {
            val schema = loader.loadClass("io.panelassistant.android.dashboard.EntityCatalogSchema")
            for (name in listOf("ENTITY_TABLE_SQL", "DASHBOARD_TABLE_SQL", "DASHBOARD_ENTITY_TABLE_SQL",
                "APP_STATE_TABLE_SQL", "DASHBOARD_IGNORED_ISSUE_TABLE_SQL")) {
                val sql = schema.getDeclaredField(name).apply { isAccessible = true }.get(null) as String
                db.createStatement().use { it.execute(sql) }
            }
            if (!firstSet) db.prepareStatement("INSERT INTO dashboard(instance,path,config_json,config_hash,analyzer_policy_version,sync_generation,last_sync_at) VALUES(?,?,?,?,7,9,123)").use {
                it.setString(1, INSTANCE); it.setString(2, SCOPE); it.setString(3, SOURCE); it.setString(4, NATIVE_HASH)
                it.executeUpdate()
            }
            val instance = if (firstSet) FIRST_INSTANCE else INSTANCE
            val ignoredPath = if (firstSet) PRIOR_SCOPE else SCOPE
            if (firstSet) db.prepareStatement("INSERT INTO dashboard(instance,path) VALUES(?,?)").use {
                it.setString(1, instance)
                it.setString(2, ignoredPath)
                it.executeUpdate()
            }
            fun member(id: String, static: Boolean = true, instance: String = INSTANCE, path: String = SCOPE) {
                db.prepareStatement("INSERT INTO dashboard_entity(instance,path,entity_id,referenced_by_config,referenced_at_runtime) VALUES(?,?,?,?,1)").use {
                    it.setString(1, instance); it.setString(2, path); it.setString(3, id); it.setInt(4, if (static) 1 else 0)
                    it.executeUpdate()
                }
            }
            if (!firstSet) {
                member("sensor.z_orphan")
                member("light.a")
                member("sensor.runtime", static = false)
            }
            member("sensor.other_path", path = "/other-home")
            member("sensor.other_instance", instance = "other-instance")
            db.prepareStatement("INSERT INTO dashboard_entity(instance,path,entity_id,pinned,excluded) VALUES(?,?,?,?,?)").use {
                for ((id, pin, exclude) in listOf(Triple("sensor.excluded_orphan", 0, 1), Triple("sensor.pinned_orphan", 1, 0))) {
                    it.setString(1, instance); it.setString(2, SCOPE); it.setString(3, id)
                    it.setInt(4, pin); it.setInt(5, exclude); it.executeUpdate()
                }
            }
            db.prepareStatement("INSERT INTO app_state(namespace,state_key,value_type,value_text,updated_at,revision) VALUES('config',?,'string',?,12,1)").use {
                val raw = if (firstSet) FIRST_RAW else mapOf("dashboard_entity_overrides" to "sensor.pinned_orphan=pinned")
                for ((key, value) in raw + ("ha_token" to "SECRET_CANARY")) {
                    it.setString(1, key); it.setString(2, value); it.executeUpdate()
                }
            }
            db.prepareStatement("INSERT INTO dashboard_ignored_issue(instance,path,fingerprint,ignored_at) VALUES(?,?,?,13)").use {
                it.setString(1, instance); it.setString(2, ignoredPath); it.setString(3, "0123456789abcdef"); it.executeUpdate()
            }
            if (!firstSet) for (id in listOf("light.a", "sensor.runtime")) {
                db.prepareStatement("INSERT INTO entity(instance,entity_id,first_seen_at,last_seen_at) VALUES(?,?,1,1)").use {
                    it.setString(1, INSTANCE); it.setString(2, id); it.executeUpdate()
                }
            }
        }

        private fun query(db: Connection, sql: String, args: Array<String>): Cursor {
            queries += Query(sql, args.toList())
            if (queryFailure) throw SQLException("fixture query failure")
            val statement = db.prepareStatement(sql)
            try {
                args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                val rows = statement.executeQuery()
                val names = (1..rows.metaData.columnCount).map { rows.metaData.getColumnLabel(it) }
                return Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { proxy, method, parameters ->
                    fun column(): Int = ((parameters!![0] as Int) + 1).also { columnsRead += names[it - 1] }
                    when (method.name) {
                        "moveToFirst", "moveToNext" -> rows.next()
                        "getColumnIndex", "getColumnIndexOrThrow" -> names.indexOf(parameters!![0] as String).also {
                            if (it < 0 && method.name.endsWith("OrThrow")) error("Unknown column ${parameters[0]}")
                        }
                        "getString" -> rows.getString(column())
                        "getLong" -> rows.getLong(column())
                        "getInt" -> rows.getInt(column())
                        "isNull" -> rows.getObject(column()) == null
                        "isClosed" -> rows.isClosed
                        "close" -> {
                            try { rows.close() } finally { statement.close() }
                            cursorCloses.incrementAndGet()
                            afterCursorClose.getAndSet(null)?.invoke()
                            null
                        }
                        "toString" -> "EntityEvidenceJdbcCursor"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === parameters?.get(0)
                        else -> error("Unexpected Cursor operation ${method.name}")
                    }
                } as Cursor
            } catch (failure: Throwable) {
                try { statement.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun assertReceipt(body: JSONObject) {
            assertTrue(body.toString(), body.getBoolean("available"))
            assertEquals(INSTANCE, body.getString("instance"))
            assertEquals(SCOPE, body.getString("path"))
            assertEquals(SOURCE, body.getString("source_json"))
            assertEquals(sha256(SOURCE.toByteArray(Charsets.UTF_8)), body.getString("source_utf8_sha256"))
            val nativeHash = body.getJSONObject("native_config_hash")
            assertEquals(NATIVE_HASH, nativeHash.getString("value"))
            assertEquals("DashboardConfigurationLint.revision/EntityLearningProtocol.canonical+SHA-256-first-8-bytes", nativeHash.getString("algorithm"))
            val ids = body.getJSONArray("static_ids")
            assertEquals(listOf("light.a", "sensor.z_orphan"), (0 until ids.length()).map(ids::getString))
            assertEquals(7, body.getInt("analyzer_policy_version"))
            assertEquals(9L, body.getLong("sync_generation"))
            assertEquals(123L, body.getLong("last_sync_at"))
            val fields = JSONObject(body.toString()).apply { remove("cohort"); remove("custody"); remove("custody_cohort") }
            assertCohort(body.getJSONObject("cohort"), "native-dashboard-evidence-v1", fields)
            for (name in listOf(STORE, MANAGER, EVIDENCE, "io.panelassistant.android.http.EntityRoutes", "io.panelassistant.android.http.PaneldServer")) {
                assertNotNull("production class was not loaded unchanged: $name", copiedClassHashes[name])
            }
        }

        fun assertCohort(cohort: JSONObject, algorithm: String, fields: JSONObject) {
            assertEquals(setOf("algorithm", "sha256"), cohort.keys().asSequence().toSet())
            assertEquals(algorithm, cohort.getString("algorithm"))
            val protocol = loader.loadClass("io.panelassistant.android.dashboard.EntityLearningProtocol")
            val canonical = protocol.getMethod("canonical", Any::class.java).invoke(protocol.getField("INSTANCE").get(null), fields) as String
            assertEquals(sha256(("$algorithm\n" + canonical).toByteArray(Charsets.UTF_8)), cohort.getString("sha256"))
        }

        fun assertConsumedSourceAndIds() {
            assertTrue("source/static columns were not consumed before closing: $columnsRead", columnsRead.containsAll(listOf("source_hex", "ids_hex")))
            assertEquals(1, cursorCloses.get())
        }

        fun assertOneScopedRead(includeCustody: Boolean = false) {
            val expected = listOf(INSTANCE, SCOPE, INSTANCE, SCOPE) + if (includeCustody) listOf(INSTANCE, INSTANCE) else emptyList()
            assertEquals(expected, queries.single().args)
            assertEquals(1, cursorCloses.get())
            assertConsumedSourceAndIds()
        }

        fun resetReads() {
            assertNull(afterCursorClose.get())
            queries.clear()
            cursorCloses.set(0)
            columnsRead.clear()
        }

        fun assertNoInitializationOpeningOrWrites() {
            val initialized = field(manager!!, "initialized") as Boolean
            val helper = loader.loadClass(HELPER)
            val constructors = helper.getField("constructorCalls").getInt(null)
            val opens = helper.getField("openCalls").getInt(null)
            val closes = helper.getField("closeCalls").getInt(null)
            val writes = loader.loadClass(DATABASE).getField("writeCalls").getInt(null)
            assertEquals(initialInitialized, initialized)
            assertEquals(0, constructors)
            assertEquals(0, opens)
            assertEquals(0, closes)
            assertEquals(0, writes)
            println("entity-evidence-manager-boundary=" + JSONObject()
                .put("initialized_before", initialInitialized).put("initialized_after", initialized)
                .put("helper_constructors", constructors).put("helper_opens", opens).put("helper_closes", closes)
                .put("database_writes", writes)
                .put("cursor_closes", cursorCloses.get())
                .put("queries", JSONArray(queries.map { query -> JSONObject()
                    .put("sql_utf8_sha256", sha256(query.sql.toByteArray(Charsets.UTF_8)))
                    .put("args", JSONArray(query.args))
                })))
        }

        private fun compilePlatformAdapters() {
            val sources = listOf(DATABASE to DATABASE_SOURCE, HELPER to HELPER_SOURCE).map { (name, source) ->
                File(directory, name.replace('.', '/') + ".java").apply { parentFile.mkdirs(); writeText(source) }
            }
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "tests require a JDK" }
            compiler.getStandardFileManager(null, null, null).use { manager ->
                val classpath = listOf(Context::class.java, Cursor::class.java)
                    .map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
                check(compiler.getTask(null, manager, null, listOf("-classpath", classpath, "-d", directory.path), null,
                    manager.getJavaFileObjectsFromFiles(sources)).call()) { "could not compile isolated SQLite boundary adapters" }
            }
        }

        override fun close() {
            (renderer as? AutoCloseable)?.close()
            var failure: Throwable? = null
            fun cleanup(block: () -> Unit) {
                try { block() } catch (next: Throwable) {
                    val first = failure
                    if (first == null) failure = next else first.addSuppressed(next)
                }
            }
            afterCursorClose.set(null)
            cleanup { fixture?.let { it.javaClass.getMethod("close").apply { isAccessible = true }.invoke(it) } }
            cleanup { store?.let { it.javaClass.getMethod("close").invoke(it) } }
            cleanup { connection?.close() }
            cleanup { assertFalse("fixture coroutine scope remains active", fixtureScope?.coroutineContext?.get(Job)?.isActive == true) }
            cleanup { fixtureDirectory?.let { assertFalse("fixture directory remains: $it", it.exists()) } }
            cleanup { check(directory.deleteRecursively()) { "Could not remove $directory" } }
            println("entity-evidence-manager-unmodified-classes=" + JSONObject(copiedClassHashes.filterKeys {
                it in setOf(STORE, MANAGER, EVIDENCE, "io.panelassistant.android.http.EntityRoutes", "io.panelassistant.android.http.PaneldServer")
            }))
            failure?.let { throw it }
        }
    }

    private companion object {
        const val PATH = "/api/v1/dashboard/entities/evidence"
        const val INSTANCE = "instance"
        const val SCOPE = "/home-one"
        const val PRIOR_SCOPE = "/prior-home"
        const val ORIGIN = "http://fixture.invalid"
        const val FIRST_UUID = "c1f9195e265f40808e1edc2718c8857c"
        const val SOURCE = " {\"views\":[{\"title\":\"Café ☀\"}]}\n"
        const val DATABASE = "android.database.sqlite.SQLiteDatabase"
        const val HELPER = "android.database.sqlite.SQLiteOpenHelper"
        const val STORE = "io.panelassistant.android.dashboard.EntityCatalogStore"
        const val MANAGER = "io.panelassistant.android.dashboard.EntityLearningManager"
        const val EVIDENCE = "io.panelassistant.android.dashboard.EntityCatalogEvidence"
        val NATIVE_HASH = sha256("{\"views\":[{\"title\":\"Café ☀\"}]}".toByteArray(Charsets.UTF_8)).take(16)
        val FIRST_INSTANCE = sha256("ha-instance:$FIRST_UUID".toByteArray(Charsets.UTF_8)).take(16)
        val FIRST_TARGET = "${FIRST_INSTANCE.length}:$FIRST_INSTANCE$SCOPE"
        val FIRST_RAW = mapOf(
            "dashboard_entity_instance" to FIRST_INSTANCE,
            "dashboard_entity_instance_origin" to ORIGIN,
            "dashboard_entity_instance_uuid" to FIRST_UUID,
            "dashboard_entity_dashboard_path" to SCOPE,
            "dashboard_entity_overrides" to "+sensor.pinned_orphan",
            "dashboard_entity_override_instance" to FIRST_TARGET,
        )
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)
        fun setField(target: Any, name: String, value: Any?) = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.set(target, value)

        fun assertUnavailable(body: JSONObject, reason: String) {
            assertFalse(body.toString(), body.getBoolean("available"))
            assertEquals(reason, body.getString("reason"))
            assertEquals(setOf("available", "reason"), body.keys().asSequence().toSet())
        }

        val DATABASE_SOURCE = """
            package android.database.sqlite;
            import android.database.Cursor;
            import java.util.function.BiFunction;
            import java.util.function.BooleanSupplier;
            public class SQLiteDatabase {
                public interface CursorFactory {}
                public static BiFunction<String,String[],Cursor> reader;
                public static BooleanSupplier open;
                public static int writeCalls;
                public boolean isOpen() { return open.getAsBoolean(); }
                public Cursor rawQuery(String sql, String[] args) { return reader.apply(sql, args); }
                private static void write() { writeCalls++; throw new AssertionError("unexpected database write"); }
                public void execSQL(String sql) { write(); }
                public void execSQL(String sql, Object[] args) { write(); }
                public void beginTransaction() { write(); }
                public void beginTransactionNonExclusive() { write(); }
                public void setTransactionSuccessful() { write(); }
                public void endTransaction() { write(); }
                public int delete(String table, String where, String[] args) { write(); return 0; }
                public void close() { throw new AssertionError("unexpected database close"); }
            }
        """.trimIndent()

        val HELPER_SOURCE = """
            package android.database.sqlite;
            import android.content.Context;
            public abstract class SQLiteOpenHelper {
                public static int constructorCalls;
                public static int openCalls;
                public static int closeCalls;
                public SQLiteOpenHelper(Context context, String name, SQLiteDatabase.CursorFactory factory, int version, android.database.DatabaseErrorHandler handler) {
                    constructorCalls++;
                    throw new AssertionError("unexpected database helper construction");
                }
                private static SQLiteDatabase opened() { openCalls++; throw new AssertionError("unexpected database open"); }
                public SQLiteDatabase getReadableDatabase() { return opened(); }
                public SQLiteDatabase getWritableDatabase() { return opened(); }
                public void setWriteAheadLoggingEnabled(boolean enabled) { opened(); }
                public void onConfigure(SQLiteDatabase db) { opened(); }
                public abstract void onCreate(SQLiteDatabase db);
                public abstract void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion);
                public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) { opened(); }
                public void onOpen(SQLiteDatabase db) {}
                public void close() { closeCalls++; }
            }
        """.trimIndent()
    }
}
