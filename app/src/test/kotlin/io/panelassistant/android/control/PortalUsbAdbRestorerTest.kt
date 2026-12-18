package io.panelassistant.android.control

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import io.panelassistant.android.ServiceSystemControls
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.LiveSettingApplyResult
import io.panelassistant.android.LiveSettingUnavailableException
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.Scope
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Tier
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level proof for Meta Portal USB ADB persistence (`Settings.Global.adb_enabled=1`):
 * explicit owner opt-in, boot/startup restoration, debounced `ContentObserver` restoration,
 * safety bounds (permission check, Keep ADB off / teardown / maintenance / failure cap),
 * atomic authority re-check and competing-policy rollback across in-flight reads/writes,
 * unreadable-startup refusal, and registration lifecycle.
 */
internal class PortalUsbAdbRestorerTest : PanelRuntimeRig() {

    private class FakeUsbAdbStore(
        var canWriteSecure: Boolean = true,
        var adbEnabled: Boolean? = false,
        var writeResult: Boolean = true,
        var onRead: () -> Unit = {},
        var onPermissionCheck: () -> Unit = {},
        var onWrite: (Boolean) -> Unit = {},
    ) : UsbAdbStore {
        var writes = 0
        val writeValues = mutableListOf<Boolean>()

        override fun canWriteSecureSettings(): Boolean {
            onPermissionCheck()
            return canWriteSecure
        }

        override fun readAdbEnabled(): Boolean? {
            onRead()
            return adbEnabled
        }

        override fun writeAdbEnabled(enabled: Boolean): Boolean {
            writes++
            writeValues += enabled
            onWrite(enabled)
            if (!canWriteSecure || !writeResult) return false
            adbEnabled = enabled
            return true
        }
    }

    @Test fun `setting spec defaults off, stays device-local, has no HA entity, and requires Portal plus grant`() {
        val spec = requireNotNull(SettingsRegistry.spec("usb_adb_persist"))
        assertEquals("System", spec.group)
        assertEquals("false", spec.default)
        assertEquals(Tier.ADVANCED, spec.tier)
        assertEquals(Scope.DEVICE, spec.scope)
        assertTrue(spec.liveApply)
        assertNull("local to the app; no Home Assistant entity", spec.ha)
        assertFalse(spec.availableWhen(Capabilities()))
        assertTrue(spec.availableWhen(Capabilities(canPersistUsbAdb = true)))
        assertEquals(
            emptyList<String>(),
            io.panelassistant.android.http.unavailableRestoreSettings(
                mapOf("usb_adb_persist" to "false"),
                Capabilities(canPersistUsbAdb = false),
            ),
        )
        assertEquals(
            listOf("usb_adb_persist"),
            io.panelassistant.android.http.unavailableRestoreSettings(
                mapOf("usb_adb_persist" to "true"),
                Capabilities(canPersistUsbAdb = false),
            ),
        )
    }

    @Test fun `opted out panel never writes adb_enabled on startup or observer callback`() {
        val store = FakeUsbAdbStore(adbEnabled = false)
        var scheduled: (() -> Unit)? = null
        val restorer = PortalUsbAdbRestorer(
            store = store,
            optInEnabled = { false },
            blocked = { false },
            schedule = { _, task -> scheduled = task; { scheduled = null } },
        )

        assertEquals(ControlApplyOutcome.APPLIED, restorer.reconcileNow())
        restorer.onChange()
        scheduled?.invoke()

        assertEquals(0, store.writes)
        assertEquals(false, store.adbEnabled)
    }

    @Test fun `opted in boot startup restores observed off and skips unreadable startup value`() {
        val unreadableStore = FakeUsbAdbStore(adbEnabled = null)
        val unreadableRestorer = PortalUsbAdbRestorer(
            store = unreadableStore,
            optInEnabled = { true },
            blocked = { false },
            schedule = { _, _ -> {} },
        )
        assertEquals(ControlApplyOutcome.FAILED, unreadableRestorer.reconcileNow())
        assertEquals("unreadable startup value must never trigger a write", 0, unreadableStore.writes)

        val store = FakeUsbAdbStore(adbEnabled = false)
        var restoredCallbacks = 0
        var turnInvocations = 0
        val restorer = PortalUsbAdbRestorer(
            store = store,
            optInEnabled = { true },
            blocked = { false },
            schedule = { _, _ -> {} },
            onRestored = { restoredCallbacks++ },
            inAdbTurn = { block -> turnInvocations++; block() },
        )

        assertEquals(ControlApplyOutcome.APPLIED, restorer.reconcileNow())
        assertEquals(true, store.adbEnabled)
        assertEquals(1, store.writes)
        assertEquals(1, restoredCallbacks)
        assertEquals(1, turnInvocations)

        // Already enabled: idempotent no-op.
        assertEquals(ControlApplyOutcome.APPLIED, restorer.reconcileNow())
        assertEquals(1, store.writes)
    }

