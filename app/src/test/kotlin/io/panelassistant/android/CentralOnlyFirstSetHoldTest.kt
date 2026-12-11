package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.RendererEntityHold
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Drive the actual renderer admission, its deadline and the Config transaction that supplies the first set. */
class CentralOnlyFirstSetHoldTest {
    @Before fun onlyCentral() {
        assumeTrue(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)
        RendererEntityHold.ended()
    }

    @Test fun freshPanelWaitsOnceForThisDashboardWithoutStartingTheLocalLearner() {
        val config = EntityHoldRig.freshLearner("kitchen")
        EntityHoldRig(config).use { rig ->
            assertNull(RendererEntityHold.snapshot())
            rig.start()
            assertEquals(listOf("server_set"), rig.shown.map { it.wire })
            assertTrue(rig.admitted.isEmpty())
            rig.advance(RendererEntityHold.BOUND_MS - 1)
            assertTrue(rig.admitted.isEmpty())
            rig.advance(1)
            assertTrue(rig.admitted.single().startsWith("disabled"))
            assertFalse(rig.gate.holdsRenderer(config))
            assertTrue(rig.retries.isEmpty())
            assertTrue(rig.probes.isEmpty())

            EntityHoldRig(config, startAt = rig.now).use { next ->
                next.start()
                assertTrue(next.shown.isEmpty())
                assertTrue(next.admitted.single().startsWith("disabled"))
                config.setHomeDashboard("/kitchen/another-view")
                assertFalse(next.gate.holdsRenderer(config))
                config.setHomeDashboard("/another-dashboard/view")
                assertTrue(next.gate.holdsRenderer(config))
                next.start()
                next.advance(RendererEntityHold.BOUND_MS - 1)
                assertEquals(1, next.admitted.size)
                next.advance(1)
                assertEquals(2, next.admitted.size)
            }
        }
    }

    @Test fun elapsedWaitOnLovelaceStartsAgainForANewAccountOnTheSameServer() {
        val config = EntityHoldRig.freshLearner("/lovelace")
        assertTrue(config.setHaConnection(config.haUrl, "first account"))
        EntityHoldRig(config).use { rig ->
            rig.start()
            rig.advance(RendererEntityHold.BOUND_MS)
            assertTrue(rig.admitted.single().startsWith("disabled"))
            assertFalse(rig.gate.holdsRenderer(config))

            assertTrue(config.setHaConnection(config.haUrl, "second account"))
            rig.start()
            assertEquals("replacement account gets a new wait", 1, rig.admitted.size)
            assertEquals("server_set", rig.shown.last().wire)
            rig.advance(RendererEntityHold.BOUND_MS - 1)
            assertEquals(1, rig.admitted.size)
            rig.advance(1)
            assertEquals(2, rig.admitted.size)
            assertTrue(rig.admitted.last().startsWith("disabled"))
        }
    }

    @Test fun staleDeadlineCannotOpenNewDashboardWhileItsOwnWaitIsStillRunning() {
        val config = EntityHoldRig.freshLearner("office")
        EntityHoldRig(config).use { rig ->
            rig.start()
            assertEquals("server_set", rig.shown.last().wire)
            rig.advance(RendererEntityHold.BOUND_MS - 1)
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val first = AtomicBoolean(true)
            rig.beforeConfigRead = {
                if (first.compareAndSet(true, false)) {
                    started.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                }
            }
            runBlocking {
                val oldDeadline = async(Dispatchers.Default) { rig.gate.releaseEntityHold() }
                try {
                    assertTrue(started.await(10, TimeUnit.SECONDS))
                    config.setHomeDashboard("/kitchen")
                    rig.start()
                    rig.advance(1)
                } finally {
                    resume.countDown()
                }
                oldDeadline.await()
            }
            assertTrue(rig.admitted.isEmpty())
            rig.advance(RendererEntityHold.BOUND_MS - 2)
            assertTrue(rig.admitted.isEmpty())
            rig.advance(1)
            assertTrue(rig.admitted.single().startsWith("disabled"))
        }
    }

    @Test fun previousAutoReleaseOpensUnfilteredOnSameOriginBeforeAccountDefaultResolution() {
        val prefs = fakePreferences(initial = mapOf(
            "ha_url" to "https://office.example", "home_dashboard" to "/kitchen", "dashboard_entity_learning" to true,
        ))
        val config = Config(prefs.instance)
        config.prepareDashboardEntityInstance(config.haUrl, "/kitchen", "instance")
        assertEquals(ServedEntityFilterStatus.APPLIED, config.commitServedEntityFilter(
            config.dashboardEntityInstanceKey, emptyList(), EntityFilterProtocol.hash(emptyList()),
            expectedFirstTarget = config.dashboardEntityTargetKey,
        ).status)
        config.setHomeDashboard("")
        assertEquals(ServedEntityFilterStatus.APPLIED, config.releaseServedEntityFilter(config.dashboardEntityInstanceKey).status)
        RendererEntityHold.ended()
        EntityHoldRig(Config(prefs.instance)).use { rig ->
            rig.start()
            assertTrue(rig.admitted.single().startsWith("disabled"))
            assertTrue(rig.shown.isEmpty())
        }
        val moved = Config(fakePreferences(prefs.values + ("ha_url" to "https://elsewhere.example")).instance)
        EntityHoldRig(moved).use { rig ->
            rig.start()
            assertTrue(rig.admitted.isEmpty())
            assertEquals("server_set", rig.shown.last().wire)
        }
    }

    @Test fun confirmedEmptySetEndsFirstWaitAndTypedReleaseKeepsDashboardOpen() {
        val config = EntityHoldRig.freshLearner("kitchen")
        config.prepareDashboardEntityInstance(config.haUrl, "/kitchen", "instance")
        EntityHoldRig(config).use { rig ->
            rig.start()
            assertEquals("server_set", rig.shown.last().wire)
            rig.advance(1_000)
            val result = config.commitServedEntityFilter(
                config.dashboardEntityInstanceKey, emptyList(), EntityFilterProtocol.hash(emptyList()),
                expectedFirstTarget = config.dashboardEntityTargetKey,
            )
            assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
            assertTrue(result.streamChanged)
            assertFalse(rig.gate.holdsRenderer(config))
            assertTrue(runBlocking { rig.gate.prepareEntityFilter(config) }.signature.startsWith("enabled:"))
            assertEquals(ServedEntityFilterStatus.APPLIED, config.releaseServedEntityFilter(config.dashboardEntityInstanceKey).status)
            assertFalse(rig.gate.holdsRenderer(config))
            rig.start()
            assertTrue(rig.admitted.single().startsWith("disabled"))
            config.setHomeDashboard("/moved/view")
            assertTrue(rig.gate.holdsRenderer(config))
        }
    }
}
