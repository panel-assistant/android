package io.panelassistant.android

import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.panelassistant.android.DashboardRendererRig.Companion.allocate
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The restart card re-reads its state once a second, because nothing pushes when a grace runs out. A
 * card belongs to one activity: while a superseded activity's card is still attached, its tick must read
 * that activity's renderer state, as the activity's own redraw does, never its replacement's.
 */
class HaLifecycleBarTickTest {
    private val old = BuiltinDashboard.acquireActivityOwner()
    private val replacement = BuiltinDashboard.acquireActivityOwner()

    @After fun release() {
        RendererAdmissionRuntime.reset()
        BuiltinDashboard.releaseActivityOwner(replacement)
    }

    @Test fun aSupersededCardsTickDoesNotShowItsReplacementsState() {
        // The replacement admitted on a cached version and has not connected: its own card says it cannot
        // reach Home Assistant. That is no state of the old activity's.
        RendererAdmissionRuntime.record(replacement, RendererAdmissionState.ADMITTED, 1L, admittedOnCachedVersion = true)
        val shown = mutableListOf<Boolean>()
        val bar = card(ownedBy = old, onVisibilityChanged = { shown += it })
        HaLifecycleBar::class.java.getDeclaredField("visible").apply { isAccessible = true }.set(bar, true)
        val tick = HaLifecycleBar::class.java.getDeclaredField("hide").apply { isAccessible = true }.get(bar) as Runnable

        // Drawing a card needs a real view; a tick that hides it does not.
        tick.run()

        assertEquals("the old card hid instead of showing the replacement's state", listOf(false), shown)
    }

    @Test fun aRetainedCardLearnsOnlyFromTheHomeAtEachRestart() {
        val config = Config(fakePreferences(mapOf("dashboard_entity_instance" to "server")).instance)
        val prefs = fakePreferences().instance
        fun history() = RestartHistory(config, prefs)
        val bar = card(old) {}
        val reason = HaLifecycleReason.RESTART
        fun start(id: Long) = HaLifecycle.Snapshot(HaLifecycleState.SHUTTING_DOWN, id, 0L,
            episode = id, reason = reason, elapsedMs = 0L)
        fun learn(id: Long, elapsed: Long, beforeDraw: () -> Unit = {}) {
            val shutdown = start(id)
            bar.restartFor(shutdown, ::history).observe(shutdown, false)
            val online = shutdown.copy(state = HaLifecycleState.BACK_ONLINE, elapsedMs = elapsed)
            val progress = bar.restartFor(online, ::history)
            progress.observe(online, true)
            progress.check(online, { drawn -> beforeDraw(); drawn(true) }, { elapsed })
        }

        config.setHomeDashboard("/dashboard-a")
        val a = history()
        assertEquals(null, a.usual())
        learn(1, 20_000)
        assertEquals("""{"restart":[20000,0,0]}""", a.usual()?.toString())
        assertEquals("20000,0,0", a.load(reason.wireValue))
        assertEquals(listOf(20_000L, 0L, 0L), bar.restartFor(start(2), ::history).durations)

        val update = start(20).copy(reason = HaLifecycleReason.CORE_UPDATE)
        fun usual(snap: HaLifecycle.Snapshot) = haLifecycleCard(snap.state, snap, restart = bar.restartFor(snap, ::history)).usualMs
        assertEquals("its restart time stands in on a first Core update", 20_000L, usual(update))
        assertEquals("ahead of the total, which runs past the dashboard", 20_000L, usual(update.copy(expectedMs = 90_000L)))
        assertEquals("behind the panels' median", 6_000L, usual(update.copy(usualPhasesMs = listOf(1_000L, 2_000L, 3_000L))))
        assertEquals("and is never kept as a Core update's", "", a.load(HaLifecycleReason.CORE_UPDATE.wireValue))

        learn(2, 30_000) { config.setHomeDashboard("/dashboard-b") }
        assertEquals("20000,0,0;30000,0,0", a.load(reason.wireValue))
        assertEquals(null, bar.restartFor(start(3), ::history).durations)
        assertEquals("another home's times are not this dashboard's", null, history().usual())
        learn(3, 50_000)
        assertEquals("50000,0,0", history().load(reason.wireValue))
        assertEquals("", a.load(reason.wireValue))
        assertEquals(listOf(50_000L, 0L, 0L), bar.restartFor(start(4), ::history).durations)
    }

    /** The names at the foot of a usable dashboard come from the page too, so asking outlives the card. */
    @Test fun everyTickOfARestartAsksThePageWhatIsStartingAndNoOtherTickDoes() {
        var answer = """{"phase":"setup","done":3,"total":9,"names":[]}"""
        val asked = mutableListOf<String>()
        val surface = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DashboardSurface::class.java)) { _, method, args ->
            if (method.name == "evaluate" && "subscribe_bootstrap_progress" in args[0] as String) {
                asked += args[0] as String
                @Suppress("UNCHECKED_CAST") (args[1] as (String?) -> Unit)(answer)
            }
            null
        } as DashboardSurface
        val bar = card(replacement, surface) {}
        RendererAdmissionRuntime.record(replacement, RendererAdmissionState.ADMITTED, 1L)
        RendererAdmissionRuntime.setFrontendConnected(replacement, true, RendererEvent.CONNECTED, 0L)
        val starting = HaLifecycle.Snapshot(HaLifecycleState.STARTING, 1L, 0L, episode = 1L, elapsedMs = 1_000L)
        // The dashboard has been usable for a while, so the card itself is not drawn.
        bar.restartFor(starting) { error("no history") }.apply { observe(starting, true); check(starting, { it(true) }, { -60_000L }) }
        bar.update(starting)
        assertEquals(IntegrationsSetUp(3, 9), bar.restartFor(starting).starting?.setUp)
        answer = "null"
        bar.update(starting)
        assertEquals("a page that stops answering is believed", null, bar.restartFor(starting).starting)
        assertEquals(2, asked.size)
        bar.update(starting.copy(state = HaLifecycleState.NORMAL))
        bar.update(null)
        assertEquals("no restart, no question", 2, asked.size)
    }

    /** The card as [HaLifecycleBar.attach] builds it, minus the views the JVM cannot inflate. */
    private fun card(ownedBy: Long, surface: DashboardSurface? = null, onVisibilityChanged: (Boolean) -> Unit): HaLifecycleBar {
        val notice = allocate(Notice::class.java)
        Notice::class.java.getDeclaredField("view").apply { isAccessible = true }.set(notice, allocate(LinearLayout::class.java))
        val ownState: () -> RendererAdmissionRuntime.Live? = { RendererAdmissionRuntime.current()?.takeIf { it.owner == ownedBy } }
        val ctor = HaLifecycleBar::class.java.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val args = ctor.parameterTypes.map { type ->
            when (type) {
                Notice::class.java -> notice
                ScrollView::class.java -> allocate(ScrollView::class.java)
                TextView::class.java -> allocate(TextView::class.java)
                NoticeTrack::class.java -> allocate(NoticeTrack::class.java)
                DashboardSurface::class.java -> surface
                Function1::class.java -> onVisibilityChanged
                Function0::class.java -> ownState
                else -> error("unexpected card part $type")
            }
        }
        return ctor.newInstance(*args.toTypedArray()) as HaLifecycleBar
    }
}
