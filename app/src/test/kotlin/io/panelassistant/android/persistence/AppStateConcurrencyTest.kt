package io.panelassistant.android.persistence

import android.content.SharedPreferences
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateConcurrencyTest {
    @Test fun concurrentFactoryAccessConstructsOneValue() {
        val cache = AtomicFactoryCache<String, Any>()
        val constructed = AtomicInteger()
        val start = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(12)
        try {
            val results = (1..48).map {
                callers.submit<Any> {
                    start.await()
                    cache.getOrCreate("namespace") {
                        constructed.incrementAndGet()
                        Thread.sleep(5)
                        Any()
                    }
                }
            }
            start.countDown()
            val first = results.first().get(5, TimeUnit.SECONDS)
            results.drop(1).forEach { assertSame(first, it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, constructed.get())
        } finally {
            callers.shutdownNow()
        }
    }

    @Test fun applyPublishesMemoryAndListenersBeforeBackgroundPersistenceCompletes() {
        val persistenceStarted = CountDownLatch(1)
        val releasePersistence = CountDownLatch(1)
        val persistence = RecordingPersistence(
            persistBlock = {
                persistenceStarted.countDown()
                releasePersistence.await(5, TimeUnit.SECONDS)
            },
        )
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )

            preferences.edit().putString("mode", "ready").apply()

            assertEquals("ready", preferences.getString("mode", null))
            assertEquals(listOf("mode"), changed)
            assertTrue(persistenceStarted.await(5, TimeUnit.SECONDS))
            assertTrue(persistence.events.isEmpty())
        } finally {
            releasePersistence.countDown()
            writer.shutdown()
            assertTrue(writer.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(listOf("persist:mode"), persistence.events)
    }

    @Test fun commitWaitsBehindEarlierApplyAndPreservesWriteOrder() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val persistence = RecordingPersistence(
            persistBlock = { mutation ->
                if ("first" in mutation.changes) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
            },
        )
        val writer = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val secondVisible = CountDownLatch(1)
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == "second") secondVisible.countDown()
                },
            )
            preferences.edit().putInt("first", 1).apply()
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

            val committed = caller.submit<Boolean> {
                preferences.edit().putInt("second", 2).commit()
            }
            assertTrue(secondVisible.await(5, TimeUnit.SECONDS))
            assertFalse(committed.isDone)
            assertEquals(2, preferences.getInt("second", 0))

            releaseFirst.countDown()
            assertTrue(committed.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("persist:first", "persist:second"), persistence.events)
        } finally {
            releaseFirst.countDown()
            caller.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun durableVisibilityCommitPublishesOnlyAfterPersistenceAndRetainsPriorStateOnFailure() {
        val persistenceStarted = CountDownLatch(1)
        val releasePersistence = CountDownLatch(1)
        val persistence = RecordingPersistence(
            persistBlock = {
                persistenceStarted.countDown()
                releasePersistence.await(5, TimeUnit.SECONDS)
            },
            failFirstPersist = true,
        )
        val writer = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )

            val failed = caller.submit<Boolean> {
                preferences.commitWithDurableVisibility { putString("ownership", "allow") }
            }
            assertTrue(persistenceStarted.await(5, TimeUnit.SECONDS))
            assertFalse(failed.isDone)
            assertFalse(preferences.contains("ownership"))
            assertTrue(changed.isEmpty())

            releasePersistence.countDown()
            assertFalse(failed.get(5, TimeUnit.SECONDS))
            assertFalse(preferences.contains("ownership"))
            assertTrue(changed.isEmpty())

            assertTrue(
                preferences.commitWithDurableVisibility { putString("ownership", "allow") },
            )
            assertEquals("allow", preferences.getString("ownership", null))
            assertEquals(listOf("ownership"), changed)
            assertEquals(listOf("persist:ownership", "replace:ownership"), persistence.events)
        } finally {
            releasePersistence.countDown()
            caller.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun failedDurableVisibilityRemovalLeavesOwnershipVisibleForRetry() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            assertTrue(
                preferences.commitWithDurableVisibility { putString("ownership", "foreground") },
            )

            assertFalse(preferences.commitWithDurableVisibility { remove("ownership") })
            assertEquals("foreground", preferences.getString("ownership", null))

            assertTrue(preferences.commitWithDurableVisibility { remove("ownership") })
            assertFalse(preferences.contains("ownership"))
            assertEquals(
                listOf("persist:ownership", "persist:ownership", "replace:"),
                persistence.events,
            )
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun configBatchFailureRetainsPriorValuesAndListenersUntilRetrySucceeds() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            assertTrue(
                preferences.commitWithDurableVisibility { putString("panel_id", "old_panel") },
            )
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )
            val config = Config(preferences)
            val afterCommitCalls = AtomicInteger()

            assertFalse(config.applyBatch({ afterCommitCalls.incrementAndGet() }) {
                config.setPanelId("new_panel")
                config.setHttpAllowedHosts("panel.example")
            })

            assertEquals("old_panel", config.panelId)
            assertEquals("", config.httpAllowedHostsRaw)
            assertTrue(changed.isEmpty())
            assertEquals(0, afterCommitCalls.get())

            assertTrue(config.applyBatch({ afterCommitCalls.incrementAndGet() }) {
                config.setPanelId("new_panel")
                config.setHttpAllowedHosts("panel.example")
            })

            assertEquals("new_panel", config.panelId)
            assertEquals("panel.example", config.httpAllowedHostsRaw)
            assertEquals(setOf("panel_id", "http_allowed_hosts"), changed.toSet())
            assertEquals(1, afterCommitCalls.get())
            assertEquals(
                mapOf("panel_id" to "new_panel", "http_allowed_hosts" to "panel.example"),
                persistence.replacedSnapshot,
            )
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun configBatchPublishesValuesListenersAndCallbackOnlyAfterDurability() {
        val persistenceStarted = CountDownLatch(1)
        val releasePersistence = CountDownLatch(1)
        val persistence = RecordingPersistence(
            persistBlock = {
                persistenceStarted.countDown()
                releasePersistence.await(5, TimeUnit.SECONDS)
            },
        )
        val writer = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )
            val config = Config(preferences)
            val afterCommitCalls = AtomicInteger()

            val committed = caller.submit<Boolean> {
                config.applyBatch({ afterCommitCalls.incrementAndGet() }) {
                    config.setPanelId("new_panel")
                    config.setHttpAllowedHosts("panel.example")
                }
            }
            assertTrue(persistenceStarted.await(5, TimeUnit.SECONDS))

            assertFalse(committed.isDone)
            assertFalse(preferences.contains("panel_id"))
            assertEquals("", config.httpAllowedHostsRaw)
            assertTrue(changed.isEmpty())
            assertEquals(0, afterCommitCalls.get())

            releasePersistence.countDown()
            assertTrue(committed.get(5, TimeUnit.SECONDS))
            assertEquals("new_panel", config.panelId)
            assertEquals("panel.example", config.httpAllowedHostsRaw)
            assertEquals(setOf("panel_id", "http_allowed_hosts"), changed.toSet())
            assertEquals(1, afterCommitCalls.get())
        } finally {
            releasePersistence.countDown()
            caller.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun failedRawLiveSettingCommitKeepsOldValueAndIdenticalRetryAdmitted() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val config = Config(preferences)
            val zoom = requireNotNull(SettingsRegistry.spec("dashboard_zoom"))
            assertTrue(config.commitRaw(zoom, "100"))
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )

            assertFalse(config.commitRaw(zoom, "125"))
            assertEquals("100", config.getRaw(zoom))
            assertTrue(changed.isEmpty())

            assertTrue(config.commitRaw(zoom, "125"))
            assertEquals("125", config.getRaw(zoom))
            assertEquals(listOf("dashboard_zoom"), changed)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun failedAreaLiveCommitPublishesNeitherValueNorOverrideAndRetryPublishesBoth() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val config = Config(preferences)
            val area = requireNotNull(SettingsRegistry.spec("ha_area"))
            assertTrue(config.commitRaw(area, "Office"))
            assertEquals("Office", config.haArea)
            assertTrue(config.haAreaUserOverride)
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )

            assertFalse(config.commitRaw(area, ""))
            assertEquals("Office", config.haArea)
            assertTrue(config.haAreaUserOverride)
            assertTrue(changed.isEmpty())

            assertTrue(config.commitRaw(area, ""))
            assertEquals("", config.haArea)
            assertFalse(config.haAreaUserOverride)
            assertEquals(setOf("ha_area", "device_local_ha_area_user_override"), changed.toSet())
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun failedBooleanSideEffectAuthorityCommitKeepsOldGetterUntilRetry() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val config = Config(preferences)
            assertTrue(config.commitKioskLock(true))

            assertFalse(config.commitKioskLock(false))
            assertTrue(config.kioskLock)

            assertTrue(config.commitKioskLock(false))
            assertFalse(config.kioskLock)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun callerStagedConfigCommitAlsoDefersPublicationUntilDurable() {
        val persistence = RecordingPersistence(failPersistCall = 2)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            val config = Config(preferences)
            val zoom = requireNotNull(SettingsRegistry.spec("dashboard_zoom"))
            config.editor().also { editor ->
                config.stage(editor, zoom, "100")
                assertTrue(config.commit(editor))
            }
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )
            val retryable = config.editor().also { config.stage(it, zoom, "125") }

            assertFalse(config.commit(retryable))
            assertEquals("100", config.getRaw(zoom))
            assertTrue(changed.isEmpty())

            assertTrue(config.commit(retryable))
            assertEquals("125", config.getRaw(zoom))
            assertEquals(listOf("dashboard_zoom"), changed)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun nextWriteReconcilesCompleteSnapshotAfterFailedApply() {
        val persistence = RecordingPersistence(failFirstPersist = true)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            preferences.edit().putString("first", "one").apply()

            assertTrue(preferences.edit().putString("second", "two").commit())

            assertEquals(listOf("persist:first", "replace:first,second"), persistence.events)
            assertEquals(mapOf("first" to "one", "second" to "two"), persistence.replacedSnapshot)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun onlyWhatChangedIsWrittenAndAnUnchangedSaveOrStopWritesNothing() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            assertTrue(preferences.edit().putString("first", "one").putInt("second", 2).commit())

            preferences.edit().putString("first", "one").apply()
            assertTrue(preferences.edit().putInt("second", 2).remove("never_set").commit())
            assertTrue(preferences.commitWithDurableVisibility { putString("first", "one") })
            assertTrue(preferences.edit().clear().putString("first", "one").putInt("second", 2).commit())
            assertTrue(preferences.edit().putString("first", "one").putInt("second", 3).commit())
            assertTrue(preferences.edit().putLong("second", 3L).commit())
            assertTrue(preferences.flush(5_000))
            assertTrue(preferences.flush(5_000))

            assertEquals(listOf("persist:first,second", "persist:second", "persist:second"), persistence.events)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun clearingWritesTheRemovedAndTheChangedKeysAndLeavesTheRestStored() {
        val persistence = SnapshotPersistence()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            assertTrue(preferences.edit().putInt("kept", 1).putInt("changed", 1).putInt("removed", 1).commit())

            assertTrue(preferences.edit().clear().putInt("kept", 1).putInt("changed", 2).commit())

            assertEquals(mapOf("kept" to 1, "changed" to 2), persistence.snapshot())
        } finally {
            writer.shutdownNow()
        }
    }

    /** `verifyLegacyAutoRows` accepts the filter only if it was saved after the scan that last confirmed it. */
    @Test fun aScanThatConfirmsTheEntityFilterStillStampsIt() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            repeat(2) {
                assertTrue(
                    preferences.edit().putString("dashboard_entity_filter_ids", "light.a").putBoolean("applied", true).commit(),
                )
            }
            assertTrue(preferences.edit().putBoolean("applied", false).commit())

            assertEquals(
                listOf("persist:dashboard_entity_filter_ids,applied", "persist:dashboard_entity_filter_ids", "persist:applied"),
                persistence.events,
            )
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun aSaveTheWriterNeverAcceptedGoesWithTheNextOne() {
        val refuse = AtomicBoolean(false)
        val writer = object : ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) {
            override fun execute(command: Runnable) {
                if (refuse.getAndSet(false)) throw RejectedExecutionException("scripted")
                super.execute(command)
            }
        }
        val persistence = SnapshotPersistence()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            refuse.set(true)
            assertFalse(preferences.edit().putInt("first", 1).commit())

            assertTrue(preferences.edit().putInt("second", 2).commit())

            assertEquals(mapOf("first" to 1, "second" to 2), persistence.snapshot())
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun aStopWhoseRepairFailsSaysSoAndTheNextOneTriesAgain() {
        val persistence = RecordingPersistence(failFirstPersist = true, failFirstReplace = true)
        val writer = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            preferences.edit().putString("first", "one").apply()

            assertFalse(preferences.flush(5_000))
            assertTrue(preferences.flush(5_000))

            assertEquals(listOf("persist:first", "replace:first", "replace:first"), persistence.events)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun aFailedSaveIsWrittenByTheNextIdenticalSaveOrByTheStop() {
        listOf<Pair<String, (SqliteStatePreferences) -> Boolean>>(
            "identical save" to { it.edit().putString("first", "one").commit() },
            "stop" to { it.flush(5_000) },
        ).forEach { (name, retry) ->
            val persistence = RecordingPersistence(failFirstPersist = true)
            val writer = Executors.newSingleThreadExecutor()
            try {
                val preferences = SqliteStatePreferences(persistence, writer)
                assertFalse(name, preferences.edit().putString("first", "one").commit())

                assertTrue(name, retry(preferences))
                assertTrue(name, preferences.flush(5_000))

                assertEquals(name, listOf("persist:first", "replace:first"), persistence.events)
            } finally {
                writer.shutdownNow()
            }
        }
    }

    @Test fun shutdownDrainWaitsForBlockedApplyToBecomeDurable() {
        val persistenceStarted = CountDownLatch(1)
        val releasePersistence = CountDownLatch(1)
        val persistence = RecordingPersistence(
            persistBlock = {
                persistenceStarted.countDown()
                releasePersistence.await(5, TimeUnit.SECONDS)
            },
        )
        val writer = Executors.newSingleThreadExecutor()
        val shutdown = Executors.newSingleThreadExecutor()
        try {
            val preferences = SqliteStatePreferences(persistence, writer)
            preferences.edit().putString("mode", "saved-before-replace").apply()
            assertTrue(persistenceStarted.await(5, TimeUnit.SECONDS))

            val drained = shutdown.submit<Boolean> { preferences.flush(5_000) }
            assertThrows(TimeoutException::class.java) { drained.get(300, TimeUnit.MILLISECONDS) }

            releasePersistence.countDown()
            assertTrue(drained.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("persist:mode"), persistence.events)
        } finally {
            releasePersistence.countDown()
            shutdown.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun quiesceDefersRacingApplyUntilFailedInstallReopensAdmission() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        val admission = StateMutationAdmission()
        val applyStarted = CountDownLatch(1)
        try {
            val preferences = SqliteStatePreferences(persistence, writer, admission)
            val changed = Collections.synchronizedList(mutableListOf<String>())
            preferences.registerOnSharedPreferenceChangeListener(
                SharedPreferences.OnSharedPreferenceChangeListener { _, key -> changed += key },
            )
            val quiescence = quiesceStateWrites(admission) { true }
            assertTrue(quiescence != null)

            val applying = caller.submit<Unit> {
                applyStarted.countDown()
                preferences.edit().putString("racing_apply", "durable").apply()
            }
            assertTrue(applyStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(100)
            assertFalse(applying.isDone)
            assertFalse(preferences.contains("racing_apply"))
            assertTrue(changed.isEmpty())

            quiescence!!.close()
            applying.get(5, TimeUnit.SECONDS)
            assertTrue(preferences.flush(5_000))
            assertEquals("durable", preferences.getString("racing_apply", null))
            assertEquals(listOf("racing_apply"), changed)
            assertEquals(listOf("persist:racing_apply"), persistence.events)
        } finally {
            caller.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun quiesceFlushExcludesAdmittedWritesUntilTheLeaseCloses() {
        val admission = StateMutationAdmission()
        val flushEntered = CountDownLatch(1)
        val releaseFlush = CountDownLatch(1)
        val frozenWriteEntered = CountDownLatch(1)
        val quiescer = Executors.newSingleThreadExecutor()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val quiescence = quiescer.submit<StateQuiescence?> {
                quiesceStateWrites(admission) {
                    flushEntered.countDown()
                    releaseFlush.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(flushEntered.await(5, TimeUnit.SECONDS))

            val racingWrite = writer.submit<Unit> {
                admission.admit {
                    frozenWriteEntered.countDown()
                }
            }
            assertFalse(frozenWriteEntered.await(100, TimeUnit.MILLISECONDS))

            releaseFlush.countDown()
            val activeQuiescence = quiescence.get(5, TimeUnit.SECONDS)
            assertTrue(activeQuiescence != null)
            assertFalse(frozenWriteEntered.await(100, TimeUnit.MILLISECONDS))

            activeQuiescence!!.close()
            racingWrite.get(5, TimeUnit.SECONDS)
            assertTrue(frozenWriteEntered.await(5, TimeUnit.SECONDS))
        } finally {
            releaseFlush.countDown()
            quiescer.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun concurrentAppliesWaitForQuiescenceThenPreserveCandidatePersistenceAndPublication() {
        val persistence = SnapshotPersistence()
        val writer = Executors.newSingleThreadExecutor()
        val callers = Executors.newFixedThreadPool(2)
        val admission = StateMutationAdmission()
        val start = CountDownLatch(1)
        try {
            val preferences = SqliteStatePreferences(persistence, writer, admission)
            val quiescence = quiesceStateWrites(admission) { true }
            assertTrue(quiescence != null)

            val first = callers.submit<Unit> {
                start.await()
                preferences.edit().putString("first", "one").apply()
            }
            val second = callers.submit<Unit> {
                start.await()
                preferences.edit().putString("second", "two").apply()
            }
            start.countDown()
            Thread.sleep(100)
            assertFalse(first.isDone)
            assertFalse(second.isDone)
            assertTrue(preferences.all.isEmpty())

            quiescence!!.close()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertTrue(preferences.flush(5_000))

            assertEquals(
                mapOf("first" to "one", "second" to "two"),
                preferences.all,
            )
            assertEquals(
                mapOf("first" to "one", "second" to "two"),
                persistence.snapshot(),
            )
        } finally {
            callers.shutdownNow()
            writer.shutdownNow()
        }
    }

    @Test fun failedInstallCanCloseQuiescenceAndRestoreAsyncAdmission() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        val admission = StateMutationAdmission()
        try {
            val preferences = SqliteStatePreferences(persistence, writer, admission)
            assertTrue(preferences.edit().putString("before", "durable").commit())

            val quiescence = quiesceStateWrites(admission) { true }
            assertTrue(quiescence != null)
            quiescence!!.close()
            assertTrue(preferences.edit().putString("after", "accepted").commit())
            assertEquals("accepted", preferences.getString("after", null))
            assertEquals(listOf("persist:before", "persist:after"), persistence.events)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun failedQuiesceDrainReopensMutationAdmission() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        val admission = StateMutationAdmission()
        try {
            val preferences = SqliteStatePreferences(persistence, writer, admission)

            assertTrue(quiesceStateWrites(admission) { false } == null)
            assertTrue(preferences.edit().putString("retry", "accepted").commit())
            assertEquals("accepted", preferences.getString("retry", null))
            assertEquals(listOf("persist:retry"), persistence.events)
        } finally {
            writer.shutdownNow()
        }
    }

    @Test fun throwingQuiesceDrainReopensMutationAdmission() {
        val persistence = RecordingPersistence()
        val writer = Executors.newSingleThreadExecutor()
        val admission = StateMutationAdmission()
        try {
            val preferences = SqliteStatePreferences(persistence, writer, admission)

            assertTrue(quiesceStateWrites(admission) { error("unexpected flush failure") } == null)
            assertTrue(preferences.edit().putString("retry", "accepted").commit())
            assertEquals("accepted", preferences.getString("retry", null))
            assertEquals(listOf("persist:retry"), persistence.events)
        } finally {
            writer.shutdownNow()
        }
    }

    private class RecordingPersistence(
        private val persistBlock: (StateMutation) -> Unit = {},
        private val failFirstPersist: Boolean = false,
        private val failPersistCall: Int? = null,
        private val failFirstReplace: Boolean = false,
    ) : StateNamespacePersistence {
        val events = Collections.synchronizedList(mutableListOf<String>())
        @Volatile var replacedSnapshot: Map<String, Any>? = null
        private val persistCalls = AtomicInteger()

        override fun initialize(): Map<String, Any> = emptyMap()

        override fun persist(mutation: StateMutation): Boolean {
            persistBlock(mutation)
            events += "persist:${mutation.changes.keys.joinToString(",")}"
            val call = persistCalls.incrementAndGet()
            return !(failFirstPersist && call == 1) && call != failPersistCall
        }

        override fun replace(snapshot: Map<String, Any>): Boolean {
            replacedSnapshot = snapshot
            events += "replace:${snapshot.keys.joinToString(",")}"
            return !(failFirstReplace && events.count { it.startsWith("replace:") } == 1)
        }
    }

    private class SnapshotPersistence : StateNamespacePersistence {
        private val values = linkedMapOf<String, Any>()

        override fun initialize(): Map<String, Any> = emptyMap()

        @Synchronized
        override fun persist(mutation: StateMutation): Boolean {
            mutation.changes.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }

        @Synchronized
        override fun replace(snapshot: Map<String, Any>): Boolean {
            values.clear()
            values.putAll(snapshot)
            return true
        }

        @Synchronized
        fun snapshot(): Map<String, Any> = values.toMap()
    }
}
