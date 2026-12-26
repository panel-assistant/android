package io.panelassistant.android

import android.content.ContextWrapper
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.webkit.ValueCallback
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What a page load leads to, reported through the handlers its engine and Home Assistant's frontend use. */
class DashboardLoaderTest {
    private val rig = DashboardRendererRig()
    private var historyCleared = 0
    private var themeReads = 0
    private val url = "$HA/lovelace/0"
    private val page = object : RecordingWebView(url) {
        override fun clearHistory() { historyCleared++ }
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            if (script == ExternalAuthProtocol.THEME_OBSERVATION_JS) themeReads++
            super.evaluateJavascript(script, resultCallback)
        }
    }
    private val engine by lazy { rig.engineEvents() }
    private val loads get() = page.calls.filter { it == "reload" || it.startsWith("loadUrl") }
    /** Every load start says so to the loading screen over it. */
    private val starts get() = rig.loadingScreenHeard.count { it == "opening" }

    @Before fun open() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
        rig.install()
        rig.setCover("dark", { true })
        rig.withoutPhoneSignIn()
        rig.show(page)
        rig.admitted()
        rig.phase = RendererPhase.NONE
    }

    @After fun close() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        BuiltinDashboard.consumeNavPath()
        RendererAdmissionRuntime.reset()
        rig.close()
    }

    private fun load() {
        rig.loader.open(page, rig.config, url)
        rig.pacer.loadStarted()
        page.calls.clear()
    }

    private fun says(event: ExternalBusProtocol.ConnectionEvent) =
        rig.loader.onConnectionStatus(event, rig.generation, rig.bridge.beginDocument(page, rig.config, rig.generation))

    // ---- which reports start a load ----------------------------------------------------------------

    @Test fun aLoadTheAppStartedIsNotStartedAgainWhenTheEngineReportsIt() {
        load()
        engine.pageStarted(page, url)
        assertEquals("an address the app opened", 1, starts)

        rig.pace("reload", "test")
        engine.pageStarted(page, url)
        assertEquals("a reload", 2, starts)
    }

    @Test fun aLinkStartsOneLoadWhenAllowedAndAPageThatLeavesByItselfStartsOneToo() {
        load()
        assertTrue(engine.loadAllowed(page, "$HA/other", mainFrame = true))
        engine.pageStarted(page, "$HA/other")
        assertEquals(2, starts)
        assertFalse("the panel has no browser", engine.loadAllowed(page, "https://example.com/", mainFrame = true))
        assertEquals(2, starts)

        engine.pageStarted(page, "$HA/third")
        assertEquals(3, starts)
    }

    @Test fun aLinkToAFileGivesThePageItsConnectionBackAtOnce() {
        load()
        engine.pageShown(page, url)
        assertTrue(engine.loadAllowed(page, "$HA/local/manual.zip", mainFrame = true))
        engine.fileArrived(page)
        assertEquals(listOf("reload"), loads)

        engine.fileArrived(page)
        assertEquals("answered once", listOf("reload"), loads)
    }

    @Test fun aFileThatReplacedNoPageReloadsNothing() {
        load()
        engine.pageShown(page, url)
        engine.fileArrived(page)
        assertEquals("a download that asked for no load", emptyList<String>(), loads)

        assertTrue(engine.loadAllowed(page, "$HA/other", mainFrame = true))
        engine.pageShown(page, "$HA/other")
        engine.fileArrived(page)
        assertEquals("a link that did open a page", emptyList<String>(), loads)
    }

    @Test fun aDocumentThatIsNotHomeAssistantsGetsNoBus() {
        val session = rig.bridge.beginDocument(page, rig.config, rig.generation)
        engine.pageStarted(page, "data:text/html,")
        assertFalse(rig.bridge.current(rig.generation, session))
    }

    @Test fun thePageOnScreenIsTheOneLastDrawn() {
        engine.pageStarted(page, "$HA/other")
        assertEquals("a load that has only started", url, rig.shownPage.shown)
        engine.pageShown(page, "$HA/other")
        assertEquals("$HA/other", rig.shownPage.shown)
    }

    @Test fun thePageReportedToHomeAssistantIsThePathOnScreenAndNothingElse() {
        val reports = mutableListOf<String?>()
        BuiltinDashboard.setShownListener { reports += BuiltinDashboard.shownRoute }
        try {
            engine.pageStarted(page, "$HA/other")
            assertNull("a load that has only started", BuiltinDashboard.shownRoute)
            engine.pageShown(page, "$HA/other?access_token=secret#code")
            engine.historyChanged(page, "$HA/other/kitchen?edit=1")
            engine.historyChanged(page, "$HA/other/kitchen")
            engine.historyChanged(page, "$HA/api/webhook/secret")
            engine.historyChanged(page, "$HA/ha/api/webhook/secret")
            engine.historyChanged(page, "$HA/ha/%61pi/webhook/secret")
            engine.historyChanged(page, "$HA/other/hall")
            engine.pageShown(page, "data:text/html,")
            assertEquals("each change once", listOf("/other", "/other/kitchen", null, "/other/hall", null), reports)

            engine.pageShown(page, "$HA/other")
            engine.historyChanged(page, "https://example.com/private")
            assertNull("another site", BuiltinDashboard.shownRoute)

            engine.pageShown(page, "$HA/other")
            rig.page.gone()
            assertNull("a page whose surface was lost", BuiltinDashboard.shownRoute)

            BuiltinDashboard.setShownRoute(rig.owner, "/other")
            rig.close()
            assertNull("a dashboard that is gone shows nothing", BuiltinDashboard.shownRoute)
        } finally {
            BuiltinDashboard.setShownListener(null)
        }
    }

    @Test fun theOnPanelSignInIsReloadedAsItIs() {
        rig.signInUrl = HA
        rig.shownPage.onCommitVisible("http://127.0.0.1:8888/ha-oauth/start")
        rig.loader.reloadTarget()
        assertEquals(listOf("reload"), loads)
    }

    // ---- a page just built -------------------------------------------------------------------------

    @Test fun aPageBuiltUnderARefusedLoginLoadsNothingAndIsFrozenInTheDark() {
        rig.refuseLogin()
        page.calls.clear()
        rig.setPaced("screenAwake", false)
        rig.loader.loadFirst(page, rig.config, "lovelace")

        assertEquals(listOf("loadData"), page.calls)
        SystemClock.advanceSensorTest(31_000 + DashboardRendererPacer.CARD_CLOSE_MS) // two waits, and real time counts between them
        assertEquals(listOf("loadData", "told hidden", "onPause", "pauseTimers"), page.calls)
    }

    @Test fun aFirstLoadAnswersTheReloadsAskedForBeforeIt() {
        BuiltinDashboard.requestExplicitReload("test: reload")
        rig.loader.loadFirst(page, rig.config, "lovelace")
        assertEquals(listOf("loadUrl $HA/lovelace?external_auth=1"), loads)
        assertFalse("nothing is left to reload for", BuiltinDashboard.consumeReloadRequest())
    }

    // ---- the frontend's connection -----------------------------------------------------------------

    @Test fun aConnectedLoadIsRecordedOnceForThatLoad() {
        load()
        rig.config.setupIdentityConfirmed = true
        rig.config.setupHomeDashboardChosen = true
        rig.config.setupEntityFilterAnswered = true
        assertFalse(rig.config.setupEverCompleted)
        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        assertTrue("setup is complete once a dashboard has been shown", rig.config.setupEverCompleted)
        assertEquals("the login's own pages leave the history", 1, historyCleared)
        assertEquals("the page's theme is read", 1, themeReads)

        says(ExternalBusProtocol.ConnectionEvent.DISCONNECTED)
        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        assertEquals("not again on the same load", 1, historyCleared)
        load()
        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        assertEquals("but on the next", 2, historyCleared)
    }

    @Test fun onlyRefusalsInARowRefuseTheLogin() {
        load()
        repeat(2) { says(ExternalBusProtocol.ConnectionEvent.AUTH_INVALID) }
        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        repeat(2) { says(ExternalBusProtocol.ConnectionEvent.AUTH_INVALID) }
        assertEquals(RendererPhase.LOADING, rig.phase)
        rig.loader.consentToRetry("test")
        repeat(2) { says(ExternalBusProtocol.ConnectionEvent.AUTH_INVALID) }
        assertEquals("consent starts the count over", RendererPhase.LOADING, rig.phase)
        says(ExternalBusProtocol.ConnectionEvent.AUTH_INVALID)
        assertEquals(RendererPhase.AUTH_LATCHED, rig.phase)
    }

    @Test fun onlyRejectedTokensInARowRefuseTheLogin() {
        load()
        fun rejected() = rig.loader.onAuthRejected(rig.generation)
        rejected()
        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        rejected()
        assertEquals("the login worked in between", RendererPhase.CONNECTED, rig.phase)
        rig.loader.consentToRetry("test")
        rejected()
        assertEquals("consent starts the count over", RendererPhase.CONNECTED, rig.phase)
        rejected()
        assertEquals(RendererPhase.AUTH_LATCHED, rig.phase)
    }

    @Test fun consentStartsTheRetriesOver() {
        load()
        repeat(2) { rig.pacer.retryPolicy.onWatchdogFired(screenAwake = true) }
        rig.refuseLogin()
        rig.loader.consentToRetry("test")
        assertFalse(rig.page.authLatched)
        assertEquals("a first miss again, not a third", HandshakeRecoveryStep.RELOAD, rig.pacer.retryPolicy.onWatchdogFired(screenAwake = true))
    }

    @Test fun anOutageIsReadOutOnceHoweverManyRetriesItTakes() {
        load()
        var read = 0
        val paintReload: (AppCompatActivity, View?, String) -> View = { _, _, _ ->
            object : View(ContextWrapper(null)) {
                override fun announceForAccessibility(text: CharSequence?) { read++ }
            }
        }
        DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
            .set(rig.statusScreens, paintReload)
        fun retry() {
            rig.pacer.retryPolicy.onWatchdogFired(screenAwake = true)
            rig.loader.recoveryStarting()
        }
        repeat(3) { retry() }
        assertEquals("only the first retry's card is read out", 1, read)

        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        rig.page.on(RendererEvent.MAIN_FRAME_FAILED)
        rig.cover.said = "Reconnecting"
        retry()
        assertEquals("the reconnecting cover has said it already", 1, read)
        rig.page.on(RendererEvent.LOAD_STARTED)
        assertEquals("the retry takes the cover down, and it is still not news", "Reconnecting", rig.cover.said)

        says(ExternalBusProtocol.ConnectionEvent.CONNECTED)
        assertNull("the next outage's cover is news", rig.cover.said)
        retry()
        assertEquals("and so is its first retry", 2, read)
    }
}
