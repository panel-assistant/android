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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
