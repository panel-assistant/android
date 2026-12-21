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
        learn(1, 20_000)
        assertEquals("20000,0,0", a.load(reason.wireValue))
        assertEquals(listOf(20_000L, 0L, 0L), bar.restartFor(start(2), ::history).durations)

        learn(2, 30_000) { config.setHomeDashboard("/dashboard-b") }
        assertEquals("20000,0,0;30000,0,0", a.load(reason.wireValue))
        assertEquals(null, bar.restartFor(start(3), ::history).durations)
        learn(3, 50_000)
        assertEquals("50000,0,0", history().load(reason.wireValue))
        assertEquals("", a.load(reason.wireValue))
        assertEquals(listOf(50_000L, 0L, 0L), bar.restartFor(start(4), ::history).durations)
    }

    /** The card as [HaLifecycleBar.attach] builds it, minus the views the JVM cannot inflate. */
    private fun card(ownedBy: Long, onVisibilityChanged: (Boolean) -> Unit): HaLifecycleBar {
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
                DashboardSurface::class.java -> null
                Function1::class.java -> onVisibilityChanged
                Function0::class.java -> ownState
                else -> error("unexpected card part $type")
            }
        }
        return ctor.newInstance(*args.toTypedArray()) as HaLifecycleBar
    }
}
