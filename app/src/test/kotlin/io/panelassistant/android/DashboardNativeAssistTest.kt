package io.panelassistant.android

import android.content.ContextWrapper
import android.os.Handler
import android.webkit.ValueCallback
import android.webkit.WebView
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.assist.DashboardAssist
import io.panelassistant.android.assist.VoiceTestTrigger
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.persistence.SqliteStatePreferences
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

/**
 * The dashboard's own Assist button, handed to the panel's voice assistant as the Companion app does: the
 * page is told the panel hosts Assist wherever a voice turn can run, its button press reaches the panel only
 * from the live document, and a change in what the panel can take rebuilds a page built on the old answer.
 */
class DashboardNativeAssistTest {
    @After fun release() = DashboardAssist.reset()

    // ---- the service's answer ---------------------------------------------------------------------

    @Test fun nothingIsOfferedOrStartedUntilTheVoiceServiceServesIt() {
        assertFalse(DashboardAssist.offered())
        assertTrue(DashboardAssist.press(null) is VoiceTestTrigger.Result.Unavailable)
    }

    @Test fun theServiceDecidesWhatIsOfferedAndEveryPressReachesIt() {
        var offered = true
        var presses = 0
        var changes = 0
        val listening = DashboardAssist.onChange { changes++ }
        DashboardAssist.serveWith({ offered }) { presses++; VoiceTestTrigger.Result.Refused("busy") }
        assertTrue(DashboardAssist.offered())
        assertEquals(VoiceTestTrigger.Result.Refused("busy"), DashboardAssist.press(DashboardAssist.LAST_USED))
        assertEquals(1, presses)
        offered = false
        assertFalse(DashboardAssist.offered())
        DashboardAssist.reset()
        assertFalse(DashboardAssist.offered())
        assertTrue("withdrawn: a press starts nothing", DashboardAssist.press(null) is VoiceTestTrigger.Result.Unavailable)
        assertEquals("serving and withdrawing both tell the dashboard", 2, changes)
        listening.close()
        DashboardAssist.changed()
        assertEquals(2, changes)
    }

    @Test fun aFailingPredicateOrStarterNeverEscapes() {
        DashboardAssist.serveWith({ error("settings unreadable") }) { error("microphone gone") }
        assertFalse(DashboardAssist.offered())
        assertTrue(DashboardAssist.press(null) is VoiceTestTrigger.Result.Unavailable)
    }

    /**
     * Every way Home Assistant's frontend (46204a195554) presses Assist, as the page sends it. Each that leaves the
     * assistant to the panel uses the existing choice. Each named choice reaches the voice service as sent.
     * A wall panel listens even when a card's default asks to type.
     */
    @Test fun everyFrontendPressListensOnTheRequestedOrPanelsOwnAssistant() {
        val callers = linkedMapOf(
            "toolbar button" to """{"pipeline_id":"last_used","start_listening":true}""",
            "keyboard shortcut a" to """{"pipeline_id":"last_used","start_listening":true}""",
            "to-do list menu" to """{"pipeline_id":"last_used","start_listening":true}""",
            "card Assist action, defaults" to """{"pipeline_id":"last_used","start_listening":false}""",
            "card Assist action, names preferred" to """{"pipeline_id":"preferred","start_listening":false}""",
            "card Assist action, names the preferred pipeline by id" to """{"pipeline_id":"p-preferred","start_listening":false}""",
            "card Assist action, names another pipeline" to """{"pipeline_id":"p-kitchen","start_listening":true}""",
            "voice assistant settings, names one to try" to """{"pipeline_id":"p-kitchen","start_listening":true}""",
            "quick bar prompt" to """{"pipeline_id":"last_used","start_listening":false}""",
            "no payload" to null,
        )
        val listened = mutableListOf<String?>()
        DashboardAssist.serveWith({ true }) { pipelineId -> listened += pipelineId; VoiceTestTrigger.Result.Accepted }
        val outcome = callers.mapValues { (_, payload) ->
            val raw = """{"type":"assist/show"${payload?.let { ",\"payload\":$it" } ?: ""}}"""
            val show = ExternalBusProtocol.parse(raw) as ExternalBusProtocol.Incoming.AssistShow
            DashboardAssist.press(show.pipelineId)
        }
        assertEquals(callers.keys.associateWith { VoiceTestTrigger.Result.Accepted }, outcome)
        assertEquals(listOf(null, null, null, null, "preferred", "p-preferred", "p-kitchen", "p-kitchen", null, null), listened)
    }

