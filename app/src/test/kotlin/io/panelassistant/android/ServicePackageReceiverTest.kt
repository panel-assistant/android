package io.panelassistant.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import io.panelassistant.android.audio.MicrophoneMuteWatch
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareLedger
import io.panelassistant.android.platform.VendorSoftwareMonitor
import io.panelassistant.android.platform.VendorSoftwareStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServicePackageReceiverTest {
    private val context = RecordingContext()
    private var observations = 0

    private fun register(teardownBoundary: ServiceTeardownBoundary, onPackageChanged: (String?) -> Unit) {
        ServiceReceivers(
            context = context,
            teardownBoundary = teardownBoundary,
            microphoneMute = MicrophoneMuteWatch(context, offered = { false }, onChange = { _, _ -> }),
            vendorServiceStarter = { null },
            screen = { error("unexpected screen reconciliation") },
            core = { error("unexpected state publication") },
            webViewRebindRestart = { error("unexpected WebView restart") },
            onPackageChanged = onPackageChanged,
        ).startWebViewRebindWatch()
    }

    @Test fun observesAReplacementOnlyAfterTheReplacedBroadcast() {
        register(ServiceTeardownBoundary()) { observations++ }
        deliver(Intent.ACTION_PACKAGE_REMOVED, replacing = true)
        deliver(Intent.ACTION_PACKAGE_ADDED, replacing = true)
        assertEquals("the replacement is still in progress", 0, observations)

        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        assertEquals(1, observations)
    }

    @Test fun observesAStandaloneInstallAndRemoval() {
        register(ServiceTeardownBoundary()) { observations++ }
        deliver(Intent.ACTION_PACKAGE_ADDED)
        assertEquals(1, observations)

        deliver(Intent.ACTION_PACKAGE_REMOVED, replacing = false)
        assertEquals(2, observations)
    }

    @Test fun recoversTheVendorTransitionAfterASoleReplacementBroadcast() = observeVendor { rig ->
        rig.failReads = true
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        runCurrent()

        assertEquals(1, rig.reads)
        assertEquals(rig.before, rig.saved.baseline)
        assertTrue(rig.saved.transitions.isEmpty())
        rig.failReads = false
        advanceUntilIdle()

        val transition = rig.saved.transitions.single()
        assertEquals(rig.before, transition.from)
        assertEquals(rig.updated, transition.to)
        assertEquals(rig.updated, rig.saved.baseline)
        assertEquals(mapOf("home" to "ok"), transition.checks)
    }

    @Test fun burstDuringAnUnsuccessfulObservationSharesOneBoundedRetry() = observeVendor { rig ->
        rig.failReads = true
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        runCurrent()
        repeat(5) { deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true) }
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals("one failed read and one retry", 2, rig.reads)
        assertEquals(rig.before, rig.saved.baseline)

        rig.failReads = false
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        advanceUntilIdle()
        assertEquals(rig.updated, rig.saved.baseline)
    }

    @Test fun recoversAfterTheVendorStoreTemporarilyCannotBeRead() = observeVendor { rig ->
        rig.storeReadFailures = 1
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        runCurrent()

        assertEquals(1, rig.storeReads)
        assertEquals(rig.before, rig.saved.baseline)
        assertTrue(rig.saved.transitions.isEmpty())

        advanceUntilIdle()

        assertEquals(2, rig.storeReads)
        val transition = rig.saved.transitions.single()
        assertEquals(rig.before, transition.from)
        assertEquals(rig.updated, transition.to)
        assertEquals(rig.updated, rig.saved.baseline)
        assertEquals(mapOf("home" to "ok"), transition.checks)
    }

    @Test fun persistsPendingVendorChecksAfterASoleReplacementBroadcast() = observeVendor { rig ->
        rig.checksWriteFailures = 1
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        runCurrent()

        val pending = rig.saved.transitions.single()
        assertEquals(rig.updated, rig.saved.baseline)
        assertNull(pending.checks)
        assertEquals(1, rig.checksWrites)

        advanceUntilIdle()

        assertEquals(pending.copy(checks = mapOf("home" to "ok")), rig.saved.transitions.single())
        assertEquals(2, rig.checksWrites)
        assertEquals(1, rig.logs.count { it.startsWith("vendor software changed:") })
    }

    @Test fun aPersistentVendorChecksWriteFailureGetsOnlyOneRetry() = observeVendor { rig ->
        rig.checksWriteFailures = 3
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        advanceUntilIdle()

        assertEquals(2, rig.checksWrites)
        assertEquals(rig.updated, rig.saved.baseline)
        assertNull(rig.saved.transitions.single().checks)
        assertEquals(1, rig.logs.count { it.startsWith("vendor software changed:") })
    }

    @Test fun teardownPreventsTheDelayedRead() = observeVendor { rig ->
        rig.failReads = true
        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        runCurrent()
        rig.teardownBoundary.markStopping()
        rig.failReads = false
        advanceUntilIdle()

        assertEquals(1, rig.reads)
        assertEquals(rig.before, rig.saved.baseline)
    }

    private fun observeVendor(body: suspend TestScope.(VendorObservation) -> Unit) = runTest {
        val serviceScope = CoroutineScope(StandardTestDispatcher(testScheduler))
        try {
            val rig = VendorObservation()
            val vendor = ServiceVendorSoftware(context, serviceScope, rig.teardownBoundary) { rig.monitor }
            register(rig.teardownBoundary, vendor::observe)
            body(rig)
        } finally {
            serviceScope.cancel()
        }
    }

    private class VendorObservation {
        val teardownBoundary = ServiceTeardownBoundary()
        val before = VendorIdentity("firmware", VendorApp("vendor.launcher", VendorApp.ROLE_VENDOR_HOME, "1", 1, null))
        val updated = before.copy(app = checkNotNull(before.app).copy(versionName = "2", versionCode = 2))
        private var encoded = VendorSoftwareLedger.encode(
            (VendorSoftwareLedger.observe(null, before, 1) as VendorSoftwareLedger.Outcome.Recorded).state,
        )
        val saved get() = checkNotNull(VendorSoftwareLedger.decode(encoded))
        var failReads = false
        var storeReadFailures = 0
        var storeReads = 0
            private set
        var checksWriteFailures = 0
        var checksWrites = 0
            private set
        var reads = 0
            private set
        val logs = mutableListOf<String>()
        val monitor = VendorSoftwareMonitor(
            store = object : VendorSoftwareStore {
                override fun load(): String {
                    storeReads++
                    if (storeReadFailures > 0) {
                        storeReadFailures--
                        error("vendor store temporarily unavailable")
                    }
                    return encoded
                }
                override fun save(encoded: String): Boolean {
                    if (VendorSoftwareLedger.decode(encoded)?.transitions?.lastOrNull()?.checks != null) {
                        checksWrites++
                        if (checksWriteFailures > 0) {
                            checksWriteFailures--
                            return false
                        }
                    }
                    this@VendorObservation.encoded = encoded
                    return true
                }
            },
            read = {
                reads++
                check(!failReads) { "package roster unavailable" }
                updated
            },
            checks = { mapOf("home" to "ok") },
            log = { logs.add(it) },
        )
    }

    private fun deliver(action: String, replacing: Boolean? = null) {
        // The mockable android.jar does not store Intent fields.
        val intent = object : Intent() {
            override fun getAction(): String = action

            override fun getBooleanExtra(name: String, defaultValue: Boolean): Boolean =
                if (name == Intent.EXTRA_REPLACING) replacing ?: defaultValue else defaultValue
        }
        context.receiver.onReceive(context, intent)
    }

    private class RecordingContext : ContextWrapper(null) {
        lateinit var receiver: BroadcastReceiver

        override fun getPackageName() = "panel.assistant"

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            this.receiver = checkNotNull(receiver)
            return null
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
            registerReceiver(receiver, filter)
    }
}
