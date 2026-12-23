package io.panelassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The turn-off version 1.0.0 and earlier queued when their panel lost its Area, met after an update. */
class AutoSleepFencedReplayTest {
    @Test fun `direct ON commit and discard can overlap replay without deadlock or stale OFF`() {
        val authority = LiveSettingAuthority(setOf("auto_sleep"), queued(fence = 2L))
        val enabled = AtomicBoolean(false)
        val generation = AtomicLong(2L)
        val refreshes = AtomicInteger()
        val staleBridgeCalls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val replay = thread {
            authority.replay { _, _, _, fence ->
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                applyAutoSleepFencedReplay(
                    fence = checkNotNull(fence),
                    currentGeneration = generation.get(),
                    currentEnabled = enabled.get(),
                    persistOff = { error("stale replay attempted persistence") },
                    refreshController = { refreshes.incrementAndGet() },
                    applyBridge = { staleBridgeCalls.incrementAndGet(); LiveSettingApplyResult.APPLIED },
                )
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))

        enabled.set(true)
        generation.set(3L)
        val directOn = thread {
            acceptCommittedAutoSleepSetting(authority) { refreshes.incrementAndGet() }
        }
        directOn.join(1_000L)
        assertFalse("direct ON callback deadlocked behind replay", directOn.isAlive)
        release.countDown()
        replay.join(1_000L)

        assertFalse(replay.isAlive)
        assertTrue(enabled.get())
        assertEquals(3L, generation.get())
        assertEquals(1, refreshes.get())
        assertEquals(0, staleBridgeCalls.get())
        assertTrue(authority.pendingSnapshot().isEmpty())
    }

    @Test fun `fenced replay discards OFF after a newer generation even if direct discard was interrupted`() {
        var persisted = false
        var bridged = false
        val result = applyAutoSleepFencedReplay(
            fence = 2L,
            currentGeneration = 3L,
            currentEnabled = true,
            persistOff = { persisted = true; AutoSleepWriteResult.COMMITTED },
            refreshController = {},
            applyBridge = { bridged = true; LiveSettingApplyResult.APPLIED },
        )

        assertEquals(LiveSettingApplyResult.APPLIED, result)
        assertFalse(persisted)
        assertFalse(bridged)
    }

    @Test fun `fenced replay completes a journaled OFF whose config commit was interrupted`() {
        var enabled = true
        var generation = 1L
        var refreshes = 0
        var bridged = 0
        val result = applyAutoSleepFencedReplay(
            fence = 2L,
            currentGeneration = generation,
            currentEnabled = enabled,
            persistOff = { expected ->
                if (generation != expected || !enabled) null else {
                    enabled = false
                    generation++
                    AutoSleepWriteResult.COMMITTED
                }
            },
            refreshController = { refreshes++ },
            applyBridge = { bridged++; LiveSettingApplyResult.APPLIED },
        )

        assertEquals(LiveSettingApplyResult.APPLIED, result)
        assertFalse(enabled)
        assertEquals(2L, generation)
        assertEquals(1, refreshes)
        assertEquals(1, bridged)
    }

    private fun queued(fence: Long) = object : LiveSettingAuthority.Journal {
        private val values = linkedMapOf("auto_sleep" to LiveSettingAuthority.Pending("false", "true", fence))
        override fun load() = values.toMap()
        override fun put(key: String, value: LiveSettingAuthority.Pending) = true.also { values[key] = value }
        override fun remove(key: String) = true.also { values.remove(key) }
    }
}
