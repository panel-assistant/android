package io.panelassistant.android.state

import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Android keeps the media volume across an app restart, so starting the panel must leave the owner's last
 * level alone and report it as it is. A start that wrote the level back, from a default or a stored copy,
 * would undo a change made with the vendor's volume slider or keys while the app was not running.
 */
internal class StartupKeepsMediaVolumeTest : PanelRuntimeRig() {
    @Test fun aRestartKeepsAndReportsTheOwnersLastMediaVolume() {
        val rig = rig()
        try {
            rig.audio.percent = 50
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            rig.start()
            rig.core.requestLocalObservation { true }
            drainStatePump()
            barrier(rig, "volume")
            rig.core.reconcile("volume")
            native.open(native.offer().descriptors)
            val report = native.next(1, "restart-session", 0L)
                ?: throw AssertionError("the native session did not report its initial state")
            val observations = JSONObject(report).getJSONArray("observations")
            val volume = (0 until observations.length()).map(observations::getJSONObject)
                .singleOrNull { it.getString("channel") == "volume" }
                ?: throw AssertionError("the native session omitted volume: $report")
            assertEquals(50, volume.getInt("value"))
            assertEquals("startup wrote the media volume", 0, rig.audio.musicWrites.get())
            assertEquals(50, rig.audio.percent)
        } finally { rig.close() }
    }
}
