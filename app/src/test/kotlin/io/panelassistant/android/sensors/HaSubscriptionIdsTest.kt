package io.panelassistant.android.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ids are correlation keys on one multiplexed socket. A collision does not fail loudly — it makes
 * one message answer for another — so the arithmetic is asserted directly rather than inferred from a
 * green stream test.
 */
class HaSubscriptionIdsTest {
    @Test fun everySubscriptionIdIsDistinct() {
        for (batches in 0..4) {
            val all = haSubscriptionIds(batches).entityBatchIds
            assertEquals("batches=$batches must allocate distinct ids", all.size, all.toSet().size)
        }
    }

    @Test fun noPingIdCanCollideWithASubscriptionId() {
        for (batches in 0..4) {
            val subject = haSubscriptionIds(batches)
            val taken = subject.allSubscriptionIds
            (0 until 50).forEach { step ->
                val wireId = 10 + step + subject.pingIdOffset
                assertTrue("ping wire id $wireId collides with a subscription", wireId !in taken)
            }
        }
    }

    @Test fun thePingOffsetCountsEverySubscription() {
        val subject = haSubscriptionIds(2)
        assertEquals(2, subject.pingIdOffset)
        assertEquals(subject.allSubscriptionIds.size, subject.pingIdOffset)
    }

    @Test fun entityBatchIdsStartAtOneAndAreContiguous() {
        assertEquals(listOf(1, 2, 3), haSubscriptionIds(3).entityBatchIds)
    }
}
