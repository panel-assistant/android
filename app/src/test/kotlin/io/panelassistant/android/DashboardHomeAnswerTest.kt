package io.panelassistant.android

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import io.panelassistant.android.DashboardRendererRig.Companion.HA
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    /** What an answer's handling threw. Left to the JVM, it would fail whichever coroutine test runs next. */
    private var thrown: Throwable? = null
    private val rig = DashboardRendererRig(
        activityScope = CoroutineScope(mainThread + CoroutineExceptionHandler { _, error -> thrown = error }),
    )
    private var address = "$HA/lovelace/0"
    private val page = object : RecordingWebView(null, answerScripts = true) {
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
        pageMovesTo("/lovelace/0") // the frontend opens a dashboard's first view by itself, once it has connected
        page.calls.clear()
    }

    @After fun release() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        RendererAdmissionRuntime.reset()
        rig.close()
        thrown?.let { throw it }
    }

    /** The owner chooses another home dashboard; the panel asks Home Assistant about it behind the page. */
    private fun homeChangesTo(path: String): DashboardRendererRig.HomeQuestion {
        rig.config.setHomeDashboard(path)
        rig.relaunch(null)
        return asked()
    }

    private fun lovelaceHasYetToOpenItsFirstView() {
        rig.aimedAt("/other")
        rig.aimedAt("/lovelace")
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
        rig.homeChoice.navigate("other", replace = false)
        question.answered("/garden")

        assertEquals("only the navigate is sent", listOf(true), sent.map { "other" in it })
        assertEquals(emptyList<String>(), loads)
    }

    /** A tapped link is someone's choice from the moment its load is allowed, before the page reports where it is. */
    @Test fun aLinkTappedBeforeTheAnswerKeepsItsPage() {
        val question = homeChangesTo("/garden")
        assertTrue(rig.engineEvents().loadAllowed(page, "$HA/other/0", mainFrame = true))
        question.answered("/garden")

        assertEquals(emptyList<String>(), loads)
    }

    /** A page can also start loading without asking first. */
    @Test fun aPageThatLeavesByItselfBeforeTheAnswerIsKept() {
        val question = homeChangesTo("/garden")
        rig.engineEvents().pageStarted(page, "$HA/other/0")
        question.answered("/garden")

        assertEquals(emptyList<String>(), loads)
    }

    @Test fun goingBackBeforeTheAnswerKeepsThePage() {
        val question = homeChangesTo("/garden")
        rig.homeChoice.wentBack()
        question.answered("/garden")

        SystemClock.advanceSensorTest(60_000)
        assertEquals(emptyList<String>(), loads)
    }

    /** Home Assistant sends the panel to a page with a fresh load, and the answer about home comes after it. */
    @Test fun aFreshLoadOfAChosenPageIsKept() {
        val question = homeChangesTo("/garden")
        BuiltinDashboard.requestExplicitReload("")
        BuiltinDashboard.navPath = "other"
        rig.relaunch(Intent())
        question.answered("/garden")

        assertEquals(listOf("other"), loads)
    }

    /** The settings pages say a change is not on screen yet until the page has moved to it. */
    @Test fun aNewHomeStopsBeingPendingWhenItsAnswerLands() {
        fun pending() = "home_dashboard" in BuiltinDashboard.pendingRendererSettings().orEmpty()
        val question = homeChangesTo("/garden")
        assertTrue("not on screen yet", pending())
        question.answered("/garden")

        assertFalse("on screen now", pending())
    }

    @Test fun anotherRequestWhileHomeAssistantIsAskedDoesNotAskTwice() {
        val question = homeChangesTo("/garden")
        rig.homeChoice.resolve(rig.config)

        assertTrue("the question already asked stands", question.stillCurrent())
        question.answered("/garden")
        assertTrue("and is the only one", rig.homeQuestions.isEmpty())
    }

    /** An idle return right after a home change goes to the home the page shows: no choice of another page. */
    @Test fun anIdleReturnToTheOldHomeLeavesTheAnswerToMoveThePage() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        pageMovesTo("/lovelace/2")
        rig.config.edit { putInt("dashboard_idle_return_min", 1) }
        rig.untouchedFor(minutes = 10)
        rig.idleCheck()
        pageMovesTo("/lovelace")
        pageMovesTo("/lovelace/0")
        question.answered("/garden")

        assertEquals("home as shown, then the new home", listOf("lovelace", "garden"), sent.map { if ("garden" in it) "garden" else "lovelace" })
    }

    /** The entity filter changes with the home, and reloads the page: often before it has got to the new one. */
    @Test fun aReloadWhileThePageIsMovingOpensTheNewHome() {
        homeChangesTo("/garden").answered("/garden")
        rig.pace("reload", "test")
        rig.pace("reload", "test")
        assertEquals("not the old home, however often", listOf("garden", "garden"), loads)

        page.calls.clear()
        pageMovesTo("/garden")
        rig.pace("reload", "test")
        assertEquals("once there, a reload is one again", listOf("reload"), loads)
    }

    /** A busy page can open its own first view, or say where it is again, after it was told to move. */
    @Test fun anOldHomeStillSettlingDoesNotEndTheMove() {
        lovelaceHasYetToOpenItsFirstView()
        homeChangesTo("/garden").answered("/garden")
        pageMovesTo("/lovelace")
        pageMovesTo("/lovelace/0")
        rig.pace("reload", "test")
        assertEquals("a reload opens the new home", listOf("garden"), loads)

        page.calls.clear()
        pageMovesTo("/lovelace/0")
        SystemClock.advanceSensorTest(10_000)
        assertEquals("and so does the check", listOf("garden"), loads)
    }

    /** Home Assistant and the idle return name a dashboard without its slash. */
    @Test fun beingSentToTheNewHomeAgainDoesNotEndTheMove() {
        homeChangesTo("/garden").answered("/garden")
        rig.homeChoice.navigate("garden")
        rig.pace("reload", "test")

        assertEquals(listOf("garden"), loads)
    }

    /** Only the first view is the old home settling: the next one is someone's choice, and ends the move. */
    @Test fun aViewOpenedOnTheOldHomeOnceItSettledIsKept() {
        lovelaceHasYetToOpenItsFirstView()
        homeChangesTo("/garden").answered("/garden")
        pageMovesTo("/lovelace/0")
        pageMovesTo("/lovelace/2")
        SystemClock.advanceSensorTest(60_000)
        assertEquals("not loaded over", emptyList<String>(), loads)

        rig.pace("reload", "test")
        assertEquals("and a reload is one", listOf("reload"), loads)
    }

    /** The home changes again while the page is still on its way: nothing opens the one in between any more. */
    @Test fun aHomeChangedAgainOnTheWayIsNotOpenedMeanwhile() {
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/attic")
        SystemClock.advanceSensorTest(10_000)
        assertEquals("not by the check of the first move", emptyList<String>(), loads)
        rig.pace("reload", "test")
        assertEquals("nor by a reload", listOf("reload"), loads)

        page.calls.clear()
        pageMovesTo("/lovelace/0") // the old home once more, reloaded: still not someone's choice
        again.answered("/attic")
        assertEquals(listOf("attic"), loads)
    }

    /** Changed to a setting that comes to the same home: the page has yet to reach it, so it is still moved. */
    @Test fun aHomeChangedToTheSameOneOnTheWayIsStillReached() {
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/attic")
        rig.pace("reload", "test")
        pageMovesTo("/lovelace/0") // reloaded where it was
        page.calls.clear()
        again.answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals(listOf("garden"), loads)
    }

    @Test fun aHomeReachedBeforeItIsNamedAgainIsLeftAlone() {
        val sent = rig.liveBus()
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/attic")
        pageMovesTo("/garden")
        pageMovesTo("/garden/0")
        again.answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals("the one navigation of the first move", 1, sent.size)
        assertEquals(emptyList<String>(), loads)
    }

    /** Moved twice in a row, the page may still say it is at either of the places it is leaving. */
    @Test fun placesLeftOnTheWayDoNotEndTheSecondMove() {
        homeChangesTo("/garden").answered("/garden")
        homeChangesTo("/attic").answered("/attic")
        pageMovesTo("/lovelace/0")
        pageMovesTo("/garden")
        pageMovesTo("/garden/0")
        rig.pace("reload", "test")

        assertEquals(listOf("attic"), loads)
    }

    /** Named twice before the page got there, a home still opens its first view only once. */
    @Test fun aViewOpenedOnAHomeNamedTwiceIsKept() {
        val sent = rig.liveBus()
        homeChangesTo("/garden").answered("/garden")
        homeChangesTo("/lovelace").answered("/garden", HomeDashboardSource.USER_DEFAULT)
        pageMovesTo("/garden/0")
        val question = homeChangesTo("/attic")
        pageMovesTo("/garden/2")
        question.answered("/attic")

        assertEquals("the page is not pulled away", 0, sent.count { "attic" in it })
    }

    /** The same dashboard with another ending is one dashboard to the page, which opens its first view only once. */
    @Test fun aViewOpenedOnAHomeWhoseEndingChangedIsKept() {
        val sent = rig.liveBus()
        homeChangesTo("/lovelace?kiosk=1").answered("/lovelace?kiosk=1")
        pageMovesTo("/lovelace?kiosk=1")
        pageMovesTo("/lovelace/0?kiosk=1")
        SystemClock.advanceSensorTest(60_000)
        val question = homeChangesTo("/attic")
        pageMovesTo("/lovelace/2")
        question.answered("/attic")

        assertEquals("the new ending is sent", 1, sent.count { "kiosk=1" in it })
        assertEquals("the page is not pulled away", 0, sent.count { "attic" in it })
    }

    @Test fun aViewOpenedWhileTheEndingOfHomeChangesIsKept() {
        val sent = rig.liveBus()
        homeChangesTo("/lovelace?kiosk=1").answered("/lovelace?kiosk=1")
        val question = homeChangesTo("/attic")
        pageMovesTo("/lovelace/2")
        question.answered("/attic")

        assertEquals("the page is not pulled away", 0, sent.count { "attic" in it })
    }

    @Test fun aViewOpenedOnAHomeLeftTwiceIsKept() {
        for (home in listOf("/garden", "/attic", "/garden", "/attic")) homeChangesTo(home).answered(home)
        pageMovesTo("/garden")
        pageMovesTo("/garden/0")
        pageMovesTo("/garden/2")
        rig.pace("reload", "test")

        assertEquals("a reload is one", listOf("reload"), loads)
    }

    /** Home went and came back before the page had moved: once that is settled, going to the other one is a choice. */
    @Test fun aHomeThePageNeverLeftIsReachedAfterTenSeconds() {
        homeChangesTo("/garden").answered("/garden")
        homeChangesTo("/lovelace").answered("/lovelace")
        SystemClock.advanceSensorTest(10_000)
        pageMovesTo("/garden")
        rig.pace("reload", "test")

        assertEquals("a reload is one", listOf("reload"), loads)
    }

    @Test fun aHomeNamedTwiceOnTheWayIsReachedOnce() {
        homeChangesTo("/garden").answered("/garden")
        homeChangesTo("/attic").answered("/garden", HomeDashboardSource.USER_DEFAULT)
        pageMovesTo("/garden/0")
        rig.pace("reload", "test")

        assertEquals("a reload is one", listOf("reload"), loads)
    }

    /** A reload cancels what the bus had yet to do, so going to that home later is someone's choice. */
    @Test fun aHomeAReloadCancelledCanBeOpenedLater() {
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/lovelace")
        rig.pace("reload", "test")
        pageMovesTo("/lovelace/0")
        rig.phase = RendererPhase.CONNECTED
        again.answered("/lovelace")
        page.calls.clear()
        pageMovesTo("/garden")
        rig.pace("reload", "test")

        assertEquals("a reload is one", listOf("reload"), loads)
    }

    /** Going home from home, the page has its first view open already: the next one is someone's choice. */
    @Test fun aViewOpenedAfterGoingHomeFromHomeIsKept() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        rig.homeChoice.navigate("lovelace")
        pageMovesTo("/lovelace/2")
        question.answered("/garden")

        assertEquals("the page is not pulled away", 0, sent.count { "garden" in it })
    }

    /** Home Assistant took the reload's request and sends nothing: the page only says where it is going. */
    @Test fun aLoadStillPendingAfterTenSecondsHasNotArrived() {
        homeChangesTo("/garden").answered("/garden")
        rig.pace("reload", "test")
        address = "$HA/garden"
        SystemClock.advanceSensorTest(10_000)
        page.calls.clear()
        rig.pace("reload", "test")

        assertEquals("tried again, not the old home", listOf("garden"), loads)
    }

    /** Home went and came back before the page had moved: it still goes to the other one first. */
    @Test fun sayingItIsStillAtHomeDoesNotEndTheMoveBack() {
        homeChangesTo("/garden").answered("/garden")
        homeChangesTo("/lovelace").answered("/lovelace")
        pageMovesTo("/lovelace/0")
        pageMovesTo("/garden")
        rig.pace("reload", "test")

        assertEquals(listOf("lovelace"), loads)
    }

    @Test fun returningToADashboardLeftEarlierIsAChoice() {
        val sent = rig.liveBus()
        pageMovesTo("/other/0")
        val question = homeChangesTo("/garden")
        pageMovesTo("/lovelace/0")
        question.answered("/garden")

        assertEquals("the page is not pulled away", 0, sent.count { "garden" in it })
    }

    @Test fun goingBackOnTheWayEndsTheMove() {
        homeChangesTo("/garden").answered("/garden")
        rig.homeChoice.wentBack()
        rig.pace("reload", "test")

        assertEquals("a reload is one", listOf("reload"), loads)
    }

    /** The dashboard button or an idle return goes to the home in between, the only one known until the answer. */
    @Test fun goingHomeBetweenTwoChangesDoesNotEndTheMove() {
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/attic")
        rig.homeChoice.navigate("garden")
        rig.pace("reload", "test")
        page.calls.clear()
        pageMovesTo("/lovelace/0") // the reload got there first, so the page never left
        again.answered("/attic")

        assertEquals(listOf("attic"), loads)
    }

    @Test fun goingHomeBeforeTheSameHomeIsNamedAgainStillReachesIt() {
        homeChangesTo("/garden").answered("/garden")
        val again = homeChangesTo("/attic")
        rig.homeChoice.navigate("garden")
        rig.pace("reload", "test")
        page.calls.clear()
        pageMovesTo("/lovelace/0") // the reload got there first, so the page never left
        again.answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals(listOf("garden"), loads)
    }

    @Test fun eachMoveGetsItsOwnTenSeconds() {
        homeChangesTo("/garden").answered("/garden")
        SystemClock.advanceSensorTest(7_000)
        homeChangesTo("/attic").answered("/garden", HomeDashboardSource.USER_DEFAULT)
        SystemClock.advanceSensorTest(5_000)
        assertEquals("the first move's check is over", emptyList<String>(), loads)
        SystemClock.advanceSensorTest(5_000)
        assertEquals(listOf("garden"), loads)
    }

    @Test fun aReloadAfterSomeoneLeftTheMovingPageKeepsTheirs() {
        homeChangesTo("/garden").answered("/garden")
        pageMovesTo("/other/0")
        rig.pace("reload", "test")

        assertEquals(listOf("reload"), loads)
    }

    /** Refused while the move is still being checked: the page saying so is not loaded over either. */
    @Test fun aLoginRefusedRightAfterTheMoveIsNotLoadedOver() {
        rig.withoutPhoneSignIn()
        rig.setCover("dark", { true })
        homeChangesTo("/garden").answered("/garden")
        rig.refuseLogin()
        address = "about:blank"

        SystemClock.advanceSensorTest(60_000)
        assertEquals(emptyList<String>(), loads)
    }

    /** With the connection lost, a page is not trusted to say who moved it; what it repeats once back is. */
    @Test fun aViewOpenedWhileDisconnectedCountsOnceThePageIsBack() {
        val sent = rig.liveBus()
        val question = homeChangesTo("/garden")
        rig.phase = RendererPhase.LOADING
        pageMovesTo("/lovelace/2")
        rig.phase = RendererPhase.CONNECTED
        pageMovesTo("/lovelace/2")
        question.answered("/garden")

        assertEquals(emptyList<String>(), sent)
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

    /** The panel tries again by itself, behind a page it never takes away. */
    @Test fun aListThatCannotBeReadLeavesThePageAndIsAskedForAgain() {
        val sent = rig.liveBus()
        homeChangesTo("/garden").unanswered()

        assertEquals("the page stays", emptyList<String>(), page.calls)
        assertEquals("nothing covers it", emptyList<AdmissionOutcome>(), rig.blocked)
        rig.setupQuestion = true // building the dashboard again would start with this question
        SystemClock.advanceSensorTest(120_000)
        assertNull("nothing is built again to ask", rig.question)
        val again = asked()
        assertEquals("the page's own home is still home", "/lovelace", rig.home)
        assertEquals("and the page stays", emptyList<String>(), page.calls)

        again.answered("/garden")
        assertEquals("the late answer still moves it", 1, sent.count { "garden" in it })
    }

    /** The retry belonged to a question the owner's next choice has settled since. */
    @Test fun aRetryLeftOverFromAnAnsweredHomeLeavesThePageAlone() {
        rig.liveBus()
        homeChangesTo("/garden").unanswered()
        homeChangesTo("/attic").answered("/attic")
        pageMovesTo("/attic")
        pageMovesTo("/other/0") // someone opens another dashboard
        page.calls.clear()
        rig.setupQuestion = true
        SystemClock.advanceSensorTest(120_000)

        assertNull("the dashboard is not built again", rig.question)
        assertNull("nor is Home Assistant asked", rig.homeCheckingFor)
        assertEquals("/attic", rig.home)
        assertEquals("the page stays", emptyList<String>(), page.calls)
    }

    /** The retry comes due when the owner's new choice is saved but the renderer has yet to hear of it. */
    @Test fun aRetryDueBeforeANewHomeIsTakenUpLeavesThePageAlone() {
        homeChangesTo("/garden").unanswered()
        rig.config.setHomeDashboard("/attic")
        rig.setupQuestion = true
        SystemClock.advanceSensorTest(120_000)

        assertNull("the dashboard is not built again", rig.question)
        assertNull("nor is Home Assistant asked", rig.homeCheckingFor)
        assertEquals("the page stays", emptyList<String>(), page.calls)
    }

    /** With no page to keep, the retry starts the build over, on the home remembered from last time. */
    @Test fun aLaunchThatCouldNotReadTheListBuildsAgain() {
        homeChangesTo("/garden").answered("/garden")
        rig.launchesWithNoPage()
        asked().unanswered()
        // The blocked screen arms this same retry; the JVM cannot paint that screen.
        rig.statusScreens.retryQuietly(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE, R.string.dashboard_list_unavailable)
        rig.setupQuestion = true
        SystemClock.advanceSensorTest(120_000)

        assertNotNull("the build starts again", rig.question)
        assertEquals("/garden", rig.home)
    }

    @Test fun aListThatCannotBeReadBeforeThereIsAPageSaysSo() {
        homeChangesTo("/garden").answered("/garden")
        rig.launchesWithNoPage()
        asked().unanswered()

        assertEquals(listOf(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE), rig.blocked)
        assertEquals("the remembered home is kept for the retry", "/garden", rig.config.cachedHomeDashboardLaunchPath())
    }

    /** No dashboard the account may open: the remembered home would send the next launch somewhere unreachable. */
    @Test fun anAccountWithNoDashboardForgetsTheRememberedHome() {
        homeChangesTo("/garden").answered("/garden")
        assertEquals("/garden", rig.config.cachedHomeDashboardLaunchPath())

        rig.launchesWithNoPage()
        asked().answered(null, HomeDashboardSource.NONE)

        assertEquals(listOf(AdmissionOutcome.NO_LEGAL_DASHBOARD), rig.blocked)
        assertNull(rig.config.cachedHomeDashboardLaunchPath())
        assertNull(rig.home)
    }

    /** The remembered home could not be deleted, so the next launch would still open it: keep trying. */
    @Test fun anAccountWithNoDashboardIsRetriedWhileTheRememberedHomeCannotBeForgotten() {
        homeChangesTo("/garden").answered("/garden")
        rig.launchesWithNoPage()
        rig.store.commitsSucceed.set(false)
        asked().answered(null, HomeDashboardSource.NONE)

        assertEquals(listOf(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE), rig.blocked)
    }

    /** The first launch of all: nothing to open until Home Assistant has answered, from memory if it can. */
    @Test fun aLaunchWithNothingRememberedWaitsForTheAnswer() {
        rig.launchScreenUp()
        rig.launchesWithNoPage()
        assertNull("nothing to open yet", rig.buildingAt)

        val question = asked()
        assertEquals("an answer this process already has will do, unless only Home Assistant manages the filter",
            BuildConfig.ENTITY_FILTER_CENTRAL_ONLY, question.forceLive)
        question.answered("/garden")
        assertEquals("/garden", rig.buildingAt)
    }

    /** What the panel was asking before the network went is not worth waiting for once it is back. */
    @Test fun aNetworkThatReturnsBeforeThePageExistsAsksAfresh() {
        rig.launchScreenUp()
        rig.web = null
        rig.homeChoice.invalidate()
        rig.homeChoice.resolve(rig.config)
        val question = asked()
        rig.set("networkRecovery", NetworkRecoveryGate(initiallyAvailable = true).also { it.onLost() })
        rig.setupQuestion = true // building the dashboard starts with this question
        rig.call("onNetworkAvailable")

        assertFalse("the old question is dropped", question.stillCurrent())
        assertNotNull("and the build starts again", rig.question)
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

    /** Building the page is not a choice made after it: the answer still moves a page built at once. */
    @Test fun aPageBuiltAtOnceOnTheRememberedHomeMovesToADifferentOne() {
        homeChangesTo("/garden").answered("/garden")
        rig.phase = RendererPhase.NONE
        rig.buildsAtOnce = page
        rig.launchesWithNoPage()
        page.calls.clear()
        asked().answered("/attic")

        assertEquals(listOf("attic"), loads)
    }

    /** With a filter Home Assistant manages, the page is built some time after the remembered home was chosen for it. */
    @Test fun aPageBuiltLaterOnTheRememberedHomeMovesToADifferentOne() {
        launchedOnGardenWithNoPage()
        rig.built(page, "/garden")
        page.calls.clear()
        asked().answered("/attic")

        assertEquals(listOf("attic"), loads)
    }

    /** Every cold launch: the page connects, its frontend opens the first view, and only then comes the answer. */
    @Test fun aLaunchThatSettledOnItsFirstViewStillMoves() {
        launchedOnGardenWithNoPage()
        rig.built(page, "/garden")
        pageMovesTo("/garden")
        rig.phase = RendererPhase.CONNECTED
        pageMovesTo("/garden/0")
        val sent = rig.liveBus()
        asked().answered("/attic")

        assertEquals("the page is sent to the new home", listOf(true), sent.map { "attic" in it })
    }

    @Test fun aViewOpenedAfterTheFirstOneIsKept() {
        launchedOnGardenWithNoPage()
        rig.built(page, "/garden")
        pageMovesTo("/garden/0") // before it connects, as when it is quick
        rig.phase = RendererPhase.CONNECTED
        pageMovesTo("/garden/2")
        val sent = rig.liveBus()
        asked().answered("/attic")

        assertEquals(emptyList<String>(), sent)
    }

    /** Home Assistant sent the panel somewhere while it had no page; the page built opens there, not on home. */
    @Test fun aNavigationTheBuildOpensOnIsKept() {
        launchedOnGardenWithNoPage()
        BuiltinDashboard.navPath = "other"
        rig.built(page, "/garden")
        asked().answered("/attic")

        assertEquals(listOf("other"), loads)
    }

    @Test fun aNavigationThePageBuiltAtOnceOpensOnIsKept() {
        homeChangesTo("/garden").answered("/garden")
        rig.phase = RendererPhase.NONE
        rig.buildsAtOnce = page
        page.calls.clear()
        BuiltinDashboard.navPath = "other"
        rig.launchesWithNoPage()
        asked().answered("/attic")

        assertEquals(listOf("other"), loads)
    }

    /** The recovery's fresh load opens a navigation that was waiting; the answer it asked for does not take it back. */
    @Test fun aNavigationTheRecoveryOpensOnIsKept() {
        rig.phase = RendererPhase.NONE
        rig.pacer.loadStarted()
        repeat(600) { if (loads.size < 2) SystemClock.advanceSensorTest(1_000) }
        BuiltinDashboard.navPath = "other"
        repeat(600) { if (loads.size < 3) SystemClock.advanceSensorTest(1_000) }
        asked().answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals(listOf("reload", "reload", "other"), loads)
    }

    /** A page may only be made for the dashboard its filter is for; one already up is left alone while home is asked. */
    @Test fun aHomeTheFilterIsNotForYetStaysUpUntilTheAnswer() {
        rig.config.setHomeDashboard("/lovelace")
        rig.filterServedFor("/garden")
        rig.admitted("/lovelace")
        val sent = rig.liveBus()
        val question = homeChangesTo("")
        assertEquals("the page is still home", "/lovelace", rig.home)
        question.answered("/garden", HomeDashboardSource.USER_DEFAULT)

        assertEquals("the page is sent to the new home", listOf(true), sent.map { "garden" in it })
        assertEquals("and is not made again", emptyList<String>(), page.calls)
        assertEquals("/garden", rig.home)
    }

    /** The same home opens nothing once the page it was up on is gone. */
    @Test fun aHomeTheFilterIsNotForIsNotOpenedByABuild() {
        rig.config.setHomeDashboard("/lovelace")
        rig.filterServedFor("/garden")
        rig.admitted("/lovelace")
        val question = homeChangesTo("")
        rig.launchScreenUp()
        rig.web = null
        rig.homeChoice.resolve(rig.config)

        val refused = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY
        assertEquals(if (refused) null else "/lovelace", rig.buildingAt)
        (if (refused) asked() else question).answered("/garden", HomeDashboardSource.USER_DEFAULT)
        assertEquals("/garden", rig.buildingAt)
    }

    /** Home Assistant refused the login: that page stays, and the new home is kept for when someone asks again. */
    @Test fun aRefusedLoginIsNotLoadedOverByTheAnswer() {
        rig.withoutPhoneSignIn()
        rig.setCover("dark", { true })
        launchedOnGardenWithNoPage()
        rig.built(page, "/garden")
        rig.refuseLogin()
        page.calls.clear()
        asked().answered("/attic")

        assertEquals(emptyList<String>(), loads)
        assertEquals("/attic", rig.home)
    }

    /** A notification card's link is someone's choice, even to a view the frontend could have opened by itself. */
    @Test fun aLinkFollowedBeforeTheFirstViewOpensIsKept() {
        launchedOnGardenWithNoPage()
        rig.built(page, "/garden")
        rig.phase = RendererPhase.CONNECTED
        rig.homeChoice.linkFollowed("/garden/lights")
        pageMovesTo("/garden/lights")
        val sent = rig.liveBus()
        asked().answered("/attic")

        assertEquals(emptyList<String>(), sent)
    }

    private fun launchedOnGardenWithNoPage() {
        homeChangesTo("/garden").answered("/garden")
        rig.phase = RendererPhase.NONE
        rig.launchesWithNoPage()
        assertEquals("the build waits for its filter", "/garden", rig.buildingAt)
        page.calls.clear()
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

    /** Auto lets Home Assistant choose the home dashboard, so a default changed there is where the button goes next. */
    @Test fun theDashboardButtonFollowsADefaultChangedInHomeAssistant() {
        onAutoWithTheDefaultAt("/lovelace")

        assertEquals("the page the button leads to", "/garden", dashboardButtonLeadsTo(defaultNow = "/garden"))
    }

    @Test fun theDashboardButtonFollowsAChangedDefaultFromALocalPage() {
        onAutoWithTheDefaultAt("/lovelace")
        pageMovesTo("/local/floorplan.html")
        rig.phase = RendererPhase.LOCAL_PAGE
        BuiltinDashboard.navPath = null
        BuiltinDashboard.requestExplicitReload("", homeOverBus = true)
        rig.relaunch(Intent())
        if (rig.homeCheckingFor != null) asked().answered("/garden", HomeDashboardSource.USER_DEFAULT)
        assertEquals("the destination of the full load", "garden", loads.last())
    }

    @Test fun controlTheDashboardButtonGoesToADefaultThatDidNotChange() {
        onAutoWithTheDefaultAt("/garden")

        assertEquals("the page the button leads to", "/garden", dashboardButtonLeadsTo(defaultNow = "/garden"))
    }

    @Test fun controlTheDashboardButtonGoesToAChangedDefaultOnceAutoIsChosenAfresh() {
        onAutoWithTheDefaultAt("/lovelace")
        onAutoWithTheDefaultAt("/garden")

        assertEquals("the page the button leads to", "/garden", dashboardButtonLeadsTo(defaultNow = "/garden"))
    }

    /** The owner goes from a dashboard of their own choosing to Auto, and the page settles on Home Assistant's default. */
    private fun onAutoWithTheDefaultAt(path: String) {
        homeChangesTo("/attic").answered("/attic")
        pageMovesTo("/attic")
        homeChangesTo("").answered(path, HomeDashboardSource.USER_DEFAULT)
        pageMovesTo(path)
        assertEquals("Auto is the default", path, rig.home)
        assertFalse("as Home Assistant confirmed", rig.homeChoice.provisional)
    }

    /** Follow the page the dashboard button requests, including any correction sent over the bus. */
    private fun dashboardButtonLeadsTo(defaultNow: String): String {
        val sent = rig.liveBus()
        pageMovesTo("/other/0")
        BuiltinDashboard.navPath = null
        BuiltinDashboard.requestExplicitReload("", homeOverBus = true)
        rig.relaunch(Intent())
        if (rig.homeCheckingFor != null) asked().answered(defaultNow, HomeDashboardSource.USER_DEFAULT)
        for (call in sent) {
            val script = call.replace("\\", "")
            if ("\"navigate\"" in script) pageMovesTo(script.substringAfter("\"path\":\"").substringBefore('"'))
        }
        SystemClock.advanceSensorTest(60_000)
        assertEquals("the connected page stays up", emptyList<String>(), loads)
        return address.removePrefix(HA)
    }

    @Test fun aLinkChosenWhileAutoIsCheckingWinsOverTheNewDefault() {
        onAutoWithTheDefaultAt("/lovelace")
        val sent = rig.liveBus()
        BuiltinDashboard.navPath = null
        BuiltinDashboard.requestExplicitReload("", homeOverBus = true)
        rig.relaunch(Intent())
        val check = asked()
        pageMovesTo("/other/1")
        check.answered("/garden", HomeDashboardSource.USER_DEFAULT)
        assertTrue(sent.none { "garden" in it })
        assertEquals("/garden", rig.home)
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