    @Test fun thePanelTakesTheButtonOnlyWhereATurnCanRun() {
        val present = io.panelassistant.android.audio.MicrophonePresence.UNPROVEN
        fun status(check: io.panelassistant.android.audio.MicrophoneCheck, presence: io.panelassistant.android.audio.MicrophonePresence = present, muted: Boolean = false) =
            io.panelassistant.android.audio.MicrophoneStatus(presence, check, muted = muted)
        val table = io.panelassistant.android.audio.MicrophoneCheck.entries.associateWith { check ->
            DashboardAssist.takesButton(true, status(check))
        }
        assertEquals("a microphone found dead keeps Home Assistant's own dialog", mapOf(
            io.panelassistant.android.audio.MicrophoneCheck.SILENT to false,
            io.panelassistant.android.audio.MicrophoneCheck.NO_AUDIO to false,
        ), table.filterValues { !it })
        assertFalse("voice off", DashboardAssist.takesButton(false, status(io.panelassistant.android.audio.MicrophoneCheck.PASSED)))
        assertFalse("no microphone", DashboardAssist.takesButton(true, status(io.panelassistant.android.audio.MicrophoneCheck.NOT_RUN, io.panelassistant.android.audio.MicrophonePresence.ABSENT)))
        assertTrue("muted is a press that says so, not a lost button", DashboardAssist.takesButton(true, status(io.panelassistant.android.audio.MicrophoneCheck.PASSED, muted = true)))
    }

    @Test fun onlyAPressThatStartedOrJoinedATurnShowsNothingMore() {
        assertEquals(null, DashboardAssist.notice(VoiceTestTrigger.Result.Accepted))
        assertEquals("the running turn's overlay is on screen", null,
            DashboardAssist.notice(VoiceTestTrigger.Result.Refused(io.panelassistant.android.assist.VoiceAssistantCoordinator.BUSY_REASON)))
        assertEquals(R.string.dashboard_assist_cannot_choose_assistant,
            DashboardAssist.notice(VoiceTestTrigger.Result.Refused(DashboardAssist.OTHER_ASSISTANT_REASON)))
        assertEquals(R.string.dashboard_assist_muted,
            DashboardAssist.notice(VoiceTestTrigger.Result.Unavailable(io.panelassistant.android.assist.VoiceAssistantCoordinator.MUTED_REASON)))
        assertEquals(R.string.dashboard_assist_page_using_microphone,
            DashboardAssist.notice(VoiceTestTrigger.Result.Refused(io.panelassistant.android.assist.VoiceAssistantCoordinator.PAGE_REASON)))
        listOf(
            VoiceTestTrigger.Result.Refused("the voice assistant is not listening"),
            VoiceTestTrigger.Result.Unavailable("the voice assistant is not running"),
        ).forEach { assertEquals("$it says so", R.string.dashboard_assist_not_started, DashboardAssist.notice(it)) }
    }

    // ---- the frontend bus -------------------------------------------------------------------------

