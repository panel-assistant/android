package io.panelassistant.android.http

import io.panelassistant.android.LiveSettingAuthority
import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.BootChimeHardware
import io.panelassistant.android.control.BootChimeState
import io.panelassistant.android.control.ControlApplyOutcome
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.TouchSoundHardware
import io.panelassistant.android.control.TouchSoundState
import io.panelassistant.android.panelassistant.BehaviourCentral
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettings
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.requestKioskSetting
import io.panelassistant.android.requestLiveSetting
import io.panelassistant.android.testsupport.PanelRuntimeRig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Dark mode, touch sound, the boot chime and Lock Android to dashboard, set for every panel, and each way an owner
 * overrides one on a panel, through the entry points production uses. What the hardware was asked to do is recorded.
 */
internal class BehaviourCentralWritersTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()
    private val authority = LiveSettingAuthority(SettingsRegistry.liveApplyKeys().toSet())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val done = CopyOnWriteArrayList<String>()

    /** What happens once, while the hardware is being driven. */
    @Volatile private var meanwhile: (() -> Unit)? = null
    @Volatile private var lockable = true
    @Volatile private var working = true
    @Volatile private var escapeOver = true

    private fun did(what: String) {
        done += what
        meanwhile?.also { meanwhile = null }?.invoke()
    }

    @After fun tearDown() {
        runBlocking { withTimeout(10_000) { scope.coroutineContext.job.cancelAndJoin() } }
        rigs.forEach { it.close() }
    }

    /** What the hardware answers for [what]: recorded and applied, or a failure while it is not [working]. */
    private fun drive(what: String): ControlApplyOutcome =
        if (working) ControlApplyOutcome.APPLIED.also { did(what) } else ControlApplyOutcome.FAILED

    private fun started(): Rig = rig(
        touchSoundHardware = object : TouchSoundHardware {
            override fun capture() = TouchSoundState(effectsSetting = 1)
            override fun enable() = drive("click on")
            override fun restore(state: TouchSoundState) = drive("click off")
            override fun disableConservatively() = drive("click off")
        },
        bootChimeHardware = object : BootChimeHardware {
            override fun capture() = BootChimeState(5, 5, 5, 5, 5)
            override fun silence() = drive("chime silenced")
            override fun restore(state: BootChimeState) = drive("chime restored")
        },
        kioskApply = { on -> did(if (on) "lock" else "unlock"); !on || lockable },
        kioskEscapeOver = { escapeOver },
        onExternalSettingApplied = authority::discard,
        configure = { config ->
            config.ensurePanelId { "behaviour_panel" }
            config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Behaviour panel")
        },
    ).also { it.start(); rigs += it }

    private fun apply(rig: Rig, key: String, value: String) =
        requestLiveSetting(authority, rig.config, { rig.commands }, key, value, unlockKiosk = { true }, refreshAutoSleep = {})

    private val rooted = Capabilities(appCanSu = true, networkAdb = true, canControlBootChime = true)

    private fun server(rig: Rig, capabilities: Capabilities = rooted): PaneldServer =
        routeServer(rig.config) { key, value -> apply(rig, key, value) }.also { server ->
            fixtureSetField(server, "rendererReconcile", Mutex())
            fixtureSetField(server, "rendererRetryLock", Any())
            fixtureSetField(server, "scope", scope)
            fixtureSetField(server, "door", { rig.commands })
            val observations = PaneldServer::class.java.getDeclaredField("managementObservations")
                .apply { isAccessible = true }.get(server) as ManagementObservations
            observations.snapCache.set(ManagementSnapshot(
                emptyMap(), emptyMap(), capabilities, emptyList(),
                PrivilegedRouteObservation(directSuReady = capabilities.networkAdb, helperRootReady = false),
                null, null, 1.0f, false,
            ))
            rig.config.observedCapabilities = { capabilities }
        }

    /** The defaults are the registry's, so the first record of a panel nobody changed marks nothing own. */
    private fun household(
        rig: Rig, revision: Long, dark: Boolean = true, click: Boolean = true, silent: Boolean = true, lock: Boolean = false,
    ) {
        val behaviour = JSONObject().put(BehaviourCentral.DARK_MODE, dark).put(BehaviourCentral.TOUCH_SOUND, click)
            .put(BehaviourCentral.BOOT_CHIME, silent).put(BehaviourCentral.KIOSK, lock)
        val args = JSONObject().put("id", "fleet").put("revision", revision)
            .put("settings", JSONObject().put("behaviour", behaviour))
        assertEquals("applied", PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(rig.config), false) { true }.outcome)
    }

    private fun own(rig: Rig) = BehaviourCentral.own(rig.config.prefs)
    private fun value(rig: Rig, key: String) = rig.config.getRaw(requireNotNull(SettingsRegistry.spec(key)))

    @Test fun aChangeForEveryPanelTakesEffectHereAndStaysAllPanels() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())

        household(rig, 2, dark = false, click = false, silent = false, lock = true)
        assertEquals(BehaviourCentral.KEYS, server.reconcileRendererFleet())
        assertEquals(listOf("click off", "lock"), done.toList())
        assertEquals(listOf("false", "false", "false", "true"), BehaviourCentral.KEYS.map { value(rig, it) })
        assertEquals(emptySet<String>(), own(rig))
        done.clear()
        assertEquals("a second pass does nothing", emptyList<String>(), server.reconcileRendererFleet())

        household(rig, 3)
        assertEquals(BehaviourCentral.KEYS, server.reconcileRendererFleet())
        assertEquals(listOf("click on", "chime silenced", "unlock"), done.toList())
        assertEquals(emptySet<String>(), own(rig))

        done.clear()
        household(rig, 4, silent = false)
        server.reconcileRendererFleet()
        assertEquals("the volume it had comes back", listOf("chime restored"), done.toList())
    }

    @Test fun aChangeOvertakenWhileItTakesEffectNeverBecomesThisPanelsOwn() = runBlocking {
        val changed = mapOf<String, (Rig, Long, Boolean) -> Unit>(
            BehaviourCentral.TOUCH_SOUND to { rig, revision, moved -> household(rig, revision, click = !moved) },
            BehaviourCentral.BOOT_CHIME to { rig, revision, moved -> household(rig, revision, silent = !moved) },
            BehaviourCentral.KIOSK to { rig, revision, moved -> household(rig, revision, lock = moved) },
        )
        for ((key, set) in changed) {
            val rig = started()
            val server = server(rig)
            // Silenced for real first, so there is a volume to give back.
            if (key == BehaviourCentral.BOOT_CHIME) submitNative(rig, key, "ON")
            set(rig, 1, false)
            val before = value(rig, key)
            set(rig, 2, true)
            meanwhile = { set(rig, 3, false) }
            server.reconcileRendererFleet()
            assertNull("$key: the newer value arrived in time", meanwhile)
            server.reconcileRendererFleet()
            assertEquals(key, before, value(rig, key))
            assertEquals(key, emptySet<String>(), own(rig))
        }
    }

    @Test fun aPanelUnlockedByAnyDoorStaysUnlockedUntilItsReset() = runBlocking {
        val doors = mapOf<String, (Rig) -> Unit>(
            "Home Assistant" to { assertEquals(PanelAssistantCommandResult.Applied, submitNative(it, "kiosk_lock", "OFF")) },
            "Configure page" to { assertEquals(LiveSettingRequestOutcome.APPLIED, apply(it, "kiosk_lock", "false")) },
            "seven taps" to { rig -> assertEquals(LiveSettingRequestOutcome.APPLIED, requestKioskSetting(rig.config, { rig.commands }, "false") { true }) },
        )
        for ((door, unlock) in doors) {
            val rig = started()
            val server = server(rig)
            household(rig, 1)
            household(rig, 2, lock = true)
            server.reconcileRendererFleet()
            assertEquals(door, true, rig.config.kioskLock)

            unlock(rig)
            assertEquals(door, setOf(BehaviourCentral.KIOSK), own(rig))
            done.clear()
            household(rig, 3, dark = false, lock = true)
            assertEquals(door, listOf(BehaviourCentral.DARK_MODE), server.reconcileRendererFleet())
            assertEquals(door, false, rig.config.kioskLock)
            assertEquals(door, emptyList<String>(), done.toList())

            assertNull(server.applyManagedSettings(mapOf(BehaviourCentral.CLEAR_OWN to BehaviourCentral.KIOSK)) { true })
            assertEquals(door, true, rig.config.kioskLock)
            assertEquals(door, listOf("lock"), done.toList())
            assertEquals(door, emptySet<String>(), own(rig))
        }
    }

    @Test fun aBootChimeTurnedBackOnFromHomeAssistantIsThisPanelsOwn() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1)
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "silence_boot_chime", "OFF"))
        assertEquals(setOf(BehaviourCentral.BOOT_CHIME), own(rig))
        household(rig, 2)
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("false", value(rig, BehaviourCentral.BOOT_CHIME))
    }

    @Test fun aLockThatDidNotEngageIsNotShownAsOn() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1)
        household(rig, 2, lock = true)
        lockable = false
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals(false, rig.config.kioskLock)
        lockable = true
        assertEquals("it is still due", listOf(BehaviourCentral.KIOSK), server.reconcileRendererFleet())
        assertEquals(true, rig.config.kioskLock)
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun anUnlockWhileTheLockIsStillWaitingKeepsThisPanelUnlocked() = runBlocking {
        val doors = mapOf<String, (Rig) -> Unit>(
            "Home Assistant" to { assertEquals(PanelAssistantCommandResult.Applied, submitNative(it, "kiosk_lock", "OFF")) },
            "Configure page" to { assertEquals(LiveSettingRequestOutcome.APPLIED, apply(it, "kiosk_lock", "false")) },
        )
        for ((door, unlock) in doors) {
            val rig = started()
            val server = server(rig)
            household(rig, 1)
            household(rig, 2, lock = true)
            lockable = false
            server.reconcileRendererFleet()
            assertEquals(door, emptySet<String>(), own(rig))

            unlock(rig)
            lockable = true
            assertEquals(door, emptyList<String>(), server.reconcileRendererFleet())
            assertEquals(door, false, rig.config.kioskLock)
            assertEquals(door, setOf(BehaviourCentral.KIOSK), own(rig))

            assertNull(server.applyManagedSettings(mapOf(BehaviourCentral.CLEAR_OWN to BehaviourCentral.KIOSK)) { true })
            assertEquals("$door: until its Reset", true, rig.config.kioskLock)
        }
    }

    @Test fun aLockWaitsForTheUnlockedWindowAfterAStart() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1)
        household(rig, 2, lock = true)
        escapeOver = false
        assertEquals(emptyList<String>(), server.reconcileRendererFleet())
        assertEquals("not even asked to lock", emptyList<String>(), done.toList())
        escapeOver = true
        assertEquals("it is still due", listOf(BehaviourCentral.KIOSK), server.reconcileRendererFleet())

        escapeOver = false
        household(rig, 3)
        assertEquals("an unlock never waits", listOf(BehaviourCentral.KIOSK), server.reconcileRendererFleet())
    }

    @Test fun aValueThatDidNotTakeEffectStaysDue() = runBlocking {
        val failing = mapOf<String, (Rig, Long, Boolean) -> Unit>(
            BehaviourCentral.TOUCH_SOUND to { rig, revision, on -> household(rig, revision, click = on) },
            BehaviourCentral.BOOT_CHIME to { rig, revision, on -> household(rig, revision, silent = on) },
        )
        for ((key, set) in failing) {
            val rig = started()
            val server = server(rig)
            if (key == BehaviourCentral.BOOT_CHIME) submitNative(rig, key, "ON")
            set(rig, 1, true)
            for ((step, on) in listOf(false, true).withIndex()) {
                set(rig, 2L + step, on)
                working = false
                assertEquals("$key $on", emptyList<String>(), server.reconcileRendererFleet())
                assertEquals("$key $on shows what it does", (!on).toString(), value(rig, key))
                working = true
                assertEquals("$key $on is still due", listOf(key), server.reconcileRendererFleet())
                assertEquals("$key $on", on.toString(), value(rig, key))
                assertEquals("$key $on", emptySet<String>(), own(rig))
            }
        }
    }

    @Test fun anOlderChoiceStillWaitingForItsReplayIsDroppedByAReset() = runBlocking {
        val rig = started()
        val server = server(rig)
        household(rig, 1)
        working = false
        assertEquals(LiveSettingRequestOutcome.FAILED_PENDING, apply(rig, BehaviourCentral.TOUCH_SOUND, "false"))
        assertEquals(setOf(BehaviourCentral.TOUCH_SOUND), authority.pendingSnapshot().keys)
        assertEquals(setOf(BehaviourCentral.TOUCH_SOUND), own(rig))

        assertNull(server.applyManagedSettings(mapOf(BehaviourCentral.CLEAR_OWN to BehaviourCentral.TOUCH_SOUND)) { true })
        assertEquals(emptyMap<String, String>(), authority.pendingSnapshot())
        working = true
        assertEquals(listOf(BehaviourCentral.TOUCH_SOUND), server.reconcileRendererFleet())
        assertEquals(emptySet<String>(), own(rig))
    }

    @Test fun aPanelWithoutRootIsNeverAskedToLockAndCanAlwaysBeUnlocked() = runBlocking {
        val rig = started()
        household(rig, 1)
        household(rig, 2, lock = true)
        server(rig).reconcileRendererFleet()
        done.clear()
        val noRootNow = server(rig, Capabilities(appCanSu = true))
        assertEquals(emptyList<String>(), noRootNow.reconcileRendererFleet())
        household(rig, 3)
        assertEquals(listOf(BehaviourCentral.KIOSK), noRootNow.reconcileRendererFleet())
        assertEquals(listOf("unlock"), done.toList())
        household(rig, 4, lock = true)
        assertEquals(emptyList<String>(), noRootNow.reconcileRendererFleet())
        assertEquals(listOf("unlock"), done.toList())
    }
}