    @Test fun `in-flight read or provider write crossing opt-out, competing policy, or close never leaves ADB enabled`() {
        // 1. Opt-out flips during startup readAdbEnabled()
        var optedIn = true
        val optOutStore = FakeUsbAdbStore(adbEnabled = false, onRead = { optedIn = false })
        val optOutRestorer = PortalUsbAdbRestorer(
            store = optOutStore,
            optInEnabled = { optedIn },
            blocked = { false },
            schedule = { _, _ -> {} },
        )
        assertEquals(ControlApplyOutcome.FAILED, optOutRestorer.reconcileNow())
        assertEquals(0, optOutStore.writes)

        // 2. Competing ADB policy activates during observer readAdbEnabled()
        var blocked = false
        var scheduled: (() -> Unit)? = null
        val policyStore = FakeUsbAdbStore(adbEnabled = false, onRead = { blocked = true })
        val policyRestorer = PortalUsbAdbRestorer(
            store = policyStore,
            optInEnabled = { true },
            blocked = { blocked },
            schedule = { _, task -> scheduled = task; { scheduled = null } },
        )
        policyRestorer.onChange()
        scheduled?.invoke()
        assertEquals(0, policyStore.writes)

        // 3. Competing ADB-off policy activates WHILE writeAdbEnabled(true) is in flight -> rolled back to false!
        var competingPolicy = false
        var restoredCallbacks = 0
        val midWriteStore = FakeUsbAdbStore(
            adbEnabled = false,
            onWrite = { enabled -> if (enabled) competingPolicy = true },
        )
        val midWriteRestorer = PortalUsbAdbRestorer(
            store = midWriteStore,
            optInEnabled = { true },
            blocked = { competingPolicy },
            competingPolicyBlocked = { competingPolicy },
            schedule = { _, _ -> {} },
            onRestored = { restoredCallbacks++ },
        )
        assertEquals(ControlApplyOutcome.FAILED, midWriteRestorer.reconcileNow())
        assertEquals(listOf(true, false), midWriteStore.writeValues)
        assertEquals(false, midWriteStore.adbEnabled)
        assertEquals(0, restoredCallbacks)

        // 4. Concurrent close() on another thread while readAdbEnabled() is blocked aborts before write.
        val enteredRead = java.util.concurrent.CountDownLatch(1)
        val allowReadReturn = java.util.concurrent.CountDownLatch(1)
        val closeStore = FakeUsbAdbStore(
            adbEnabled = false,
            onRead = {
                enteredRead.countDown()
                allowReadReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)
            },
        )
        val closeRestorer = PortalUsbAdbRestorer(
            store = closeStore,
            optInEnabled = { true },
            blocked = { false },
            schedule = { _, _ -> {} },
        )
        var reconcileOutcome: ControlApplyOutcome? = null
        val worker = Thread { reconcileOutcome = closeRestorer.reconcileNow() }
        worker.start()
        assertTrue(enteredRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val closer = Thread { closeRestorer.close() }
        closer.start()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (closer.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertEquals(Thread.State.BLOCKED, closer.state)
        allowReadReturn.countDown()
        worker.join(5_000)
        closer.join(5_000)
        assertEquals(ControlApplyOutcome.FAILED, reconcileOutcome)
        assertEquals(0, closeStore.writes)
    }

    @Test fun `observer debounces rapid vendor resets and restores only explicit off`() {
        val store = FakeUsbAdbStore(adbEnabled = true)
        val tasks = mutableListOf<() -> Unit>()
        var cancelled = 0
        var restoredCallbacks = 0
        val restorer = PortalUsbAdbRestorer(
            store = store,
            optInEnabled = { true },
            blocked = { false },
            schedule = { _, task ->
                tasks += task
                { cancelled++ }
            },
            onRestored = { restoredCallbacks++ },
        )

        // Rapid burst of vendor sync events collapses to the newest scheduled check.
        store.adbEnabled = false
        restorer.onChange()
        restorer.onChange()
        assertEquals(1, cancelled)
        assertEquals(2, tasks.size)

        // Stale first task is ignored; latest restores adb_enabled=1 once.
        tasks[0].invoke()
        assertEquals(0, store.writes)
        tasks[1].invoke()
        assertEquals(1, store.writes)
        assertEquals(true, store.adbEnabled)
        assertEquals(1, restoredCallbacks)

        // Unreadable / redacted setting (null) is never overwritten.
        store.adbEnabled = null
        restorer.onChange()
        tasks.last().invoke()
        assertEquals(1, store.writes)
    }

    @Test fun `safety bounds block writes without permission, under Keep ADB off, and after repeated failures`() {
        val store = FakeUsbAdbStore(canWriteSecure = false, adbEnabled = false)
        var blocked = false
        var pending: (() -> Unit)? = null
        val restorer = PortalUsbAdbRestorer(
            store = store,
            optInEnabled = { true },
            blocked = { blocked },
            schedule = { _, task -> pending = task; { pending = null } },
        )

        assertEquals(ControlApplyOutcome.UNAVAILABLE, restorer.reconcileNow())
        assertEquals(0, store.writes)

        store.canWriteSecure = true
        blocked = true
        assertEquals(ControlApplyOutcome.FAILED, restorer.reconcileNow())
        restorer.onChange()
        assertNull(pending)
        assertEquals(0, store.writes)

        // Failure budget prevents tight loops when SettingsProvider refuses writes.
        blocked = false
        store.writeResult = false
        repeat(PortalUsbAdbRestorer.MAX_CONSECUTIVE_FAILURES + 2) {
            restorer.onChange()
            pending?.invoke()
            pending = null
        }
        assertEquals(PortalUsbAdbRestorer.MAX_CONSECUTIVE_FAILURES, store.writes)
    }

    @Test fun `registration closes on teardown race and stops cleanly on opt-out`() {
        var stopping = false
        var closedCount = 0
        val registration = PortalUsbAdbRegistration { stopping }
        fun makeHandle() = PortalUsbAdbRestorer.Handle(
            PortalUsbAdbRestorer(FakeUsbAdbStore(), { true }, { false }, { _, _ -> {} }),
        ) { closedCount++ }

        assertTrue(registration.open { makeHandle() } != null)
        registration.stop()
        assertEquals(1, closedCount)

        // Teardown racing open immediately closes the new handle.
        assertNull(registration.open { stopping = true; makeHandle() })
        assertEquals(2, closedCount)

        // Closed registration refuses future opens.
        registration.close()
        stopping = false
        assertNull(registration.open { makeHandle() })
    }

    @Test fun `refused live USB reconciliation rolls back only a new opt in`() {
        val registration = PortalUsbAdbRegistration { false }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        lateinit var controls: ServiceSystemControls
        val runtime = rig(applyUsbAdbPersist = { controls.applyUsbAdbPersist(it) })
        val config = runtime.config
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
        }
        controls = ServiceSystemControls(
            service = context, scope = scope, teardownBoundary = ServiceTeardownBoundary(),
            config = { config }, profile = { fakeProfile(id = MetaPortalSupport.PROFILE_10_GEN2) },
            runtime = { error("no network") }, runtimeInstalled = { false },
            liveSettingAuthority = { error("unused") }, server = { error("unused") },
            mainHandler = { error("unused") }, brightness = { error("unused") },
            autoBright = { error("unused") }, sensors = { error("unused") },
            announceRestart = { _, _, _ -> }, vendorUp = {}, portalUsbAdbRegistration = registration,
        )
        fun request(on: Boolean) = runtime.commands.applySetting("usb_adb_persist", on.toString())
        val store = FakeUsbAdbStore(adbEnabled = null)
        var closed = 0
        fun observe() = requireNotNull(registration.open {
            val restorer = PortalUsbAdbRestorer(
                store, { config.usbAdbPersist }, { config.adbKeepOff },
                schedule = { _, check -> check(); {} },
            )
            PortalUsbAdbRestorer.Handle(restorer) { restorer.close(); closed++ }
        })
        try {
            runtime.start()
            observe()
            assertEquals(LiveSettingApplyResult.FAILED, request(true))
            assertFalse(config.usbAdbPersist)
            assertEquals(1, closed)

            val existing = observe()
            store.adbEnabled = true
            assertEquals(LiveSettingApplyResult.APPLIED, request(true))
            store.adbEnabled = null
            assertEquals(LiveSettingApplyResult.FAILED, request(true))
            assertTrue(config.usbAdbPersist)
            assertEquals(1, closed)
            assertEquals(0, store.writes)

            store.adbEnabled = false
            existing.restorer.onChange()
            assertEquals(listOf(true), store.writeValues)
            config.setAdbKeepOff(true)
            store.adbEnabled = false
            assertEquals(LiveSettingApplyResult.FAILED, request(true))
            assertEquals(listOf(true), store.writeValues)
            assertEquals(LiveSettingApplyResult.APPLIED, request(false))
            assertFalse(config.usbAdbPersist)
            assertEquals(2, closed)
        } finally {
            controls.closeUsbAdbPersistence()
            scope.cancel()
            runtime.close()
        }
    }

    @Test fun `dispatcher routes usb_adb_persist through live handler and propagates unavailability`() {
        val received = mutableListOf<Boolean>()
        var outcome = ControlApplyOutcome.APPLIED
        val rig = rig(
            applyUsbAdbPersist = { on ->
                received += on
                outcome
            },
        )
        try {
            rig.start()
            assertEquals(LiveSettingApplyResult.APPLIED, rig.commands.applySetting("usb_adb_persist", "true"))
            assertEquals(listOf(true), received)

            outcome = ControlApplyOutcome.UNAVAILABLE
            assertEquals(LiveSettingApplyResult.UNAVAILABLE, rig.commands.applySetting("usb_adb_persist", "true"))
            assertThrows(LiveSettingUnavailableException::class.java) {
                rig.commands.handleUsbAdbPersist(true)
            }
        } finally {
            rig.close()
        }
    }
}
