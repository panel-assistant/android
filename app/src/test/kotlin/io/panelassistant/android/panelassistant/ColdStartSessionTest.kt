package io.panelassistant.android.panelassistant

import io.panelassistant.android.panelassistant.PanelAssistantTransportOwnerFixtures.FakeConnection
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwnerFixtures.Ha
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How many sessions a new state core opens, from the real core through the real transport owner. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ColdStartSessionTest : PanelRuntimeRig() {
    private object Transport : PanelAssistantTransportOwnerFixtures()

    private val reporter = PanelAssistantStateReporter(log = {})
    private val connections = mutableListOf<FakeConnection>()
    private val lines = mutableListOf<String>()

    private fun TestScope.connect(rig: Rig) = with(Transport) {
        rig.core.addStateSink(reporter.bindShape(rig.core::nativeChannelShape))
        harness(
            repeating = { FakeConnection(Ha.accepting(capabilities = listOf("state"))).also { connections += it } },
            shadow = reporter,
            observeForHello = { runBlocking { rig.core.observeForNativeHello { true } } },
            log = { lines += it },
        )
    }.also {
        it.owner.replaceDemand(PanelAssistantTransportOwnerFixtures.DEMAND)
        settle()
    }

    private fun TestScope.settle() {
        advanceTimeBy(35_000)
        runCurrent()
    }

    private fun described(connection: FakeConnection) = JSONObject(connection.sent.first()).getJSONArray("channels")
        .let { all -> (0 until all.length()).map { all.getJSONObject(it).getString("channel") } }

    @Test fun aColdStartOpensOneSessionThatDescribesTheProbedHardware() = runTest {
        val rig = rig()
        val harness = connect(rig)
        try {
            assertEquals("sessions opened by one cold start: $lines", 1, connections.size)
            assertTrue("the hello describes the relay the probe found", "relay1" in described(connections.single()))
            assertTrue(reporter.fullSyncComplete())
        } finally {
            harness.owner.close()
            rig.close()
        }
    }

    @Test fun aRealLaterChangeDescribesThePanelAgainOnceAndNamesTheChannels() = runTest {
        var learned: Boolean? = true
        val rig = rig(learnedProximityState = { learned })
        val harness = connect(rig)
        try {
            val before = connections.size
            learned = false
            settle()
            settle()
            assertEquals("sessions after the change: $lines", before + 1, connections.size)
            assertTrue("proximity" !in described(connections.last()))
            assertEquals(
                "native transport session closed: descriptors_changed -proximity -proximity_level",
                lines.last { "session closed" in it },
            )
        } finally {
            harness.owner.close()
            rig.close()
        }
    }
}
