package io.panelassistant.android

import android.net.Uri
import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * What Home Assistant's answer about the home dashboard does to the panel. The page is already up, on the home
 * remembered from last time or on the old one after a change, and the answer arrives behind it: it moves the
 * page to a different home, unless someone has taken the page elsewhere since.
 */
class DashboardHomeAnswerTest {
    private val mainThread = QueuedMain()
    private val rig = DashboardRendererRig(activityScope = CoroutineScope(mainThread))
    private var address = "$HA/lovelace/0"
    private val page = object : RecordingWebView(null) {
        override fun getUrl() = address
    }
    private val loads get() = page.calls.filter { it == "reload" || it.startsWith("loadUrl $HA") }
        .map { it.removePrefix("loadUrl $HA/").substringBefore('?') }

    @Before fun connected() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
        rig.show(page)
        rig.admitted("/lovelace")
        rig.aimedAt("/lovelace")
        rig.phase = RendererPhase.CONNECTED
        page.calls.clear()
    }

    @After fun release() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        RendererAdmissionRuntime.reset()
        rig.close()
    }

    /** The owner chooses another home dashboard; the panel asks Home Assistant about it behind the page. */
    private fun homeChangesTo(path: String): DashboardRendererRig.HomeQuestion {
        rig.config.setHomeDashboard(path)
        rig.relaunch(null)
        return asked()
    }

    private fun asked(): DashboardRendererRig.HomeQuestion {
        mainThread.runUntil("Home Assistant is asked") { rig.homeQuestions.isNotEmpty() }
        return rig.homeQuestions.remove()
    }

    private fun DashboardRendererRig.HomeQuestion.answered(path: String?, source: HomeDashboardSource = HomeDashboardSource.EXPLICIT) {
        answer.complete(HomeDashboardResolution(path, source))
        mainThread.runUntil("the answer is taken") { rig.homeCheckingFor == null }
    }

    private fun DashboardRendererRig.HomeQuestion.unanswered() {
        answer.complete(null)
        mainThread.runUntil("the answer is taken") { rig.homeCheckingFor == null }
    }

    /** The page reports that it is at [path] now, as a tap, a link or a redirect inside it leaves it. */
    private fun pageMovesTo(path: String) {
        address = "$HA$path"
        rig.engineEvents().historyChanged(page, address)
    }

    @Test fun aDifferentHomeMovesTheConnectedPageWithoutALoad() {
        val sent = rig.liveBus()
        homeChangesTo("/garden").answered("/garden")

        assertEquals("one navigation is sent to the page", 1, sent.count { "garden" in it })
        assertEquals("nothing is loaded", emptyList<String>(), loads)
        assertEquals("/garden", rig.home)
    }

    @Test fun theSameHomeLeavesThePageAlone() {
        val sent = rig.liveBus()
        homeChangesTo("/lovelace").answered("/lovelace")

        assertEquals(emptyList<String>(), sent)
        assertEquals(emptyList<String>(), loads)
    }

    @Test fun aMoveThePageNeverMadeIsLoadedTenSecondsLater() {
        homeChangesTo("/garden").answered("/garden")

        SystemClock.advanceSensorTest(5_000) // the test clock also counts real time, so stay well short of ten
        assertEquals("the page gets its ten seconds", emptyList<String>(), loads)
        SystemClock.advanceSensorTest(5_000)
        assertEquals(listOf("garden"), loads)
    }

    @Test fun aMoveThePageMadeIsNotLoadedAgain() {
        homeChangesTo("/garden").answered("/garden")
        pageMovesTo("/garden")

        SystemClock.advanceSensorTest(60_000)
        assertEquals(emptyList<String>(), loads)
    }

    @Test fun someoneMovingThePageDuringTheTenSecondsKeepsIt() {
        homeChangesTo("/garden").answered("/garden")
        pageMovesTo("/other/0")

        SystemClock.advanceSensorTest(60_000)
        assertEquals(emptyList<String>(), loads)
    }

    @Test fun aPageSomeoneMovedBeforeTheAnswerStaysAndTheNewHomeIsKeptForLater() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        pageMovesTo("/lovelace/2")
        question.answered("/garden")

        assertEquals("the page is not pulled back", emptyList<String>(), sent)
        assertEquals(emptyList<String>(), loads)
        assertEquals("the next way home goes to the new one", "/garden", rig.home)
    }

    @Test fun aHomeAssistantNavigateBeforeTheAnswerKeepsItsPage() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        rig.call("sendBusNavigate", "other", false, false)
        question.answered("/garden")

        assertEquals("only the navigate is sent", listOf(true), sent.map { "other" in it })
        assertEquals(emptyList<String>(), loads)
    }

    /** An idle return right after a home change goes to the home the page shows: no choice of another page. */
    @Test fun anIdleReturnToTheOldHomeLeavesTheAnswerToMoveThePage() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        address = "$HA/lovelace/2"
        rig.config.edit { putInt("dashboard_idle_return_min", 1) }
        rig.untouchedFor(minutes = 10)
        rig.call("onIdleCheck")
        question.answered("/garden")

        assertEquals("home as shown, then the new home", listOf("lovelace", "garden"), sent.map { if ("garden" in it) "garden" else "lovelace" })
    }

    @Test fun aPageStillLoadingIsSentToTheNewHomeByALoad() {
        val question = homeChangesTo("/garden")
        rig.pace("reload", "test")
        page.calls.clear()
        question.answered("/garden")

        assertEquals(listOf("garden"), loads)
    }

    /** Before it connects, a page settling on its first view is the app's own load, not someone's choice. */
    @Test fun aLoadingPageOpeningItsFirstViewStillMoves() {
        val question = homeChangesTo("/garden")
        rig.pace("reload", "test")
        page.calls.clear()
        pageMovesTo("/lovelace/0")
        question.answered("/garden")

        assertEquals(listOf("garden"), loads)
    }

    @Test fun aLoadingPageThatOpensAnotherDashboardKeepsIt() {
        val question = homeChangesTo("/garden")
        rig.pace("reload", "test")
        page.calls.clear()
        pageMovesTo("/other/0")
        question.answered("/garden")

        assertEquals(emptyList<String>(), loads)
    }

    @Test fun anAnswerForAHomeChangedAgainIsDropped() {
        val sent = rig.liveBus()
        val first = homeChangesTo("/garden")
        assertTrue("the first question is still wanted", first.stillCurrent())
        val second = homeChangesTo("/attic")
        assertFalse("and is not once the home changes again", first.stillCurrent())
        first.answer.complete(HomeDashboardResolution("/garden", HomeDashboardSource.EXPLICIT))
        second.answered("/attic")

        assertEquals("only the last choice moves the page", listOf(true), sent.map { "attic" in it })
        assertEquals("/attic", rig.home)
    }

    /** The owner's new choice is saved before the renderer hears of it; an answer about the old one is no answer to it. */
    @Test fun anAnswerThatArrivesAfterTheOwnerChoseAgainIsDropped() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        rig.config.setHomeDashboard("/attic")
        question.answer.complete(HomeDashboardResolution("/garden", HomeDashboardSource.EXPLICIT))
        mainThread.runNext()

        assertEquals(emptyList<String>(), sent)
        assertNull("the old answer is not kept as the new home", rig.home)
    }

    /** A launch builds the page on the home remembered from last time, before Home Assistant has answered. */
    @Test fun aLaunchOpensTheRememberedHomeAndAStaleOneIsReplacedBeforeThePageExists() {
        homeChangesTo("/garden").answered("/garden")
        rig.launchesWithNoPage()
        assertEquals("the remembered home, at once", "/garden", rig.buildingAt)

        val question = asked()
        assertTrue("Home Assistant is asked, not the process's memory", question.forceLive)
        question.answered("/attic")
        assertEquals("/attic", rig.buildingAt)
    }

    /** The recovery's fresh load goes to the home known then; the answer behind it still moves the page. */
    @Test fun theLoadThatRecoversAPageTakesTheNewHomeToo() {
        rig.phase = RendererPhase.NONE
        rig.pacer.loadStarted()
        repeat(600) { if (loads.lastOrNull() != "lovelace") SystemClock.advanceSensorTest(1_000) }
        page.calls.clear()
        asked().answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals(listOf("garden"), loads)
    }

    /** The activity's main thread: what is launched on it runs when the test says so. A page build is left waiting,
     *  since the JVM has no WebView to build. */
    private inner class QueuedMain : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Pair<Job?, Runnable>>()
        private var ran = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) = queue.put(context[Job] to block)
        fun runNext() { val before = ran; runUntil("something runs") { ran > before } }
        fun runUntil(what: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!done()) {
                assertTrue("never happened: $what", System.nanoTime() < deadline)
                val (job, block) = queue.poll(10, TimeUnit.MILLISECONDS) ?: continue
                if (job == null || job !== rig.buildJob) { block.run(); ran++ }
            }
        }
    }
}
