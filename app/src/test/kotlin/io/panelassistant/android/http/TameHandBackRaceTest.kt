package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.control.TameActuators
import io.panelassistant.android.control.TameOwnedMarkers
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.control.TAME_MUTATION_LOCK
import io.panelassistant.android.control.HandBackHomePolicy
import io.panelassistant.android.control.TameDesiredStateReconciler
import io.panelassistant.android.control.TamePackageObservation
import io.panelassistant.android.control.TamePackagePresence
import io.panelassistant.android.control.TamePackageSafety
import io.panelassistant.android.control.TameStatePolicy
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateNamespacePersistence
import io.panelassistant.android.persistence.commitWithDurableVisibility
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invariant: once a hand-back has given HOME back to the vendor launcher, no reconcile pass leaves that launcher
 * disabled, whenever the pass was admitted: one already acting on the launcher finishes before the hand-back
 * reads anything, and one that starts during the hand-back sees the cleared selection.
 *
 * The owner's hand-back request through the route and the production [handBackHomeDependencies], and the
 * authority's production constructor, both over one real [io.panelassistant.android.Config] holding the saved
 * selection and the original HOME. Only TameController's package actions are replaced ([TameActuators] over one
 * fake package, overlay and HOME backend, driving the real [TameDesiredStateReconciler]); the ownership markers live
 * in the real state store.
 */
class TameHandBackRaceTest {
    private enum class Step { STOP, DISABLE, OVERLAY }

    private class Row(val name: String, val holdPassAt: Step? = null, val passDuringHandBack: Boolean = false)

