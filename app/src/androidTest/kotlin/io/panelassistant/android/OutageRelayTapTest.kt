package io.panelassistant.android

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Button
import android.widget.FrameLayout
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.control.OfflineRelayAccess
import io.panelassistant.android.sensors.HaLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutageRelayTapTest {
    @Test fun aTapThroughTheDashboardWindowSwitchesTheRelayDuringAnOutage() {
        val writes = mutableListOf<Boolean>()
        val relay = object : OfflineRelayAccess {
            override val declaredCount = 1
            override fun read(n: Int) = writes.lastOrNull() ?: false
            override fun set(n: Int, on: Boolean) = writes.add(on)
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(StatusSurfaceTestHost::class.java).use { scenario ->
            lateinit var button: Button
            lateinit var bar: HaLifecycleBar
            scenario.onActivity { activity ->
                val root = FrameLayout(activity)
                root.addView(SwipeRefreshLayout(activity))
                activity.setContentView(root)
                val renderer = RendererAdmissionRuntime.Live(1L, null, false,
                    frontendLostAtMs = SystemClock.elapsedRealtime() - HaLifecycle.OFFLINE_GRACE_MS - 1,
                    phase = RendererPhase.RECONNECTING)
                bar = HaLifecycleBar.attach(activity, root, { renderer })
                bar.update(null)
                DashboardWebCover(activity, Handler(Looper.getMainLooper())).show(root, true) { screen ->
                    val notice = screen.notice
                    val controls = OfflineRelayControls.attach(activity, notice, CoroutineScope(Dispatchers.Main.immediate),
                        { Config(activity) }, { relay }, io = Dispatchers.Unconfined)
                    screen.setBody(activity.getString(R.string.notice_pill_reconnecting), notice.hero("1:30"),
                        notice.line(activity.getString(R.string.dashboard_reconnecting)), controls,
                        notice.footer(activity.getString(R.string.dashboard_connection_advice)))
                }
                button = root.findViewWithTag("offline_relay_1")
            }
            instrumentation.waitForIdleSync()
            val bounds = Rect()
            scenario.onActivity {
                assertTrue(button.isEnabled && button.getGlobalVisibleRect(bounds))
                assertTrue(writes.isEmpty())
            }
            // A direct click on the button would bypass the opaque ScrollView above it.
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                instrumentation.sendPointerSync(event)
                event.recycle()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                bar.detach()
                assertEquals(listOf(true), writes)
                assertTrue(button.isSelected)
            }
        }
    }
}
