package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityLearningApplied
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.setDashboardEntityFilter
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A card-read lookup scan through the real manager, OAuth refresh and /api/states against a local
 * Home Assistant stand-in: once the owner switches the filter off, the lookup sends no states request,
 * whether the switch lands before dispatch or while authentication refreshes the token.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnknownReadLookupAuthWindowTest {
    private enum class SwitchOff { NEVER, BEFORE_DISPATCH, DURING_AUTH }

    @Test fun aLookupKeptOnFetchesStates() = runAuthWindow(SwitchOff.NEVER)
    @Test fun aLookupSwitchedOffBeforeDispatchSendsNothing() = runAuthWindow(SwitchOff.BEFORE_DISPATCH)
    @Test fun aLookupSwitchedOffDuringTokenRefreshSendsNoStatesRequest() = runAuthWindow(SwitchOff.DURING_AUTH)

    private fun runAuthWindow(switchOff: SwitchOff) = HomeAssistant().use { home ->
        val config = Config(fakePreferences(mapOf(
            "ha_url" to home.origin, "ha_token" to "expired", "ha_refresh_token" to "fixture-refresh-$switchOff",
            "ha_token_expiry" to 1L, "ha_client_id" to "${home.origin}/", "home_dashboard" to PATH,
            "dashboard_entity_filter_enabled" to true, "dashboard_entity_filter_ids" to "light.control",
            "dashboard_entity_learning" to true, "dashboard_entity_learning_applied" to true,
            "dashboard_entity_auto_runtime" to true, "dashboard_entity_auto_static" to true,
        )).instance)
        config.prepareDashboardEntityInstance(home.origin, PATH, "existing-instance")
        home.filterEnabled = { config.dashboardEntityFilterEnabled }

        val scheduler = TestCoroutineScheduler()
        val manager = DashboardRendererRig.allocate(EntityLearningManager::class.java)
        fun field(name: String) = EntityLearningManager::class.java.getDeclaredField(name).apply { isAccessible = true }
        mapOf(
            "config" to config, "effectGeneration" to AtomicLong(9), "initialized" to true, "periodicJob" to Job(),
            "syncMutex" to Mutex(), "scope" to TestScope(StandardTestDispatcher(scheduler)).backgroundScope,
        ).forEach { (name, value) -> field(name).set(manager, value) }

        assertTrue("production manager admitted lookup", manager.syncNow(UNKNOWN_READ_SYNC))
        if (switchOff == SwitchOff.BEFORE_DISPATCH) switchFilterOff(config)
        scheduler.runCurrent()
        if (switchOff != SwitchOff.BEFORE_DISPATCH) {
            assertTrue("real OAuth refresh did not start", home.enteredAuth.await(5, TimeUnit.SECONDS))
            assertEquals("states must start after authentication", 1L, home.statesRequested.count)
        }
        if (switchOff == SwitchOff.DURING_AUTH) switchFilterOff(config)
        home.releaseAuth.countDown()
        val sentStates = home.statesRequested.await(3, TimeUnit.SECONDS)
        (field("syncJob").get(manager) as Job).cancel()

        if (switchOff == SwitchOff.NEVER) {
            assertTrue("positive control", sentStates && home.authenticated && home.enabledAtRequest)
        } else {
            assertFalse("lookup sent authenticated /api/states after the owner switched off filtering", sentStates)
        }
    }

    private fun switchFilterOff(config: Config) {
        val update = EntityFilterProtocol.parseUpdate("""{"enabled":false}""")
        assertTrue("select the no-mode A/B route branch", update.mode == null && update.entityIds == null)
        assertTrue("production config setter", config.setDashboardEntityFilter(checkNotNull(update.enabled), config.dashboardEntityFilterIds))
        assertTrue("off with apply latch", !config.dashboardEntityFilterEnabled && config.dashboardEntityLearningApplied)
    }

    /** Holds the token refresh until [releaseAuth], then refuses /api/states after recording how it was asked. */
    private class HomeAssistant : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val origin = "http://127.0.0.1:${server.localPort}"
        val enteredAuth = CountDownLatch(1)
        val releaseAuth = CountDownLatch(1)
        val statesRequested = CountDownLatch(1)
        @Volatile var filterEnabled: () -> Boolean = { false }
        @Volatile var enabledAtRequest = false
        @Volatile var authenticated = false

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    try {
                        server.accept().use { socket ->
                            val input = socket.getInputStream().buffered()
                            val request = readLine(input)
                            val headers = generateSequence { readLine(input).takeIf(String::isNotEmpty) }
                                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                            input.readNBytes(headers["content-length"]?.toInt() ?: 0)
                            socket.getOutputStream().write(answer(request, headers["authorization"]).toByteArray())
                        }
                    } catch (_: IOException) {
                        // closed at the end of the case
                    }
                }
            }
        }

        private fun answer(request: String, authorization: String?): String {
            if (" /auth/token" in request) {
                enteredAuth.countDown()
                releaseAuth.await(5, TimeUnit.SECONDS)
                val body = """{"access_token":"fresh-fixture-token","expires_in":1800}"""
                return "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            }
            if (" /api/states" in request) {
                enabledAtRequest = filterEnabled()
                authenticated = authorization == "Bearer fresh-fixture-token"
                statesRequested.countDown()
            }
            return "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        }

        private fun readLine(input: InputStream): String =
            generateSequence { input.read().takeIf { it != -1 && it != '\n'.code } }.filter { it != '\r'.code }
                .map { it.toChar() }.joinToString("")

        override fun close() {
            releaseAuth.countDown()
            server.close()
        }
    }

    private companion object {
        const val PATH = "/test-dashboard"
    }
}
