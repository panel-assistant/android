package io.panelassistant.android

import android.os.Handler
import android.view.KeyEvent
import org.junit.Assert.assertNull
import org.junit.Test

/** The launch screen opens the dashboard by itself only while nobody is using it. */
class MainActivityAutoReturnTest {
    @Test fun `a key press keeps the owner on the launch screen, as a touch does`() {
        val activity = DashboardRendererRig.allocate(MainActivity::class.java)
        fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
        field("handler").set(activity, DashboardRendererRig.allocate(Handler::class.java))
        field("autoReturn").set(activity, Runnable { })

        // The stub KeyEvent reads as a press. AppCompat's own handling needs a window this JVM lacks.
        runCatching { activity.dispatchKeyEvent(DashboardRendererRig.allocate(KeyEvent::class.java)) }

        assertNull("the return to the dashboard must be called off", field("autoReturn").get(activity))
    }
}
