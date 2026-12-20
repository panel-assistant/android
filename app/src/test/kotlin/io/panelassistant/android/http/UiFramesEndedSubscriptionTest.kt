package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageFamily
import io.panelassistant.android.ManageKind
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageTable
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invariant: no update from a subscription its owner has ended leaves a `/ui` socket after the ending returns. The
 * socket queues each update with its `live` check and its single writer sends it only if that check still passes
 * (`Stub.kt` `uiSocket`); a stopped dispatcher closes the socket only later, from a coroutine. Each row queues an
 * update as the socket does, ends the subscription one way, then runs the writer's check. Real [UiFrames] over a
 * real [ManageOperations].
 */
class UiFramesEndedSubscriptionTest {
    private class Row(val name: String, val leaves: Boolean, val end: (ManageOperations, UiFrames, CommandOrigin) -> Unit)

    @Test fun anUpdateQueuedBeforeItsSubscriptionEndsDoesNotLeaveAfterTheEnding() {
        val rows = listOf(
            Row("control: nothing ended", leaves = true) { _, _, _ -> },
            Row("the dispatcher stopped (runtime replaced), socket not yet closed", leaves = false) { operations, _, _ -> operations.stop() },
            Row("the dispatcher ended the connection's subscriptions", leaves = false) { operations, _, origin -> operations.closeOrigin(origin) },
            Row("the page unsubscribed", leaves = false) { _, frames, _ ->
                frames.handle(JSONObject().put("kind", "manage").put("command_id", "u").put("op", "unsubscribe")
                    .put("args", JSONObject().put("subscription", "s")), null)
            },
        )
        val failures = rows.mapNotNull { row ->
            val left = runRow(row)
            if (left == row.leaves) null else "${row.name}: update left=$left, expected ${row.leaves}"
        }
        assertEquals(failures.joinToString("\n"), emptyList<String>(), failures)
    }

    /**
     * The same through the stub's own `/ui` socket and its single writer. The ending runs inside the writer's own
     * liveness check, at its admission step, after the update was queued: the last word must be the owner's.
     */
    @Test fun theSocketWriterSendsNoUpdateOfASubscriptionItsDispatcherStoppedWhileItQueued() {
        val rows = listOf("control: nothing ended" to true, "the dispatcher stopped (runtime replaced)" to false)
        val failures = rows.mapNotNull { (name, leaves) ->
            val left = socketRow(stop = !leaves)
            if (left == leaves) null else "$name: update left=$left, expected $leaves"
        }
        assertEquals(failures.joinToString("\n"), emptyList<String>(), failures)
    }

    private fun socketRow(stop: Boolean): Boolean {
        val table = ManageTable().apply {
            register("f", ManageKind.READ) { ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("v", 1)) }
        }
        val operations = ManageOperations(table, families = mapOf("f" to ManageFamily("f", 60_000, listOf("f"))))
        val door = tableDoor(table, operations = operations)
        // A LAN peer's subscribe is admitted through lanRead each time: at the request, after the handle is published,
        // as the update is queued, and in the writer as it leaves. The fourth is the writer's.
        val checks = AtomicInteger()
        var left = false
        testApplication {
            application {
                paneldRoot({ emptySet() }, { false }, { "/setup" }) {
                    stubRoutes(
                        { door }, StubBlobs(), health = { "health\n" }, diag = { "diag\n" },
                        directPeer = { "192.0.2.5" },
                        lanRead = { op, _ -> if (op == "subscribe" && checks.incrementAndGet() == 4 && stop) operations.stop(); true },
                    )
                }
            }
            createClient { install(WebSockets) }.webSocket("/ui") {
                send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "s").put("op", "subscribe")
                    .put("args", JSONObject().put("family", "f")).toString()))
                try {
                    withTimeout(5_000) {
                        for (frame in incoming) {
                            if (frame is Frame.Text && JSONObject(frame.readText()).has("observations")) { left = true; break }
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                }
            }
        }
        operations.stop()
        check(checks.get() >= 4) { "the writer never checked the update: ${checks.get()} checks" }
        return left
    }

    private fun runRow(row: Row): Boolean {
        val reads = AtomicInteger()
        val table = ManageTable().apply {
            register("f", ManageKind.READ) { ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("v", reads.incrementAndGet())) }
        }
        // One read, then a long floor: exactly one update is queued.
        val operations = ManageOperations(table, families = mapOf("f" to ManageFamily("f", 60_000, listOf("f"))))
        val origin = CommandOrigin.peer("192.0.2.5").withConnection("socket-1")
        // What the socket's outbound channel holds: each update's frame, slot release and liveness check.
        val queued = LinkedBlockingQueue<Pair<() -> Unit, () -> Boolean>>()
        val frames = UiFrames(
            tableDoor(table, operations = operations), origin, CoroutineScope(Dispatchers.Default),
            sendObservation = { _, after, live -> queued += after to live },
        ) { _, after -> after() }
        try {
            frames.handle(JSONObject().put("kind", "manage").put("command_id", "s").put("op", "subscribe")
                .put("args", JSONObject().put("family", "f")), null)
            val (after, live) = queued.poll(5, TimeUnit.SECONDS) ?: error("no update queued")
            row.end(operations, frames, origin)
            // The writer's step, after the ending returned.
            return live().also { after() }
        } finally {
            frames.close()
            operations.stop()
        }
    }
}
