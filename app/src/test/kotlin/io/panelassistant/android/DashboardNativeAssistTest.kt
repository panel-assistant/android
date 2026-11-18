package io.panelassistant.android

import android.content.ContextWrapper
import android.os.Handler
import android.webkit.ValueCallback
import android.webkit.WebView
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.assist.DashboardAssist
import io.panelassistant.android.assist.VoiceTestTrigger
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

    private val panelsOwn = { DashboardAssist.Turn(pipeline = null, preferred = "p-preferred") }

    @Test fun theServiceDecidesWhatIsOfferedAndEveryPressReachesIt() {
        var offered = true
        var presses = 0
        var changes = 0
        val listening = DashboardAssist.onChange { changes++ }
        DashboardAssist.serveWith({ offered }, panelsOwn) { presses++; VoiceTestTrigger.Result.Refused("busy") }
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

    @Test fun aFailingPredicateResolverOrStarterNeverEscapes() {
        DashboardAssist.serveWith({ error("settings unreadable") }, panelsOwn) { error("microphone gone") }
        assertFalse(DashboardAssist.offered())
        assertTrue(DashboardAssist.press(null) is VoiceTestTrigger.Result.Unavailable)
        DashboardAssist.serveWith({ true }, { error("facts unreadable") }) { VoiceTestTrigger.Result.Accepted }
        assertTrue(DashboardAssist.press("p-kitchen") is VoiceTestTrigger.Result.Unavailable)
    }

    /**
     * Every way Home Assistant's frontend (46204a195554) presses Assist, as the page sends it, against a panel
     * whose turn runs the preferred assistant. Each listens, a card's default that asks not to included: a panel is
     * not typed on. The quick bar's typed prompt is already dropped by the frontend.
     */
    @Test fun everyFrontendPressListensOnThePanelsOwnAssistantOrSaysWhyNot() {
        val callers = linkedMapOf(
            "toolbar button" to """{"pipeline_id":"last_used","start_listening":true}""",
            "keyboard shortcut a" to """{"pipeline_id":"last_used","start_listening":true}""",
            "to-do list menu" to """{"pipeline_id":"last_used","start_listening":true}""",
            "card Assist action, defaults" to """{"pipeline_id":"last_used","start_listening":false}""",
            "card Assist action, preferred" to """{"pipeline_id":"preferred","start_listening":false}""",
            "card Assist action, the preferred pipeline by id" to """{"pipeline_id":"p-preferred","start_listening":false}""",
            "card Assist action, another pipeline" to """{"pipeline_id":"p-kitchen","start_listening":true}""",
            "voice assistant settings, try another" to """{"pipeline_id":"p-kitchen","start_listening":true}""",
            "quick bar prompt" to """{"pipeline_id":"last_used","start_listening":false}""",
            "no payload" to null,
        )
        var listened = 0
        DashboardAssist.serveWith({ true }, panelsOwn) { listened++; VoiceTestTrigger.Result.Accepted }
        val outcome = callers.mapValues { (_, payload) ->
            val raw = """{"type":"assist/show"${payload?.let { ",\"payload\":$it" } ?: ""}}"""
            val show = ExternalBusProtocol.parse(raw) as ExternalBusProtocol.Incoming.AssistShow
            DashboardAssist.press(show.pipelineId)
        }
        val declined = VoiceTestTrigger.Result.Refused(DashboardAssist.OTHER_ASSISTANT_REASON)
        assertEquals(
            callers.keys.associateWith { if (it.contains("another")) declined else VoiceTestTrigger.Result.Accepted },
            outcome,
        )
        assertEquals("a declined press never touches the microphone", callers.size - 2, listened)
    }

    @Test fun aPressFindsTheAssistantPanelAssistantRunsForATurn() {
        val catalog = io.panelassistant.android.assist.AssistPipelineCatalog(
            listOf("p-preferred", "p-kitchen", "p-office").map { io.panelassistant.android.assist.AssistPipeline(it, it) },
            preferredId = "p-preferred",
        )
        val pipelines = mapOf("hey_jarvis" to "p-kitchen", "okay_nabu" to "", "alexa" to "p-gone", "hey_mycroft" to "p-preferred")
        fun turn(vararg active: String, known: io.panelassistant.android.assist.AssistPipelineCatalog? = catalog) =
            DashboardAssist.turnOf(active.toList(), pipelines, known)
        assertEquals("the first active wake word's", DashboardAssist.Turn("p-kitchen", "p-preferred"), turn("hey_jarvis", "okay_nabu"))
        assertEquals("a blank pipeline is the preferred one", DashboardAssist.Turn(null, "p-preferred"), turn("okay_nabu", "hey_jarvis"))
        assertEquals("a pipeline gone from the catalogue is the preferred one", DashboardAssist.Turn(null, "p-preferred"), turn("alexa"))
        assertEquals("the preferred one named by id", DashboardAssist.Turn(null, "p-preferred"), turn("hey_mycroft"))
        assertEquals("no wake word armed", DashboardAssist.Turn(null, "p-preferred"), turn())
        assertEquals("no catalogue: the name is unverified", DashboardAssist.Turn("p-gone", null, known = false), turn("alexa", known = null))
        assertEquals(DashboardAssist.Turn(null, null, known = false), turn("okay_nabu", known = null))
    }

    @Test fun onlyThePipelineATurnRunsAnswersAPressThatNamesOne() {
        val kitchen = DashboardAssist.Turn("p-kitchen", "p-preferred")
        val preferred = DashboardAssist.Turn(null, "p-preferred")
        val unknown = DashboardAssist.Turn(null, null, known = false)
        // A wake word names a pipeline that may since have been deleted: Panel Assistant would run the preferred one.
        val unverified = DashboardAssist.Turn("p-gone", null, known = false)
        val table = listOf(
            Triple(null, kitchen, true), Triple("", kitchen, true), Triple("last_used", kitchen, true),
            Triple("p-kitchen", kitchen, true), Triple("preferred", kitchen, false), Triple("p-preferred", kitchen, false),
            Triple("preferred", preferred, true), Triple("p-preferred", preferred, true), Triple("p-kitchen", preferred, false),
            Triple("last_used", unknown, true), Triple("preferred", unknown, true),
            Triple("p-preferred", unknown, false), Triple("p-kitchen", unknown, false),
            Triple("last_used", unverified, true), Triple("p-gone", unverified, false), Triple("preferred", unverified, false),
        )
        table.forEach { (asked, turn, runs) -> assertEquals("$asked on $turn", runs, DashboardAssist.runs(asked, turn)) }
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
        assertEquals(R.string.dashboard_assist_other_assistant,
            DashboardAssist.notice(VoiceTestTrigger.Result.Refused(DashboardAssist.OTHER_ASSISTANT_REASON)))
        listOf(
            VoiceTestTrigger.Result.Refused(io.panelassistant.android.assist.VoiceAssistantCoordinator.MUTED_REASON),
            VoiceTestTrigger.Result.Refused(io.panelassistant.android.assist.VoiceAssistantCoordinator.PAGE_REASON),
            VoiceTestTrigger.Result.Refused("the voice assistant is not listening"),
            VoiceTestTrigger.Result.Unavailable("the voice assistant is not running"),
        ).forEach { assertEquals("$it says so", R.string.dashboard_assist_unavailable, DashboardAssist.notice(it)) }
    }

    // ---- the frontend bus -------------------------------------------------------------------------

    private class ScriptRecordingWebView : WebView(ContextWrapper(null)) {
        val scripts = mutableListOf<String>()
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) { scripts += script }
    }

    private inner class Bridge(val takesAssist: Boolean) {
        val page = ScriptRecordingWebView()
        val pressed = mutableListOf<ExternalBusProtocol.Incoming.AssistShow>()
        val bridge = DashboardFrontendBridge(
            DashboardRendererRig.allocate(Handler::class.java), CoroutineScope(Job()),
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
                override fun showAssist(request: ExternalBusProtocol.Incoming.AssistShow) { pressed += request }
            },
        )
        val session: ExternalBusController.Session = run {
            bridge.openDocumentForCreate(Config(fakePreferences(DashboardRendererRig.SIGNED_IN).instance), 1L)
            bridge.session!!
        }

        fun deliver(raw: String, generation: Long = 1L, to: ExternalBusController.Session = session) {
            DashboardFrontendBridge::class.java.declaredMethods.single { it.name == "handleExternalBus" }
                .apply { isAccessible = true }.invoke(bridge, ExternalBusProtocol.parse(raw), generation, to)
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

    @Test fun onlyTheLiveDocumentCanPressTheButton() {
        val b = Bridge(takesAssist = true)
        b.deliver("""{"type":"assist/show","payload":{"pipeline_id":"preferred","start_listening":true}}""")
        assertEquals(listOf(ExternalBusProtocol.Incoming.AssistShow("preferred", true)), b.pressed)
        b.deliver("""{"type":"assist/show"}""", generation = 2L)
        b.deliver("""{"type":"assist/show"}""", to = ExternalBusController.Session(9, 9))
        assertEquals("a replaced renderer or document presses nothing", 1, b.pressed.size)
    }

    @Test fun aPageNotToldThePanelTakesTheButtonCannotPressIt() {
        val b = Bridge(takesAssist = false)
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
        r.set("dashboardNotificationsEnabled", r.config.notificationsEnabled)
        r.set("dashboardNativeAssist", built)
        r.phase = RendererPhase.CONNECTED
        page.calls.clear()
        return r to page
    }

    private fun DashboardRendererRig.reconcile() { runCatching { relaunch(null) } }

    @Test fun thePanelTakingTheButtonReplacesAPageBuiltWithout() {
        for (filtering in listOf(false, true)) {
            val (r, page) = connected(built = false, filtering = filtering)
            DashboardAssist.serveWith({ true }, panelsOwn) { VoiceTestTrigger.Result.Accepted }
            r.reconcile()
            assertEquals("filtering=$filtering: ${page.calls}", 1, page.calls.count { it == "destroy" })
            r.close(); rig = null
            DashboardAssist.reset()
        }
    }

    @Test fun thePanelNoLongerTakingTheButtonReplacesAPageBuiltWithIt() {
        val (r, page) = connected(built = true, filtering = false)
        DashboardAssist.reset()
        r.reconcile()
        assertEquals("${page.calls}", 1, page.calls.count { it == "destroy" })
    }

    @Test fun anUnchangedAnswerKeepsThePage() {
        val (r, page) = connected(built = true, filtering = false)
        DashboardAssist.serveWith({ true }, panelsOwn) { VoiceTestTrigger.Result.Accepted }
        r.relaunch(null) // nothing to rebuild, so nothing to fail building
        assertEquals(emptyList<String>(), page.calls.filter { it == "destroy" || it == "reload" || it.startsWith("loadUrl ") })
    }
}
