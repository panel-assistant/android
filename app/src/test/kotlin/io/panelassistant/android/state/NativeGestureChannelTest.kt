package io.panelassistant.android.state

import io.panelassistant.android.ServiceGestures
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.gesture.PanelGestureRuntime
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `gesture` event channel through the real state core: described with the 13 triggers, reported by the service. */
internal class NativeGestureChannelTest : PanelRuntimeRig() {
    @Test(timeout = 60_000)
    fun aGestureBoundToAHomeAssistantActionIsReportedWithItsResolvedActionOnTheGestureChannel() {
        val rig = rig()
        val gestures = ServiceGestures(
            ServiceTeardownBoundary(), { error("config") }, { rig.core }, { error("screen") }, { error("controls") },
            { error("commands") }, { error("voice") }, { error("media") }, { false },
        )
        try {
            val native = PanelAssistantStateReporter(log = {}).also { native ->
                rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
                rig.core.addEventSink(native::event)
            }
            rig.start()
            assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
            val gesture = native.offer().descriptors.single { it.channel == "gesture" }
            assertEquals("event", gesture.platform)
            assertEquals(PanelGestures.TRIGGERS, gesture.options)
            native.open(native.offer().descriptors)
            native.next(2, "native-session", 0L)
            native.onResult(PanelAssistantReportResult.Acknowledged(2, emptyMap()), 0L)
            native.next(3, "native-session", 0L)
            native.onResult(PanelAssistantReportResult.Acknowledged(3, emptyMap()), 0L)
            assertTrue(native.fullSyncComplete())

            gestures.start()
            PanelGestureRuntime.dispatch(PanelGestures.TWO_DOWN, "script:script.goodnight")
            val event = JSONObject(requireNotNull(native.next(4, "native-session", 0L)))
            assertEquals("panel_assistant/report_event", event.getString("type"))
            assertEquals("gesture", event.getString("channel"))
            assertEquals("two_down", event.getString("event_type"))
            assertEquals("the panel names the action it resolved", "script:script.goodnight", event.getString("action"))
        } finally {
            PanelGestureRuntime.clearService(gestures)
            rig.close()
        }
    }
}
