package io.panelassistant.android

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class ManageOperationsStopTest {
    @Test fun removingTheOnlyCallbackDuringShutdownDoesNotThrow() {
        stopWithConcurrentCallbackRemoval(ManageOperations(ManageTable(), { error("unexpected approval") }))
    }

    @Test fun shutdownRunsRemainingCallbacksOnceAndIsolatesFailures() {
        val operations = ManageOperations(ManageTable(), { error("unexpected approval") })
        val calls = mutableListOf<String>()
        operations.onStopped { calls += "removed" }.close()
        operations.onStopped { calls += "first"; error("callback failure") }
        operations.onStopped { calls += "last" }
        operations.stop()
        operations.stop()
        operations.onStopped { calls += "late" }.close()
        assertEquals(listOf("first", "last", "late"), calls)
    }

    @Test fun shutdownWithNoCallbacksIsRepeatable() {
        val operations = ManageOperations(ManageTable(), { error("unexpected approval") })
        operations.stop()
        operations.stop()
    }
}

/** Pause the collection read while a separate thread closes a real registration handle. */
internal fun stopWithConcurrentCallbackRemoval(operations: ManageOperations, closeRegistration: (() -> Unit)? = null) {
    val reading = CountDownLatch(1)
    val removed = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    val calls = AtomicInteger()
    val callbacks = object : CopyOnWriteArrayList<() -> Unit>() {
        fun pause() {
            reading.countDown()
            check(removed.await(5, TimeUnit.SECONDS)) { "callback removal did not finish" }
        }
        override val size: Int
            get() = super.size.also { pause() }
        override fun iterator(): MutableIterator<() -> Unit> = super.iterator().also { pause() }
    }
    val field = ManageOperations::class.java.getDeclaredField("stopActions").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val original = field.get(operations) as CopyOnWriteArrayList<() -> Unit>
    callbacks.addAll(original)
    field.set(operations, callbacks)
    val close = closeRegistration ?: operations.onStopped { calls.incrementAndGet() }.let { handle -> { handle.close() } }
    assertEquals("the singleton snapshot path is exercised", 1, original.size + if (closeRegistration == null) 1 else 0)
    val remover = thread(name = "management-callback-removal") {
        try {
            check(reading.await(5, TimeUnit.SECONDS)) { "shutdown did not read callbacks" }
            close()
        } catch (error: Throwable) {
            failure.set(error)
        } finally {
            removed.countDown()
        }
    }
    val stopped = try { runCatching { operations.stop() } } finally {
        reading.countDown()
        remover.join(5_000)
    }
    assertFalse("callback remover finished", remover.isAlive)
    assertNull("callback remover succeeded", failure.get())
    assertTrue("shutdown completed after concurrent callback removal: ${stopped.exceptionOrNull()}", stopped.isSuccess)
    assertEquals("a closed registration must not run", 0, calls.get())
    assertTrue("the real registration was removed", callbacks.isEmpty())
}
