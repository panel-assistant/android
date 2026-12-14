package io.panelassistant.android.http

import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageFamily
import io.panelassistant.android.ManageKind
import io.panelassistant.android.ManageOperations
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageTable
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A second subscription to a family on one management socket replaces the family's reader. An update the old reader
 * queued, whose send completes inside that replacement, must not leave the family's send slot taken: every later
 * change still reaches both subscriptions. Drives real [UiFrames] over a real [ManageOperations].
 */
class ManageSubscriptionReplacementTest {
    private class Row(val name: String, val sendCompletesDuringReplacement: Boolean)

    @Test fun bothSubscriptionsKeepReceivingChangesAfterTheSecondOneOpens() {
        val rows = listOf(
            Row("the old update's send completes while the reader is replaced", sendCompletesDuringReplacement = true),
            Row("control: the send completes after the replacement", sendCompletesDuringReplacement = false),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runRow(row: Row): String? {
        val value = AtomicReference("one")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val parked = CountDownLatch(1)
        val duringReplacement = AtomicReference<(() -> Unit)?>()
        val table = ManageTable().apply {
            register("f", ManageKind.READ) {
                // The first reader's second read waits; cancelling it is the replacement's own step.
                if (reads.incrementAndGet() == 2) suspendCancellableCoroutine<Unit> { waiting ->
                    waiting.invokeOnCancellation { duringReplacement.getAndSet(null)?.invoke() }
                    parked.countDown()
                }
                ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("v", value.get()))
            }
        }
        val operations = ManageOperations(table, families = mapOf("f" to ManageFamily("f", 10, listOf("f"))))
        val door = object : ManageDoor {
            override fun manage(commandId: String, op: String, args: JSONObject, origin: CommandOrigin, blobs: ManageBlobs?, done: (ManageReply) -> Unit) =
                error("no named operation")
            override fun submit(command: PanelAssistantCommand, origin: CommandOrigin, done: (PanelAssistantCommandResult) -> Unit) =
                error("no channel command")
            override fun subscribe(family: String, origin: CommandOrigin, args: JSONObject, sink: ManageSink) =
                operations.subscribe(family, origin, args, sink)
            override fun closeOrigin(origin: CommandOrigin) = operations.closeOrigin(origin)
            override fun onStopped(action: () -> Unit) = operations.onStopped(action)
        }
        val received = CopyOnWriteArrayList<Pair<String, String>>()
        val held = AtomicReference<(() -> Unit)?>()
        val holdFirst = AtomicBoolean(true)
        val origin = CommandOrigin.peer("192.0.2.5").withConnection("socket-1")
        val frames = UiFrames(
            door, origin, CoroutineScope(Dispatchers.Default),
            sendObservation = { frame, after, _ ->
                val observation = frame.getJSONArray("observations").getJSONObject(0)
                received += frame.getString("subscription") to observation.getJSONObject("value").getString("v")
                // The socket is still sending the first update; every later one completes at once.
                if (holdFirst.getAndSet(false)) held.set(after) else after()
            },
        ) { _, after -> after() }
        fun request(id: String) = frames.handle(
            JSONObject().put("kind", "manage").put("command_id", id).put("op", "subscribe").put("args", JSONObject().put("family", "f")),
            null,
        )
        try {
            request("a")
            if (!waitFor { received.contains("a" to "one") && held.get() != null }) return "the first update never reached the socket: $received"
            if (!parked.await(5, TimeUnit.SECONDS)) return "the first reader never read again"
            if (row.sendCompletesDuringReplacement) {
                duringReplacement.set {
                    // The old reader's fresh value, offered after the new subscriber cleared the queue, waits in it.
                    queue(operations, origin, "f", JSONObject().put("v", "stale"))
                    held.getAndSet(null)?.invoke()
                }
            }
            request("b")
            held.getAndSet(null)?.invoke()
            value.set("two")
            if (!waitFor { received.contains("a" to "two") && received.contains("b" to "two") }) {
                return "a change after the second subscription reached ${received.filter { it.second == "two" }.map { it.first }} (all: $received)"
            }
            return null
        } finally {
            frames.close()
            operations.stop()
        }
    }

    /** Stopping the operations owner ends its subscriptions: an update still queued behind a send never leaves after it. */
    @Test fun anUpdateQueuedWhenTheOwnerStopsIsNeverSent() {
        val value = AtomicReference("one")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val table = ManageTable().apply {
            register("f", ManageKind.READ) {
                reads.incrementAndGet()
                ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject().put("v", value.get()))
            }
        }
        val operations = ManageOperations(table, families = mapOf("f" to ManageFamily("f", 10, listOf("f"))))
        val sent = CopyOnWriteArrayList<String>()
        val held = AtomicReference<(() -> Unit)?>()
        try {
            operations.subscribe("f", CommandOrigin.peer("192.0.2.5"), JSONObject(), ManageSink { update, _, delivered ->
                sent += (update as JSONObject).getString("v")
                if (!held.compareAndSet(null, delivered)) delivered()
            })
            assertTrue("the first update was sent", waitFor { sent == listOf("one") })
            value.set("two")
            val after = reads.get()
            // Two more reads: the change has been read and queued behind the first send.
            assertTrue("the change was read", waitFor { reads.get() >= after + 2 })
            operations.stop()
            held.get()!!.invoke()
            Thread.sleep(200)
            assertTrue("a stopped owner sent $sent", sent == listOf("one"))
        } finally {
            operations.stop()
        }
    }

    /** Place [value] in the family subscription's queue, as the old reader's offer does while an update is outstanding. */
    private fun queue(operations: ManageOperations, origin: CommandOrigin, family: String, value: JSONObject) {
        val subscriptions = ManageOperations::class.java.getDeclaredField("subscriptions").apply { isAccessible = true }
            .get(operations) as Map<*, *>
        val subscription = (subscriptions[origin.subscriptionOwner] as Map<*, *>)[family]!!
        val update = Class.forName("io.panelassistant.android.ManageOperations\$Update").declaredConstructors.single()
            .apply { isAccessible = true }.newInstance(value, true)
        subscription.javaClass.getDeclaredField("unsent").apply { isAccessible = true }.set(subscription, update)
    }

    private fun waitFor(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }
}