    private class ScriptRecordingWebView : SystemDashboardSurface(ContextWrapper(null)) {
        val scripts = mutableListOf<String>()
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) { scripts += script }
    }

    private inner class Bridge(
        val takesAssist: Boolean,
        val config: Config = Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance),
    ) {
        val page = ScriptRecordingWebView()
        val pressed = mutableListOf<ExternalBusProtocol.Incoming.AssistShow>()
        var settingsOpened = 0
        val bridge = DashboardFrontendBridge(
            DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job() + Dispatchers.Unconfined),
            object : DashboardFrontendBridge.Host {
                override fun rendererCurrent(generation: Long) = generation == 1L
                override fun routeCurrent() = true
                override fun currentWeb() = page
                override fun frontendConnected() = true
                override fun entityFilterLease() = null
                override fun onConnectionStatus(
                    event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session,
                ) = Unit
                override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) = Unit
                override fun onAuthRejected(generation: Long) = Unit
                override fun openConfigScreen() = Unit
                override fun nativeAssist() = takesAssist
                override fun hasVoiceSettings() = DashboardAssist.hasMicrophone()
                override fun openVoiceSettings() { settingsOpened++ }
                override fun showAssist(request: ExternalBusProtocol.Incoming.AssistShow) { pressed += request }
            },
        )
        val session: ExternalBusController.Session = run {
            bridge.openDocumentForCreate(config, 1L)
            bridge.session!!
        }

        fun deliver(raw: String, generation: Long = 1L, to: ExternalBusController.Session = session) {
            DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleExternalBus" }
                .apply { isAccessible = true }.invoke(bridge, ExternalBusProtocol.parse(raw), generation, to)
        }
    }

    @Test fun turningNotificationsOffClearsTheCurrentPageWithoutReplacingItsSession() {
        val file = kotlin.io.path.createTempFile().toFile()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val config = Config(SqliteStatePreferences(JdbcStatePersistence(file), writer))
            val setting = SettingsRegistry.spec("notifications_enabled")!!
            assertTrue(config.commitRaw(setting, "true"))
            val b = Bridge(false, config)
            assertTrue(config.commitRaw(setting, "false"))
            assertTrue(config.commitRaw(setting, "true"))
            assertEquals(listOf("window.__panelNotifications && window.__panelNotifications.clear()"), b.page.scripts)
            assertTrue(b.bridge.current(1L, b.session))
            b.bridge.teardown()
            assertTrue(config.commitRaw(setting, "false"))
            assertEquals(1, b.page.scripts.size)
        } finally {
            writer.shutdownNow()
            file.delete()
        }
    }

    @Test fun thePageIsToldWhatItsBuildDecided() {
        for (takes in listOf(true, false)) {
            val b = Bridge(takes)
            b.deliver("""{"id":4,"type":"config/get"}""")
            assertEquals(1, b.page.scripts.size)
            assertTrue(b.page.scripts.single(), b.page.scripts.single().contains("\"hasAssist\":$takes"))
        }
    }

    @Test fun homeAssistantsVoicePageLinksToThePanelsVoiceSettingsWhereItHasAMicrophone() {
        for (microphone in listOf(true, false)) {
            DashboardAssist.serveWith({ false }, hasMicrophone = { microphone }) { VoiceTestTrigger.Result.Accepted }
            val b = Bridge(takesAssist = false)
            b.deliver("""{"id":4,"type":"config/get"}""")
            assertTrue(b.page.scripts.single(), b.page.scripts.single().contains("\"hasAssistSettings\":$microphone"))
        }
    }

    @Test fun theVoicePagesButtonOpensThePanelsVoiceSettings() {
        val b = Bridge(takesAssist = false)
        b.deliver("""{"type":"assist/settings"}""")
        assertEquals(1, b.settingsOpened)
        b.deliver("""{"type":"assist/settings"}""", generation = 2L)
        assertEquals("a retired page opens nothing", 1, b.settingsOpened)
    }

    @Test fun onlyTheLiveDocumentCanPressTheButton() {
        val b = Bridge(takesAssist = true)
        b.deliver("""{"id":4,"type":"config/get"}""")
        b.deliver("""{"type":"assist/show","payload":{"pipeline_id":"preferred","start_listening":true}}""")
        assertEquals(listOf(ExternalBusProtocol.Incoming.AssistShow("preferred", true)), b.pressed)
        b.deliver("""{"type":"assist/show"}""", generation = 2L)
        // Model the listener already attached to this surface when the pacer reloads it.
        DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView")
            .apply { isAccessible = true }.set(b.bridge, b.page)
        val next = b.bridge.beginDocument(b.page, b.config, 1L)
        b.deliver("""{"type":"assist/show"}""")
        b.deliver("""{"type":"assist/show"}""", to = next)
        assertEquals("neither the retired page nor a page awaiting config can press", 1, b.pressed.size)
        b.deliver("""{"id":5,"type":"config/get"}""", to = next)
        b.deliver("""{"type":"assist/show"}""", to = next)
        assertEquals(2, b.pressed.size)
    }

    @Test fun aPageNotToldThePanelTakesTheButtonCannotPressIt() {
        val b = Bridge(takesAssist = false)
        b.deliver("""{"id":4,"type":"config/get"}""")
        b.deliver("""{"type":"assist/show","payload":{"start_listening":true}}""")
        assertEquals(emptyList<ExternalBusProtocol.Incoming.AssistShow>(), b.pressed)
    }

    // ---- the renderer ------------------------------------------------------------------------------

    private var rig: DashboardRendererRig? = null
    private var builds = 0

    @After fun closeRig() { rig?.close() }

    /** A connected dashboard whose page was told [built]; entity filtering on or off. */
    private fun connected(built: Boolean, filtering: Boolean): Pair<DashboardRendererRig, RecordingWebView> {
        val r = DashboardRendererRig(
            DashboardRendererRig.SIGNED_IN + mapOf(
                "dashboard_entity_learning" to filtering,
                "device_local_setup_ever_completed" to true,
            ),
            entityGateScope = CoroutineScope(object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) { builds++ }
            }),
        )
        rig = r
        val page = RecordingWebView("$HA/lovelace/0")
        r.show(page)
        r.admitted()
        r.set("builtAuthOwner", r.config.haAuthSnapshot().stableOwner())
        r.set("dashboardThemePolicy", r.config.dashboardTheme)
        r.set("dashboardNativeAssist", built)
        r.phase = RendererPhase.CONNECTED
        page.calls.clear()
        return r to page
    }

    private fun DashboardRendererRig.reconcile() { runCatching { relaunch(null) } }

    @Test fun takingTheButtonRefreshesTheDocumentOnceOnTheConnectedSurface() {
        for (filtering in listOf(false, true)) {
            val (r, page) = connected(built = false, filtering = filtering)
            DashboardAssist.serveWith({ true }) { VoiceTestTrigger.Result.Accepted }
            r.relaunch(null)
            assertEquals("filtering=$filtering: ${page.calls}", listOf("reload", "countCards", "resumeTimers"), page.calls)
            assertEquals(RendererPhase.LOADING, r.phase)
            r.relaunch(null)
            assertEquals("no second refresh during the handshake", listOf("reload", "countCards", "resumeTimers"), page.calls)
            r.close(); rig = null
            DashboardAssist.reset()
        }
    }

    /** What the activity itself answers a page that asks whether the panel hosts its Assist button. */
    private fun DashboardRendererRig.pageIsOfferedAssist(): Boolean =
        (Class.forName("io.panelassistant.android.DashboardActivity\$bridge\$1").declaredConstructors.single()
            .apply { isAccessible = true }.newInstance(activity) as DashboardFrontendBridge.Host).nativeAssist()

    @Test fun switchingVoiceOffRefreshesTheDocumentOnceAndGivesTheButtonBack() {
        for (filtering in listOf(false, true)) {
            val (r, page) = connected(built = true, filtering = filtering)
            assertTrue(r.pageIsOfferedAssist())
            DashboardAssist.serveWith({ false }) { VoiceTestTrigger.Result.Accepted }
            r.relaunch(null)
            assertEquals("filtering=$filtering: ${page.calls}", listOf("reload", "countCards", "resumeTimers"), page.calls)
            assertEquals(RendererPhase.LOADING, r.phase)
            assertFalse("the reloaded page keeps Home Assistant's own dialog", r.pageIsOfferedAssist())
            r.relaunch(null)
            assertEquals("no second refresh during the handshake", listOf("reload", "countCards", "resumeTimers"), page.calls)
            r.close(); rig = null
            DashboardAssist.reset()
        }
    }

    @Test fun switchingVoiceOffStillReplacesAPageInFullScreenOrWithASecondChange() {
        val seconds = mapOf<String, (DashboardRendererRig) -> Unit>(
            "full screen" to { it.set("customView", DashboardRendererRig.allocate(android.view.View::class.java)) },
            "a page that used the microphone" to {
                it.set("pageMicrophoneOwner", DashboardRendererRig.allocate(DashboardPageMicrophone::class.java))
            },
            "theme policy" to { it.set("dashboardThemePolicy", "an earlier policy") },
        )
        for ((why, arrange) in seconds) {
            val (r, page) = connected(built = true, filtering = false)
            arrange(r)
            DashboardAssist.reset()
            r.reconcile()
            assertEquals("$why: ${page.calls}", 0, page.calls.count { it == "reload" })
            // Ending a page's recording needs a real audio session, so that teardown stops before the page goes.
            if (why != "a page that used the microphone") assertEquals("$why: ${page.calls}", 1, page.calls.count { it == "destroy" })
            r.close(); rig = null
        }
    }

    @Test fun anUnchangedAnswerKeepsThePage() {
        val (r, page) = connected(built = true, filtering = false)
        DashboardAssist.serveWith({ true }) { VoiceTestTrigger.Result.Accepted }
        r.relaunch(null) // nothing to rebuild, so nothing to fail building
        assertEquals(emptyList<String>(), page.calls.filter { it == "destroy" || it == "reload" || it.startsWith("loadUrl ") })
    }

    // ---- a cold start, before the voice service can answer ----------------------------------------

    /** The process has just started: nothing has served or withdrawn the button yet. */
    private fun coldProcess() = DashboardAssist::class.java.getDeclaredField("available").run { isAccessible = true; set(DashboardAssist, null) }

    @Test fun aColdStartBuildsItsFirstPageOnTheAnswerTheServiceLastGave() {
        val (r, page) = connected(built = true, filtering = false)
        r.config.commitVoiceEnabled(true)
        DashboardAssist.serveWith({ true }) { VoiceTestTrigger.Result.Accepted }
        r.call("rememberAssistAnswer")
        coldProcess()
        r.relaunch(null)
        assertEquals("waiting for the service loads nothing again", emptyList<String>(), page.calls.filter { it == "destroy" || it == "reload" })
        r.config.commitVoiceEnabled(false)
        assertFalse("voice switched off is never offered from memory", DashboardAssist.offered(r.config::dashboardAssistRemembered))
    }

    @Test fun aServiceThatRefusesIsRememberedAndAWithdrawnOneIsNot() {
        val (r, _) = connected(built = true, filtering = false)
        r.config.commitVoiceEnabled(true)
        DashboardAssist.serveWith({ true }) { VoiceTestTrigger.Result.Accepted }
        r.call("rememberAssistAnswer")
        DashboardAssist.reset()
        r.call("rememberAssistAnswer")
        assertTrue("stopping the service says nothing about the next start", r.config.dashboardAssistRemembered)
        DashboardAssist.serveWith({ false }) { VoiceTestTrigger.Result.Accepted }
        r.call("rememberAssistAnswer")
        assertFalse(r.config.dashboardAssistRemembered)
    }
}
