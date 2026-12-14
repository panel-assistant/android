package io.panelassistant.android.util

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceRestartBarrierTest {
    /**
     * Invariant: a generation starts only after every older same-process generation has finished its teardown.
     * Rows over who finishes first: the middle generation stopped before it awaited the oldest (startup cancelled,
     * PaneldService.onDestroy completes its lease from the startup job), the oldest finishing first, and the
     * middle finishing after it.
     */
    @Test fun aGenerationStoppedBeforeAwaitingItsPredecessorCannotOpenItsSuccessorAheadOfIt() {
        data class Row(val name: String, val order: List<String>, val thirdOpensAfter: String)
        val rows = listOf(
            Row("the middle generation is cancelled while the oldest is still closing", listOf("B", "A"), "A"),
            Row("the oldest finishes, then the cancelled middle one", listOf("A", "B"), "B"),
        )
        for (row in rows) {
            val barrier = ServiceRestartBarrier()
            val leases = mapOf("A" to barrier.enter(), "B" to barrier.enter())
            val third = barrier.enter()
            val thirdStarted = CountDownLatch(1)
            val pool = Executors.newSingleThreadExecutor()
            try {
                leases.getValue("A").awaitPredecessor()
                pool.submit { third.awaitPredecessor(); thirdStarted.countDown() }
                for (name in row.order) {
                    leases.getValue(name).completeTeardown()
                    val opened = thirdStarted.await(if (name == row.thirdOpensAfter) 1_000 else 150, TimeUnit.MILLISECONDS)
                    val expected = name == row.thirdOpensAfter
                    assertTrue("${row.name}: after $name finishes the third generation is ${if (opened) "open" else "waiting"}", opened == expected)
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test fun cleanTeardownOpensOnlyItsImmediateSuccessor() {
        val barrier = ServiceRestartBarrier()
        val first = barrier.enter()
        val replacement = barrier.enter()
        val third = barrier.enter()
        val firstStarted = CountDownLatch(1)
        val replacementStarted = CountDownLatch(1)
        val thirdStarted = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)

        try {
            val initialStartup = pool.submit {
                first.awaitPredecessor()
                firstStarted.countDown()
            }
            val replacementStartup = pool.submit {
                replacement.awaitPredecessor()
                replacementStarted.countDown()
            }
            val thirdStartup = pool.submit {
                third.awaitPredecessor()
                thirdStarted.countDown()
            }

            assertTrue(firstStarted.await(1, TimeUnit.SECONDS))
            initialStartup.get(1, TimeUnit.SECONDS)
            assertFalse(replacementStarted.await(150, TimeUnit.MILLISECONDS))
            assertFalse(thirdStarted.await(150, TimeUnit.MILLISECONDS))

            first.completeTeardown()
            first.completeTeardown()
            assertTrue(replacementStarted.await(1, TimeUnit.SECONDS))
            replacementStartup.get(1, TimeUnit.SECONDS)
            assertFalse(thirdStarted.await(150, TimeUnit.MILLISECONDS))

            replacement.completeTeardown()
            assertTrue(thirdStarted.await(1, TimeUnit.SECONDS))
            thirdStartup.get(1, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }
}