    @Test(timeout = 60_000)
    fun `a hand-back leaves the vendor launcher enabled and HOME whatever pass overlaps it`() {
        val rows = listOf(
            Row("a pass between stopping the launcher and disabling it", holdPassAt = Step.DISABLE),
            Row("a pass before it stops the launcher", holdPassAt = Step.STOP),
            Row("a pass between disabling the launcher and denying its overlay", holdPassAt = Step.OVERLAY),
            Row("a pass requested while the hand-back is running", passDuringHandBack = true),
            Row("control: no pass overlaps"),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertEquals(emptyList<String>(), failures)
    }

    private fun runRow(row: Row): String? {
        val markerKey = TameStatePolicy.markerKey(LAUNCHER)
        val writer = Executors.newSingleThreadExecutor()
        val state = SqliteStatePreferences(MapPersistence(mapOf(markerKey to "foreground")), writer)
        // The durable selection and the original HOME live in the real Config; the launcher is tamed and owned.
        val passReads = AtomicInteger()
        val config = Config(fakePreferences(
            mapOf("tame_vendor_packages" to LAUNCHER, "device_local_previous_home_component" to LAUNCHER_HOME),
            onGetString = { key, _ -> if (key == "tame_vendor_packages" && onPassThread()) passReads.incrementAndGet() },
        ).instance)
        val disabled = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add(LAUNCHER) }
        val overlay = java.util.concurrent.ConcurrentHashMap(mapOf(LAUNCHER to "deny"))
        val home = AtomicReference("$OWN/.DashboardActivity")

        val passHeld = CountDownLatch(1)
        val releasePass = CountDownLatch(1)
        val handBackHeld = CountDownLatch(1)
        val releaseHandBack = CountDownLatch(1)
        fun step(at: Step) {
            if (row.holdPassAt == at && passHeld.count > 0) {
                passHeld.countDown()
                check(releasePass.await(10, TimeUnit.SECONDS))
            }
        }
        val reconciler = TameDesiredStateReconciler(
            readOwned = { TameStatePolicy.parseOwnedMarkers(state.all) },
            observePackages = { packages ->
                packages.associateWith { TamePackageObservation(TamePackagePresence.PRESENT, TamePackageSafety.SAFE) }
            },
            reassert = { pkg ->
                TameStatePolicy.reassertOwnership(
                    markerExists = state.contains(TameStatePolicy.markerKey(pkg)),
                    markerMode = state.getString(TameStatePolicy.markerKey(pkg), null),
                    captureMode = { overlay[pkg] },
                    persistMarker = { mode -> state.commitWithDurableVisibility { putString(TameStatePolicy.markerKey(pkg), mode) } },
                    mutate = {
                        step(Step.STOP)
                        step(Step.DISABLE)
                        disabled += pkg
                        // Android drops a disabled package's HOME role; the remaining home is ha-paneld.
                        if (home.get().substringBefore('/') == pkg) home.set("$OWN/.DashboardActivity")
                        step(Step.OVERLAY)
                        overlay[pkg] = "deny"
                        true
                    },
                )
            },
            restore = { marker ->
                TameStatePolicy.restoreOwnership(
                    markerMode = marker.overlayMode,
                    enable = { disabled.remove(marker.pkg); true },
                    restoreOverlay = { mode -> overlay[marker.pkg] = mode; true },
                    removeMarker = { state.commitWithDurableVisibility { remove(TameStatePolicy.markerKey(marker.pkg)) } },
                )
            },
            clearAbsent = { error("the launcher is installed") },
        )
        val passes = CountDownLatch(1)
        // The package actions TameController performs, over the fake backend; everything above them is production.
        val actuators = object : TameActuators {
            override fun reconcileBlocklist(packages: Set<String>, stopping: () -> Boolean) =
                reconciler.reconcile(packages, stopping).also { if (onPassThread()) passes.countDown() }
            override fun ownedMarkerSnapshot(): TameOwnedMarkers {
                if (row.passDuringHandBack && handBackHeld.count > 0) {
                    handBackHeld.countDown()
                    check(releaseHandBack.await(10, TimeUnit.SECONDS))
                }
                return TameStatePolicy.parseOwnedMarkers(state.all)
            }
            override fun handBackPackageStates(packages: Set<String>) =
                packages.associateWith { HandBackHomePolicy.PackageState(present = true, disabledByUser = it in disabled) }
            override fun handBackHomeCandidates() = listOf(OWN, LAUNCHER).map {
                HandBackHomePolicy.HomeCandidate(it, if (it == OWN) "$OWN/.DashboardActivity" else LAUNCHER_HOME, it !in disabled)
            }
            override fun restoreEveryOwnedPackage() { reconcileBlocklist(emptySet()) }
            override fun adoptAndEnable(pkg: String): Boolean { disabled.remove(pkg); return true }
            override fun recordExternallyTamed(pkg: String) = HandBackHomePolicy.RecordOutcome.UNKNOWN
            override fun observeDefaultHomeComponent(): String = home.get()
        }
        val authority = TameReconcileAuthority(
            config = config,
            tame = actuators,
            stopping = { false },
        )
        val status = AtomicReference<HttpStatusCode>()
        // The owner's request, through the route and the production dependencies Panel Assistant reaches.
        val handBackThread = Thread {
            testApplication {
                application {
                    routing {
                        handBackHomeRoutes(handBackHomeDependencies(
                            config = config,
                            tameController = { actuators },
                            profileKnownPackages = { setOf(LAUNCHER) },
                            setHome = { component -> home.set(component); true },
                            ownPackage = { OWN },
                            authorize = { _, _, _, _ -> true },
                        ))
                    }
                }
                status.set(client.post("/api/v1/hand-back-home").status)
            }
        }
        try {
            when {
                row.holdPassAt != null -> {
                    authority.request()
                    check(passHeld.await(5, TimeUnit.SECONDS)) { "the pass never reached ${row.holdPassAt}" }
                    handBackThread.start()
                    // Release the pass only once the hand-back waits on the lock, or has already acted inside it.
                    if (!await { blockedOnTameLock() || status.get() != null }) return "the hand-back never reached the lock"
                    releasePass.countDown()
                }
                row.passDuringHandBack -> {
                    handBackThread.start()
                    check(handBackHeld.await(5, TimeUnit.SECONDS))
                    authority.request()
                    // Release the hand-back only once the pass waits on the lock, or has already read the selection.
                    if (!await { blockedOnTameLock() || passReads.get() > 0 }) return "the pass never reached the lock"
                    releaseHandBack.countDown()
                }
                else -> handBackThread.start()
            }
            handBackThread.join(10_000)
            if (row.holdPassAt != null || row.passDuringHandBack) check(passes.await(5, TimeUnit.SECONDS))
            check(authority.closeAndJoin(5_000))
        } finally {
            releasePass.countDown()
            releaseHandBack.countDown()
            authority.closeAndJoin(2_000)
            writer.shutdownNow()
        }
        if (status.get() != HttpStatusCode.OK) return "the route answered ${status.get()}"
        val wrong = buildList {
            if (LAUNCHER in disabled) add("the launcher is disabled")
            if (home.get() != LAUNCHER_HOME) add("HOME is ${home.get()}")
            if (overlay[LAUNCHER] != "foreground") add("its overlay is ${overlay[LAUNCHER]}")
            if (state.contains(markerKey)) add("an ownership marker remains")
            if (config.tameVendorPackages.isNotEmpty()) add("the saved selection is ${config.tameVendorPackages}")
        }
        return wrong.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** The authority's pass runs on its own dispatcher thread; the hand-back's restore runs on the caller's. */
    private fun onPassThread() = Thread.currentThread().name.startsWith("ha-paneld-tame")

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(2)
        }
        return condition()
    }

    /** Some thread is blocked entering [TAME_MUTATION_LOCK]; the holder is the side the row holds. */
    private fun blockedOnTameLock(): Boolean {
        val lock = System.identityHashCode(TAME_MUTATION_LOCK)
        return ManagementFactory.getThreadMXBean().dumpAllThreads(true, false).any {
            it.threadState == Thread.State.BLOCKED && it.lockInfo?.identityHashCode == lock
        }
    }

    private class MapPersistence(initial: Map<String, Any>) : StateNamespacePersistence {
        private val values = initial.toMutableMap()
        @Synchronized override fun initialize(): Map<String, Any> = values.toMap()
        @Synchronized override fun persist(mutation: StateMutation): Boolean {
            if (mutation.clear) values.clear()
            mutation.changes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
            return true
        }
        @Synchronized override fun replace(snapshot: Map<String, Any>): Boolean {
            values.clear(); values.putAll(snapshot); return true
        }
    }

    private companion object {
        const val OWN = "io.github.maxlyth.hapaneld"
        const val LAUNCHER = "com.smartos.xinch.launcher"
        const val LAUNCHER_HOME = "$LAUNCHER/.Launcher"
    }
}
