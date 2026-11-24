package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageSubscription
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A queued subscription update belongs to the subscription that produced it, not to a later one on its wire ID. */
class UiFramesSubscriptionIdentityTest {
    private class Held(val frame: JSONObject, val live: () -> Boolean)

    @Test fun anUpdateQueuedBeforeAnIdIsReusedNeverLeavesUnderTheNewSubscription() = runBlocking {
        val sinks = mutableMapOf<String, ManageSink>()
        val door = object : ManageDoor {
            override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
                error("no named operation")
            override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) =
                error("no channel command")
            override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink): ManageSubscription {
                sinks[family] = sink
                return object : ManageSubscription {
                    override val family = family
                    override fun close() {}
                }
            }
            override fun closeOrigin(origin: CommandOrigin) {}
            override fun onStopped(action: () -> Unit) = AutoCloseable {}
        }
        val held = mutableListOf<Held>()
        val frames = UiFrames(
            door, CommandOrigin.peer("192.0.2.5"), kotlinx.coroutines.CoroutineScope(Dispatchers.Default),
            sendObservation = { frame, _, live -> synchronized(held) { held += Held(frame, live) } },
        ) { _, after -> after() }
        fun request(id: String, op: String, args: JSONObject) =
            frames.handle(JSONObject().put("kind", "manage").put("command_id", id).put("op", op).put("args", args), null)

        request("x", "subscribe", JSONObject().put("family", "install"))
        sinks.getValue("install").update(JSONObject().put("phase", "old"), true) {}
        withTimeout(5_000) { while (synchronized(held) { held.isEmpty() }) delay(5) }
        val queued = synchronized(held) { held.single() }
        assertTrue("the update is live while its subscription is", queued.live())

        request("u", "unsubscribe", JSONObject().put("subscription", "x"))
        request("x", "subscribe", JSONObject().put("family", "health"))
        assertEquals("install", queued.frame.getJSONArray("observations").getJSONObject(0).getString("channel"))
        assertFalse("the old family's update must not leave under the reused ID", queued.live())
        frames.close()
    }
}
