package io.panelassistant.android

import android.content.ContextWrapper
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Calls that reach the engine through AndroidX. Older engines run them on a destroyed WebView's freed native
 * side; the JVM has no engine at all, so one that is let through throws here.
 */
class SystemDashboardSurfaceDestroyedTest {
    private val surface = object : SystemDashboardSurface(ContextWrapper(null)) {}
    private val origins = setOf("http://ha.local:8123")

    private fun ignoredOnceDestroyed(call: () -> Unit) {
        assertThrows(Throwable::class.java) { call() }
        surface.destroy()
        call()
    }

    @Test fun aScriptIsNotAdded() = ignoredOnceDestroyed { surface.addDocumentStartScript("1", origins).remove() }

    @Test fun aMessageListenerIsNotAdded() = ignoredOnceDestroyed {
        surface.addMessageListener("probe", origins) { _, _, _, _, _ -> }
    }

    @Test fun aMessageListenerIsNotRemoved() = ignoredOnceDestroyed { surface.removeMessageListener("probe") }
}
