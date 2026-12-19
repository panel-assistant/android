package io.panelassistant.android.http

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.CompanionDataOperationGate
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteDashboardActionContractTest {
    private val own = "io.github.maxlyth.hapaneld"
    private val foreign = "io.homeassistant.companion.android.minimal"

    @Before fun clearBuiltinLatch() = BuiltinDashboard.clearRendererLatch()

    @Test fun dashboardEndpointPreservesAutomaticBuiltinAndExplicitForeignRouting() = testApplication {
        var selection = ""
        var root = FakeRootShell()
        var system = controller(FakeSystemEnv(installed = setOf(foreign), launchers = mapOf(foreign to "$foreign/.Main")), root)
        application {
            routing {
                post("/action") {
                    handleRemoteAction(call.op()) { action ->
                        assertTrue(executeRemoteDashboardAction(
                            action,
                            selection,
                            launch = { system.launchHome(it) },
                            reload = { system.reloadDashboard(it) },
                        ))
                        call.respondText("queued\n", status = HttpStatusCode.Accepted)
                    }
                }
            }
        }

        assertAccepted("dashboard")
        assertEquals("Auto must retain built-in authority", listOf("am start -n $own/io.panelassistant.android.DashboardActivity"), root.ran)

        selection = SystemController.BUILTIN_DASHBOARD
        root = FakeRootShell()
        system = controller(FakeSystemEnv(), root)
        assertAccepted("dashboard")
        assertEquals(listOf("am start -n $own/io.panelassistant.android.DashboardActivity"), root.ran)

        selection = foreign
        root = FakeRootShell()
        system = controller(FakeSystemEnv(installed = setOf(foreign), launchers = mapOf(foreign to "$foreign/.Main")), root)
        assertAccepted("dashboard")
        assertEquals(listOf("am start -n $foreign/.Main"), root.ran)
    }

    @Test fun unavailableAndOperationSuppressedRenderersStayNoOpWithoutRecoverySubstitution() = testApplication {
        var selection = foreign
        var root = FakeRootShell()
        var system = controller(FakeSystemEnv(), root)
        application {
            routing {
                post("/action") {
                    handleRemoteAction(call.op()) { action ->
                        assertTrue(executeRemoteDashboardAction(
                            action,
                            selection,
                            launch = { system.launchHome(it) },
                            reload = { system.reloadDashboard(it) },
                        ))
                        call.respondText("queued\n", status = HttpStatusCode.Accepted)
                    }
                }
            }
        }

        assertAccepted("dashboard")
        assertTrue("an unavailable explicit renderer must not fall back to another target", root.ran.isEmpty())

        root = FakeRootShell()
        system = controller(FakeSystemEnv(installed = setOf(foreign), launchers = mapOf(foreign to "$foreign/.Main")), root)
        CompanionDataOperationGate.acquire(foreign)!!.use {
            assertAccepted("dashboard")
            assertAccepted("reload")
        }
        assertTrue("Companion data ownership must suppress both foreground and reload effects", root.ran.isEmpty())
    }

    @Test fun oneDashboardButtonShowsTheDashboardOrSendsItHomeWhenAlreadyInFront() = testApplication {
        var front = false
        val system = SystemController(FakeSystemEnv(), FakeRootShell(), FakeDaemon(available = false), builtinForeground = { front })
        val ran = mutableListOf<String>()
        application {
            routing {
                post("/action") {
                    handleRemoteAction(call.op()) { action ->
                        assertTrue(executeRemoteDashboardAction(
                            action,
                            SystemController.BUILTIN_DASHBOARD,
                            launch = { ran += "launch" },
                            reload = { ran += "reload" },
                            shown = { system.dashboardState(it) == io.panelassistant.android.control.AppState.FG },
                            home = { ran += "home" },
                        ))
                        call.respondText("queued\n", status = HttpStatusCode.Accepted)
                    }
                }
            }
        }

        assertAccepted("dashboard_or_reload")
        front = true
        assertAccepted("dashboard_or_reload")
        assertEquals("behind something else it is brought forward; in front it is sent home", listOf("launch", "home"), ran)
    }

    private fun controller(env: FakeSystemEnv, root: FakeRootShell) =
        SystemController(env, root, FakeDaemon(available = false), builtinForeground = { false })

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertAccepted(action: String) {
        val response = postAction(action)
        assertEquals(HttpStatusCode.Accepted, response.status)
        assertEquals("queued\n", response.bodyAsText())
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.postAction(action: String) =
        client.post("/action") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("a=$action")
        }
}
