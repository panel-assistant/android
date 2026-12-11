package io.panelassistant.android

import io.panelassistant.android.dashboard.AutoScopeVerification
import io.panelassistant.android.dashboard.readHomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import io.panelassistant.android.panelassistant.PanelAssistantSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CentralOnlyAcceptedIdentityTest {
    private val uuid = "1".repeat(32)
    private val hello = PanelAssistantSession(
        protocol = 5, token = "session", capabilities = listOf("entity_filter"), integrationVersion = "1.1.0",
        connection = HaConnectionAdvertisement(uuid, "2".repeat(32), emptyList()), entryId = "entry",
    )

    private fun fixture(extra: Map<String, Any> = emptyMap()) = fakePreferences(mapOf(
        "ha_url" to "http://192.0.2.10:8123", "ha_token" to "fixture",
        "home_dashboard" to "/test-floor/view", "dashboard_entity_learning" to true,
    ) + extra)

    private fun bind(config: Config, accepted: PanelAssistantSession = hello, current: ((() -> Unit) -> Unit)? = { it() }) =
        bindAcceptedHello(config, HaConnectionRoutes.current(config), accepted, whileFilterSessionCurrent = current) { emptyList() }

    @Test fun firstGrantedSessionSuppliesActualInstanceAndExplicitDashboardWithoutAFilter() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        assertTrue(bind(config))
        val reloaded = Config(prefs.instance)
        assertEquals(uuid, reloaded.dashboardEntityInstanceUuid)
        assertEquals(EntityLearningProtocol.hash("ha-instance:$uuid"), reloaded.dashboardEntityInstanceKey)
        assertEquals("/test-floor", reloaded.dashboardEntityDashboardPath)
        assertTrue(reloaded.canAcceptFirstServedEntityFilter(reloaded.dashboardEntityTargetKey))
        assertTrue(reloaded.dashboardEntityFilterIds.isEmpty())
        assertFalse(reloaded.dashboardEntityServerManaged)
        assertFalse(reloaded.dashboardEntityFilterEnabled)
    }

    @Test fun anExplicitHomeChosenAfterHelloGetsAnAuthenticatedFirstFilterTarget() {
        val prefs = fixture(mapOf("home_dashboard" to "/"))
        val config = Config(prefs.instance)
        assertTrue(bind(config))
        assertEquals("", config.dashboardEntityInstanceUuid)
        val identity = io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity(
            did = "0".repeat(64), appVersion = "1.1.0", appVersionCode = 100, httpPort = 8888,
        )
        val automatic = config.panelAssistantTransportDemand(identity)
        var last = automatic
        var newHellos = 0
        val listener = serviceConfigurationListener(reconfigure = { keys ->
            if (configOwnerRefreshPlan(keys).panelAssistantTransport) {
                val wanted = config.panelAssistantTransportDemand(identity)
                if (last != wanted) {
                    newHellos++
                    last = wanted
                    assertTrue(bind(config))
                }
            }
        }) { error("unexpected voice refresh") }
        fun choose(home: String) {
            config.setHomeDashboard(home)
            listener.onSharedPreferenceChanged(prefs.instance, "home_dashboard")
        }
        choose("/test-floor/first")
        if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
            assertEquals(1, newHellos)
            assertEquals(uuid, config.dashboardEntityInstanceUuid)
            assertEquals("/test-floor", config.dashboardEntityDashboardPath)
            assertTrue(config.canAcceptFirstServedEntityFilter(config.dashboardEntityTargetKey))
        } else {
            assertEquals(0, newHellos)
            assertEquals("", config.dashboardEntityInstanceUuid)
        }
        choose("/test-floor/other-view")
        assertEquals(if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) 1 else 0, newHellos)
    }

    @Test fun onlyAGrantedCurrentAcceptedSessionCanBindTheTarget() {
        for (session in listOf(hello.copy(connection = null), hello.copy(entryId = null), hello.copy(capabilities = emptyList()))) {
            val config = Config(fixture().instance)
            assertTrue(bind(config, session))
            assertEquals("", config.dashboardEntityInstanceUuid)
        }
        val config = Config(fixture().instance)
        assertTrue(bind(config, current = null))
        assertTrue(bind(config, current = {}))
        assertEquals("", config.dashboardEntityInstanceUuid)
        assertTrue(bind(config, hello.copy(entryId = "different")))
        assertEquals("", config.dashboardEntityInstanceUuid)
        assertFalse(bind(config, hello.copy(connection = hello.connection!!.copy(userId = "3".repeat(32)))))
    }

    @Test fun staleRouteAndChangedHomeCannotAuthorizeAnOldHello() {
        for (changeHome in listOf(false, true)) {
            val prefs = fixture()
            val config = Config(prefs.instance)
            assertTrue(bind(config) { action ->
                if (changeHome) prefs.values["home_dashboard"] = "/other"
                else prefs.values[HaConnectionRoutes.EPOCH_KEY] = config.haRouteEpoch() + 1
                action()
            })
            assertEquals("", config.dashboardEntityInstanceUuid)
        }
    }

    @Test fun autoUnresolvedAndExistingLocalSettingsAreNeverClaimedAsFresh() {
        for (extra in listOf(
            mapOf("home_dashboard" to "/"), mapOf("dashboard_entity_filter_ids" to "light.saved"),
            mapOf("dashboard_entity_filter_enabled" to true), mapOf("dashboard_entity_learning" to false),
            mapOf("dashboard_entity_instance" to EntityLearningProtocol.hash("http://192.0.2.10:8123"),
                "dashboard_entity_instance_origin" to "http://192.0.2.10:8123", "dashboard_entity_dashboard_path" to "/test-floor"),
            mapOf("dashboard_entity_overrides" to "-light.saved"), mapOf("dashboard_entity_instance_uuid" to "3".repeat(32)),
        )) {
            val config = Config(fixture(extra).instance)
            val saved = config.dashboardEntityBackupState()
            assertTrue(bind(config))
            assertEquals(saved, config.dashboardEntityBackupState())
        }
    }

    @Test fun aFreshAccountWithIndependentAddPreferencesCanReceiveItsFirstSet() {
        for (key in listOf("dashboard_entity_auto_static", "dashboard_entity_auto_runtime")) {
            val config = Config(fixture(mapOf(key to false)).instance)
            assertTrue(bind(config))
            assertTrue(config.canAcceptFirstServedEntityFilter(config.dashboardEntityTargetKey))
            assertFalse(if (key.endsWith("static")) config.dashboardEntityAutoStatic else config.dashboardEntityAutoRuntime)
        }
    }

    private suspend fun liveHome(config: Config, path: String, user: String = hello.connection!!.userId,
                                 after: () -> Unit = {}): ResolvedFilterHome? =
        resolveAcceptedFilterHome(config, HaConnectionRoutes.current(config), hello, { it() }) { home, current ->
            readHomeDashboardResolution({ cmd ->
                check(current())
                val result: Any = when (cmd.getString("type")) {
                    "auth/current_user" -> JSONObject().put("id", user)
                    "get_panels" -> JSONObject()
                    "lovelace/dashboards/list" -> JSONArray().put(JSONObject().put("url_path", path).put("title", path))
                    "frontend/get_user_data" -> JSONObject().put("value", JSONObject().put("default_panel", path))
                    else -> error("unexpected Core request")
                }
                JSONObject().put("result", result)
            }, home, hello.connection!!.userId).also { after() }
        }

    private fun completeHello(config: Config, resolved: ResolvedFilterHome?) = bindAcceptedHello(
        config, HaConnectionRoutes.current(config), hello, whileFilterSessionCurrent = { it() }, resolvedFilterHome = resolved,
    ) { emptyList() }

    @Test fun grantedAutoUsesCurrentAuthenticatedDashboardRegardlessOfLaunchCacheOrRendererOrder() = runTest {
        for (rendererFirst in listOf(false, true)) {
            val config = Config(fixture(mapOf("home_dashboard" to "")).instance)
            assertTrue(config.setHomeDashboardLaunchPathIfOwned(config.homeDashboardLaunchOwner(), "/stale"))
            if (rendererFirst) AutoScopeVerification.rendererResolved(config, "/first")
            assertTrue(completeHello(config, liveHome(config, "first")))
            assertEquals("/first", config.dashboardEntityDashboardPath)
            assertEquals(uuid, config.dashboardEntityInstanceUuid)
            assertTrue(AutoScopeVerification.centralHomeVerified(config))
            assertEquals("/stale", config.cachedHomeDashboardLaunchPath())
            assertEquals(!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY, config.canOpenCentralAutoHome(config.cachedHomeDashboardLaunchPath()))
            assertEquals(!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY, config.canOpenCentralAutoHome("/stale/view"))
            assertTrue(config.canOpenCentralAutoHome("/first/view"))
            AutoScopeVerification.rendererResolved(config, "/first")
            assertTrue(AutoScopeVerification.centralHomeVerified(config))
            AutoScopeVerification.rendererResolved(config, "/second")
            assertFalse(AutoScopeVerification.centralHomeVerified(config))
            assertTrue(config.setHomeDashboardLaunchPathIfOwned(config.homeDashboardLaunchOwner(), "/second"))
            if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                var wakes = 0
                serviceConfigurationListener({ keys ->
                    if (configOwnerRefreshPlan(keys).panelAssistantTransport) wakes++
                }) { error("unexpected voice change") }.onSharedPreferenceChanged(config.prefs, "dashboard_launch_path")
                assertEquals(1, wakes)
            }
            assertTrue(completeHello(config, liveHome(config, "second")))
            assertEquals("/second", config.dashboardEntityDashboardPath)
            assertTrue(AutoScopeVerification.centralHomeVerified(config))
        }
    }

    @Test fun supersededAutoReadAndCachedOrMissingAnswersCannotBind() = runTest {
        val config = Config(fixture(mapOf("home_dashboard" to "/")).instance)
        val old = liveHome(config, "first")
        AutoScopeVerification.rendererResolved(config, "/other")
        assertTrue(completeHello(config, old))
        assertEquals("", config.dashboardEntityInstanceUuid)
        assertTrue(liveHome(config, "first") { config.setHomeDashboard("/explicit") } == null)
        config.setHomeDashboard("/")
        for (answer in listOf(null, EntityLearningProtocol.HomeDashboardResolution(
            "/stale", EntityLearningProtocol.HomeDashboardSource.CACHED))) {
            val rejected = resolveAcceptedFilterHome(config, HaConnectionRoutes.current(config), hello, { it() }) { _, _ -> answer }
            assertTrue(rejected == null)
            assertTrue(completeHello(config, rejected))
            assertEquals("", config.dashboardEntityInstanceUuid)
        }
        assertTrue(runCatching { liveHome(config, "wrong-user", user = "3".repeat(32)) }.isFailure)
    }
}
