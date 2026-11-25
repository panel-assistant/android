package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageSubscription
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A subscription's updates and its ending belong to that subscription, not to a later one. */
class UiFramesSubscriptionIdentityTest {
    private class Held(val frame: JSONObject, val live: () -> Boolean)

    private val sinks = mutableMapOf<String, ManageSink>()
    private val closed = mutableListOf<String>()
    private val door = object : ManageDoor {
        override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
            error("no named operation")
        override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) =
            error("no channel command")
        override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink): ManageSubscription {
            sinks[family] = sink
            return object : ManageSubscription {
                override val family = family
                override fun close() { closed += family }
            }
        }
        override fun closeOrigin(origin: CommandOrigin) {}
        override fun onStopped(action: () -> Unit) = AutoCloseable {}
    }

    private fun UiFrames.request(id: String, op: String, args: JSONObject) =
        handle(JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", args), null)

    @Test fun anUpdateQueuedBeforeAnIdIsReusedNeverLeavesUnderTheNewSubscription() = runBlocking {
        val held = mutableListOf<Held>()
        val frames = UiFrames(
            door, CommandOrigin.peer("192.0.2.5"), CoroutineScope(Dispatchers.Default),
            sendObservation = { frame, _, live -> synchronized(held) { held += Held(frame, live) } },
        ) { _, after -> after() }

        frames.request("x", "subscribe", JSONObject().put("family", "install"))
        sinks.getValue("install").update(JSONObject().put("phase", "old"), true) {}
        withTimeout(5_000) { while (synchronized(held) { held.isEmpty() }) delay(5) }
        val queued = synchronized(held) { held.single() }
        assertTrue("the update is live while its subscription is", queued.live())

        frames.request("u", "unsubscribe", JSONObject().put("subscription", "x"))
        frames.request("x", "subscribe", JSONObject().put("family", "health"))
        assertEquals("install", queued.frame.getJSONArray("observations").getJSONObject(0).getString("channel"))
        assertFalse("the old family's update must not leave under the reused ID", queued.live())
        frames.close()
    }

    @Test fun anOptOutSweepThatRunsLateLeavesAFollowerOpenedAfterTheOptOut() {
        val frames = UiFrames(
            door, CommandOrigin.peer("192.0.2.5"), CoroutineScope(Dispatchers.Default),
            admitsWithoutRest = { _, _, _ -> false },
        ) { _, after -> after() }

        frames.request("before", "subscribe", JSONObject().put("family", "install"))
        val sweep = frames.restOptOutSweep()
        // REST is back on before the sweep runs, and a new follower is admitted and answered.
        frames.request("after", "subscribe", JSONObject().put("family", "health"))
        sweep()

        assertEquals("only the subscription open at the opt-out ends", listOf("install"), closed)
        frames.close()
    }

    @Test fun aSubscriptionPublishedAfterAnOptOutSnapshotDoesNotOutliveTheOptOut() {
        var restOn = true
        lateinit var frames: UiFrames
        lateinit var sweep: () -> Unit
        val answers = mutableListOf<JSONObject>()
        val opting = object : ManageDoor by door {
            override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink): ManageSubscription {
                // REST goes off after this request was admitted and before its handle is published.
                restOn = false
                sweep = frames.restOptOutSweep()
                return door.subscribe(family, origin, args, sink)
            }
        }
        frames = UiFrames(
            opting, CommandOrigin.peer("192.0.2.5"), CoroutineScope(Dispatchers.Default),
            admits = { _, _, _ -> restOn },
            admitsWithoutRest = { _, _, _ -> false },
        ) { frame, after -> answers += frame; after() }

        frames.request("late", "subscribe", JSONObject().put("family", "logs"))
        sweep()

        assertEquals("the subscription's capture is released", listOf("logs"), closed)
        assertEquals("refused", answers.single().getString("outcome"))
        frames.close()
    }
}
