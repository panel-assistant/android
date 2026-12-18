package io.panelassistant.android.control

import android.content.SharedPreferences
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.persistence.DurableVisibilityPreferences
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level proof through [BrightnessController] and [ScreenController] for Meta Portal's
 * two-stage display sleep timeout custody (`Settings.Secure.sleep_timeout_charging`, effective
 * `sleep_timeout`, Portal Go `terry` discharging keys, durable-visibility baseline commits,
 * fault-injected release retries, rejected already-matching ambient writes, held-sleep wake settle,
 * and one-time recovery from Portal OS's vendor `HomeDreamService` 5m/15m timeout reset).
 */
internal class PortalSleepTimeoutCustodyTest : PanelRuntimeRig() {

    private class FakePortalSleepStore(
        override val isBatteryPortal: Boolean = false,
        var canWriteSecure: Boolean = true,
        var screensaver: String? = "",
        val secure: MutableMap<String, Int> = linkedMapOf(
            PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING to 1_200_000,
            PortalSleepTimeoutCustody.SLEEP_TIMEOUT to 1_200_000,
        ),
        val writeLog: MutableList<String> = mutableListOf(),
        var rejectReadKeys: Set<String> = emptySet(),
        var rejectWriteKeys: Set<String> = emptySet(),
    ) : PortalSleepTimeoutStore {
        override fun canWriteSecureSettings(): Boolean = canWriteSecure

        override fun readSecureInt(key: String): Int? =
            if (key in rejectReadKeys) null else secure[key]

        override fun writeSecureInt(key: String, value: Int): Boolean {
            if (!canWriteSecure || key in rejectWriteKeys) return false
            writeLog += "secure:$key=$value"
            secure[key] = value
            return true
        }

        override fun readScreensaverComponents(): String? = screensaver
    }

    /**
     * Implements [DurableVisibilityPreferences] with the same contract as `SqliteStatePreferences`:
     * `commitWithDurableVisibility` leaves in-memory state untouched when disk persistence fails,
     * while plain `edit().commit()` publishes eagerly.
     */
    private class DurableTrackingPreferences(
        private val delegate: MemoryPreferences = MemoryPreferences(),
    ) : SharedPreferences by delegate, DurableVisibilityPreferences {
        var holdAmbientApply = false
        var failAmbientWrite = false
        var failNextPortalBaselineCommit = false
        var failNextPortalStateCommit = false
        val durableEvents = mutableListOf<String>()
        val eagerEvents = mutableListOf<String>()

        override fun edit(): SharedPreferences.Editor {
            val inner = delegate.edit()
            val touched = mutableListOf<String>()
            return object : SharedPreferences.Editor by inner {
                override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                    if (key.startsWith("saved_portal_") || key.startsWith("portal_")) touched += "$key=$value"
                    if (!holdAmbientApply || key != "saved_screen_off_timeout") inner.putInt(key, value)
                    return this
                }

                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                    if (key.startsWith("portal_")) touched += "$key=$value"
                    inner.putBoolean(key, value)
                    return this
                }

                override fun putString(key: String, value: String?): SharedPreferences.Editor {
                    if (key.startsWith("portal_")) touched += "$key=$value"
                    inner.putString(key, value)
                    return this
                }

                override fun commit(): Boolean {
                    if (touched.isNotEmpty()) eagerEvents += "commit:${touched.joinToString(",")}"
                    return inner.commit()
                }

                override fun apply() {
                    if (touched.isNotEmpty()) eagerEvents += "apply:${touched.joinToString(",")}"
                    inner.apply()
                }
            }
        }

        override fun commitWithDurableVisibility(mutation: SharedPreferences.Editor.() -> Unit): Boolean {
            val staged = linkedMapOf<String, Any?>()
            val staging = object : SharedPreferences.Editor {
                override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { staged[key] = value }
                override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { staged[key] = values }
                override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { staged[key] = value }
                override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { staged[key] = value }
                override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { staged[key] = value }
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { staged[key] = value }
                override fun remove(key: String): SharedPreferences.Editor = apply { staged[key] = null }
                override fun clear(): SharedPreferences.Editor = this
                override fun commit(): Boolean = true
                override fun apply() = Unit
            }
            staging.mutation()
            if (failAmbientWrite && "saved_screen_off_timeout" in staged) return false
            val isBaselineWrite = staged.keys.any { it.startsWith("saved_portal_") }
            val isStateWrite = staged.keys.any { it == "portal_sleep_timeout_mode" }
            if (isBaselineWrite && failNextPortalBaselineCommit) {
                failNextPortalBaselineCommit = false
                // Durable visibility contract: failed commit publishes NOTHING to memory.
                return false
            }
            if (isStateWrite && failNextPortalStateCommit) {
                failNextPortalStateCommit = false
                return false
            }
            val editor = delegate.edit()
            staged.forEach { (k, v) ->
                when (v) {
                    null -> editor.remove(k)
                    is String -> editor.putString(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is Boolean -> editor.putBoolean(k, v)
                }
            }
            val ok = editor.commit()
            if (isBaselineWrite || isStateWrite) {
                durableEvents += staged.entries.joinToString(",") { "${it.key}=${it.value}" }
            }
            return ok
        }
    }

    private inner class Rig(
        isBatteryPortal: Boolean = false,
        canWriteSecure: Boolean = true,
        screensaver: String? = "",
        initialSystemTimeoutMs: Int = 300_000,
        portalEnabled: Boolean = true,
        var acceptSystemTimeoutWrite: Boolean = true,
        var throwOnSystemTimeoutWrite: Boolean = false,
        val afterAmbientWrite: () -> Unit = {},
        val prefs: DurableTrackingPreferences = DurableTrackingPreferences(),
    ) {
        val context = FakeContext(scratchDirectory("portal-sleep-timeout").toFile(), prefs)
        val config = newConfig(prefs, context.contentResolver)
        val writeLog = mutableListOf<String>()
        var systemTimeoutMs = initialSystemTimeoutMs
        val store = FakePortalSleepStore(
            isBatteryPortal = isBatteryPortal,
            canWriteSecure = canWriteSecure,
            screensaver = screensaver,
            secure = linkedMapOf<String, Int>(
                PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING to 1_200_000,
                PortalSleepTimeoutCustody.SLEEP_TIMEOUT to 1_200_000,
            ).apply {
                if (isBatteryPortal) {
                    put(PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING, 120_000)
                    put(PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED, 1)
                }
            },
            writeLog = writeLog,
        )
        val custody = if (portalEnabled) PortalSleepTimeoutCustody(store) else null
        val savedState = if (portalEnabled) ConfigPortalSleepTimeoutSavedState(config) else null
        val brightness = BrightnessController(
            context = context,
            daemon = FakeDaemon(),
            screenTimeout = ScreenTimeoutController(
                read = { systemTimeoutMs },
                write = { ms ->
                    if (throwOnSystemTimeoutWrite) throw SecurityException("WRITE_SETTINGS denied")
                    if (!acceptSystemTimeoutWrite) return@ScreenTimeoutController false
                    writeLog += "system:screen_off_timeout=$ms"
                    systemTimeoutMs = ms
                    // Simulate Portal OS's AlohaSystemTimeoutManager mirroring charging/discharging on change.
                    store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] =
                        store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] ?: 1_200_000
                    afterAmbientWrite()
                    true
                },
            ),
            portalSleepTimeout = custody,
            portalSavedState = savedState,
        )
    }

    private fun Rig.command(on: Boolean) {
        val runtime = rig(sharedConfig = config, brightnessController = brightness)
        try {
            runtime.commands.handlePreventIdleDim(on)
        } finally {
            runtime.close()
        }
    }

    @Test fun `failed ambient commit refuses ON without changing either timeout`() {
        val first = Rig()
        first.prefs.failAmbientWrite = true
        val attempt = runCatching { first.command(true) }
        assertTrue(attempt.exceptionOrNull() is IllegalStateException)
        assertTrue(first.writeLog.isEmpty())
        assertEquals(-1, first.config.savedScreenOffTimeout)
        assertNull(first.config.savedPortalSleepTimeoutEffective)
    }

    private fun restartAfterInterruptedOn(): Rig {
        val stopped = RuntimeException()
        val first = Rig(afterAmbientWrite = { throw stopped })
        first.prefs.holdAmbientApply = true
        assertEquals(stopped, runCatching { first.command(true) }.exceptionOrNull())
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, first.systemTimeoutMs)
        val replacement = Rig(initialSystemTimeoutMs = first.systemTimeoutMs, prefs = first.prefs)
        replacement.store.secure.putAll(first.store.secure)
        return replacement
    }

    @Test fun `refused startup retry after interrupted ON still restores ambient on direct OFF`() {
        val replacement = restartAfterInterruptedOn()
        replacement.acceptSystemTimeoutWrite = false
        val retry = replacement.brightness.applyPreventIdleDimAtStart(replacement.config)
        assertEquals(false, retry?.writeAccepted)
        replacement.acceptSystemTimeoutWrite = true
        replacement.command(false)
        assertEquals(300_000, replacement.systemTimeoutMs)
    }

    @Test fun `startup with OFF already committed releases interrupted ON only once`() {
        val replacement = restartAfterInterruptedOn()
        replacement.config.setPreventIdleDim(false)
        replacement.brightness.applyPreventIdleDimAtStart(replacement.config)
        assertEquals(300_000, replacement.systemTimeoutMs)
        replacement.systemTimeoutMs = NEVER_SCREEN_TIMEOUT_MS
        replacement.command(false)
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, replacement.systemTimeoutMs)
    }

    @Test fun `process loss at the ambient write preserves the original through restart and repeated ON`() {
        val replacement = restartAfterInterruptedOn()
        replacement.brightness.applyPreventIdleDimAtStart(replacement.config)
        replacement.command(true)
        replacement.command(false)
        assertEquals(300_000, replacement.systemTimeoutMs)
    }

    @Test fun `ac portal uses durableCommit before writing standby keys and restores both on off`() {
        val rig = Rig(isBatteryPortal = false)

        val onResult = rig.brightness.applyPreventIdleDim(true, rig.config)

        assertTrue(onResult.effective)
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, rig.systemTimeoutMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertTrue(rig.config.portalSleepTimeoutApplied)
        assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutCharging)
        assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutEffective)
        assertTrue("Portal custody must use durableCommit, never eager edit()", rig.prefs.durableEvents.isNotEmpty())
        assertEquals("Portal custody must never touch eager edit()", emptyList<String>(), rig.prefs.eagerEvents)

        val offResult = rig.brightness.applyPreventIdleDim(false, rig.config)

        assertTrue(offResult.effective)
        assertEquals(300_000, rig.systemTimeoutMs)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertFalse(rig.config.portalSleepTimeoutApplied)
        assertNull(rig.config.savedPortalSleepTimeoutCharging)
        assertNull(rig.config.savedPortalSleepTimeoutEffective)
    }

    @Test fun `failed durable baseline commit publishes nothing in memory so retry persists before overriding`() {
        val rig = Rig(isBatteryPortal = true)
        rig.prefs.failNextPortalBaselineCommit = true

        val failed = rig.brightness.applyPreventIdleDim(true, rig.config)

        assertFalse("failed standby custody must not report overall effective", failed.effective)
        assertNull("failed durable commit must not leak into memory", rig.config.savedPortalSleepTimeoutCharging)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(120_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING])
        assertEquals(1, rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED])
        assertFalse(rig.config.portalSleepTimeoutApplied)

        // Retry after persistence recovers: persists baselines durably and then overrides.
        val retried = rig.brightness.applyPreventIdleDim(true, rig.config)
        assertTrue(retried.effective)
        assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutCharging)
        assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutEffective)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertTrue(rig.config.portalSleepTimeoutApplied)
    }

    @Test fun `fault probes - unreadable baseline, rejected effective restore, and rejected baseline clear fail closed`() {
        // 1. Unreadable original charging timeout refuses override on ON with zero Secure writes.
        val unreadableRig = Rig(isBatteryPortal = false)
        unreadableRig.store.rejectReadKeys = setOf(PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING)
        val unreadableOn = unreadableRig.brightness.applyPreventIdleDim(true, unreadableRig.config)
        assertFalse(unreadableOn.effective)
        assertEquals(1_200_000, unreadableRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_200_000, unreadableRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertFalse(unreadableRig.config.portalSleepTimeoutApplied)

        // 2. Rejected effective sleep_timeout restore on OFF fails and preserves effective baseline + custody marker.
        val effectiveRig = Rig(isBatteryPortal = false)
        assertTrue(effectiveRig.brightness.applyPreventIdleDim(true, effectiveRig.config).effective)
        effectiveRig.store.rejectWriteKeys = setOf(PortalSleepTimeoutCustody.SLEEP_TIMEOUT)
        val failedOff = effectiveRig.brightness.applyPreventIdleDim(false, effectiveRig.config)
        assertFalse("OFF must fail while effective sleep_timeout remains -1", failedOff.effective)
        assertEquals(1_200_000, effectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, effectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(1_200_000, effectiveRig.config.savedPortalSleepTimeoutEffective)
        assertTrue("custody marker stays active for startup retry", effectiveRig.config.portalSleepTimeoutApplied)

        // Startup retry after OFF was persisted recovers effective sleep_timeout and clears custody.
        effectiveRig.config.setPreventIdleDim(false)
        effectiveRig.store.rejectWriteKeys = emptySet()
        effectiveRig.brightness.applyPreventIdleDimAtStart(effectiveRig.config)
        assertEquals(1_200_000, effectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertNull(effectiveRig.config.savedPortalSleepTimeoutEffective)
        assertFalse(effectiveRig.config.portalSleepTimeoutApplied)

        // 3. Rejected baseline clear on OFF fails and preserves custody marker until retry succeeds.
        val clearRig = Rig(isBatteryPortal = false)
        assertTrue(clearRig.brightness.applyPreventIdleDim(true, clearRig.config).effective)
        clearRig.prefs.failNextPortalBaselineCommit = true
        val clearFailOff = clearRig.brightness.applyPreventIdleDim(false, clearRig.config)
        assertFalse("OFF must fail when baseline clear commit fails", clearFailOff.effective)
        assertEquals(1_200_000, clearRig.config.savedPortalSleepTimeoutCharging)
        assertTrue(clearRig.config.portalSleepTimeoutApplied)

        clearRig.config.setPreventIdleDim(false)
        clearRig.brightness.applyPreventIdleDimAtStart(clearRig.config)
        assertNull(clearRig.config.savedPortalSleepTimeoutCharging)
        assertNull(clearRig.config.savedPortalSleepTimeoutEffective)
        assertFalse(clearRig.config.portalSleepTimeoutApplied)

        // 4. Partial OFF where effective (distinct from charging) restores while charging write is rejected
        // keeps the complete baseline intact so startup retry restores charging=1200000 AND keeps effective=1800000.
        val partialRig = Rig(isBatteryPortal = false)
        partialRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 1_200_000
        partialRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
        assertTrue(partialRig.brightness.applyPreventIdleDim(true, partialRig.config).effective)
        assertEquals(1_200_000, partialRig.config.savedPortalSleepTimeoutCharging)
        assertEquals(1_800_000, partialRig.config.savedPortalSleepTimeoutEffective)

        partialRig.store.rejectWriteKeys = setOf(PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING)
        val partialOff = partialRig.brightness.applyPreventIdleDim(false, partialRig.config)
        assertFalse(partialOff.effective)
        assertEquals(1_800_000, partialRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(
            "distinct effective baseline must stay intact while charging restore is still pending",
            1_800_000,
            partialRig.config.savedPortalSleepTimeoutEffective,
        )
        assertEquals(1_200_000, partialRig.config.savedPortalSleepTimeoutCharging)
        assertTrue(partialRig.config.portalSleepTimeoutApplied)

        partialRig.config.setPreventIdleDim(false)
        partialRig.store.rejectWriteKeys = emptySet()
        partialRig.brightness.applyPreventIdleDimAtStart(partialRig.config)
        assertEquals(1_200_000, partialRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_800_000, partialRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertNull(partialRig.config.savedPortalSleepTimeoutCharging)
        assertNull(partialRig.config.savedPortalSleepTimeoutEffective)
        assertFalse(partialRig.config.portalSleepTimeoutApplied)

        // 5. Owner's original effective sleep_timeout was already never-sleep (-1) while charging was
        // 1_200_000: OFF and startup retry after rejected charging restore must preserve effective=-1,
        // never overwriting it with charging=1_200_000.
        val neverEffectiveRig = Rig(isBatteryPortal = false)
        neverEffectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 1_200_000
        neverEffectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = -1
        assertTrue(neverEffectiveRig.brightness.applyPreventIdleDim(true, neverEffectiveRig.config).effective)
        assertEquals(1_200_000, neverEffectiveRig.config.savedPortalSleepTimeoutCharging)
        assertEquals(-1, neverEffectiveRig.config.savedPortalSleepTimeoutEffective)

        neverEffectiveRig.store.rejectWriteKeys = setOf(PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING)
        assertFalse(neverEffectiveRig.brightness.applyPreventIdleDim(false, neverEffectiveRig.config).effective)
        assertEquals(-1, neverEffectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(-1, neverEffectiveRig.config.savedPortalSleepTimeoutEffective)
        assertTrue(neverEffectiveRig.config.portalSleepTimeoutApplied)

        neverEffectiveRig.config.setPreventIdleDim(false)
        neverEffectiveRig.store.rejectWriteKeys = emptySet()
        neverEffectiveRig.brightness.applyPreventIdleDimAtStart(neverEffectiveRig.config)
        assertEquals(1_200_000, neverEffectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, neverEffectiveRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertNull(neverEffectiveRig.config.savedPortalSleepTimeoutCharging)
        assertNull(neverEffectiveRig.config.savedPortalSleepTimeoutEffective)
        assertFalse(neverEffectiveRig.config.portalSleepTimeoutApplied)
    }

    @Test fun `release clears captured originals so a later ON-OFF cycle restores newer owner edits`() {
        val rig = Rig(isBatteryPortal = true)

        assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertNull(rig.config.savedPortalSleepTimeoutCharging)
        assertNull(rig.config.savedPortalSleepTimeoutDischarging)
        assertNull(rig.config.savedPortalBatteryOptimization)
        assertNull(rig.config.savedPortalSleepTimeoutEffective)

        // Owner changes Portal standby settings after the first release.
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 450_000
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 360_000
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING] = 240_000
        rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED] = 0

        // Second ON captures newer owner values; second OFF restores them instead of the stale first capture.
        assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
        assertEquals(450_000, rig.config.savedPortalSleepTimeoutCharging)
        assertEquals(360_000, rig.config.savedPortalSleepTimeoutEffective)
        assertEquals(240_000, rig.config.savedPortalSleepTimeoutDischarging)
        assertEquals(0, rig.config.savedPortalBatteryOptimization)

        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertEquals(450_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(360_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(240_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING])
        assertEquals(0, rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED])
    }

    @Test fun `rejected ambient timeout write never mutates Portal Secure keys even when value already matches`() {
        val rig = Rig(
            isBatteryPortal = true,
            initialSystemTimeoutMs = NEVER_SCREEN_TIMEOUT_MS,
            acceptSystemTimeoutWrite = false,
        )

        // Ambient already equals NEVER_SCREEN_TIMEOUT_MS, but write is rejected -> zero Secure writes!
        val dimResult = rig.brightness.applyPreventIdleDim(true, rig.config)
        assertFalse(dimResult.writeAccepted)
        assertEquals(emptyList<String>(), rig.writeLog)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(120_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING])
        assertEquals(1, rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED])

        assertFalse(rig.brightness.setScreenOffTimeout(900_000, held = null))
        assertEquals(emptyList<String>(), rig.writeLog)

        rig.throwOnSystemTimeoutWrite = true
        assertFalse(rig.brightness.setScreenOffTimeout(900_000, held = null))
        assertEquals(emptyList<String>(), rig.writeLog)

        // Already-matching ambient OFF with write refused while standby custody is held must report
        // failure (effective=false) and keep the standby baseline pending instead of reporting success.
        val heldOffRig = Rig(isBatteryPortal = false, initialSystemTimeoutMs = 60_000)
        assertTrue(heldOffRig.brightness.applyPreventIdleDim(true, heldOffRig.config).effective)
        assertEquals(1_200_000, heldOffRig.config.savedPortalSleepTimeoutCharging)
        assertTrue(heldOffRig.config.portalSleepTimeoutApplied)
        // Ambient is already back at 60_000, but Settings.System refuses the write while standby is still -1.
        heldOffRig.systemTimeoutMs = 60_000
        heldOffRig.acceptSystemTimeoutWrite = false
        heldOffRig.writeLog.clear()

        val rejectedOff = heldOffRig.brightness.applyPreventIdleDim(false, heldOffRig.config)
        assertFalse("rejected already-matching OFF must not report success while standby is still held", rejectedOff.effective)
        assertFalse(rejectedOff.standbyOk)
        assertEquals(emptyList<String>(), heldOffRig.writeLog)
        assertEquals(-1, heldOffRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(1_200_000, heldOffRig.config.savedPortalSleepTimeoutCharging)
        assertTrue(heldOffRig.config.portalSleepTimeoutApplied)
    }

    @Test fun `interrupted OFF after persisting prevent_idle_dim=false finishes release on restart`() {
        val rig = Rig(isBatteryPortal = true, initialSystemTimeoutMs = 60_000)
        assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
        assertTrue(rig.config.preventIdleDimApplied)
        assertTrue(rig.config.portalSleepTimeoutApplied)

        // PanelCommandDispatcher persisted OFF before process death interrupted actuation.
        rig.config.setPreventIdleDim(false)
        val startupResult = rig.brightness.applyPreventIdleDimAtStart(rig.config)

        assertTrue(requireNotNull(startupResult).effective)
        assertEquals(60_000, rig.systemTimeoutMs)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(120_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING])
        assertEquals(1, rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED])
        assertFalse(rig.config.preventIdleDimApplied)
        assertFalse(rig.config.portalSleepTimeoutApplied)
    }

    @Test fun `held screen-timeout sleep updates and wake restoration leave finite Portal standby disabled`() {
        val rig = Rig(isBatteryPortal = true)
        val displaced = ConfigDisplacedScreenTimeout(rig.config)
        displaced.displacedMs = 600_000

        // Explicit screen_off_timeout change during held sleep disables Portal standby too.
        assertTrue(rig.brightness.setScreenOffTimeout(900_000, displaced))
        assertEquals(900_000, displaced.displacedMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_DISCHARGING])
        assertEquals(0, rig.store.secure[PortalSleepTimeoutCustody.PORTAL_BATTERY_OPTIMIZATION_ENABLED])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])

        // Simulate wake restoring the displaced ambient timeout via ScreenController; even if Portal OS
        // had finite sleep_timeout before wake, the wake hook re-settles standby to -1.
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 900_000
        var restoredAmbient = -1
        val power = object : ScreenPower {
            override fun isInteractive(): Boolean = true
            override fun pulseWake() = Unit
            override fun isDeviceSecure(): Boolean = false
            override fun isDeviceAdminActive(): Boolean = false
            override fun lockNow(): Boolean = false
            override fun screenOffTimeoutMs(): Int = rig.systemTimeoutMs
            override fun setScreenOffTimeoutMs(ms: Int): Boolean {
                restoredAmbient = ms
                rig.systemTimeoutMs = ms
                return true
            }
            override fun stayOnWhilePluggedInMask(): Int = 0
            override fun setStayOnWhilePluggedInMask(mask: Int): Boolean = true
        }
        ScreenController(
            backlight = rig.brightness,
            power = power,
            route = ScreenOff.SCREEN_TIMEOUT,
            displacedTimeout = displaced,
            onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
        )

        assertEquals(900_000, restoredAmbient)
        assertEquals(-1, displaced.displacedMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])

        // Prevent idle dim ON during a held sleep also disables Portal standby immediately.
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 600_000
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 600_000
        displaced.displacedMs = 300_000
        assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, displaced.displacedMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
    }

    @Test fun `OFF after failed first capture leaves unowned ambient and standby untouched`() {
        val rig = Rig()
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
        rig.prefs.failNextPortalBaselineCommit = true
        assertFalse(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
        rig.config.setPreventIdleDim(false)
        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertTrue(rig.writeLog.isEmpty())
        assertEquals(300_000, rig.systemTimeoutMs)
        assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
    }

    @Test fun `rejected unchanged ambient write cannot replay a stale snapshot on restart`() {
        for (explicit in listOf(false, true)) {
            val rig = Rig(acceptSystemTimeoutWrite = false)
            rig.config.setPreventIdleDim(false)
            if (explicit) assertFalse(rig.brightness.setScreenOffTimeout(600_000, null))
            else assertFalse(rig.brightness.applyPreventIdleDim(true, rig.config).writeAccepted)
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 900_000
            rig.acceptSystemTimeoutWrite = true
            rig.brightness.applyPreventIdleDimAtStart(rig.config)
            assertEquals(900_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
            assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        }
    }

    private class PortalPower(private val rig: Rig, val partialWrite: Boolean = false) : ScreenPower {
        var interactive = true
        override fun isInteractive(): Boolean = interactive
        override fun pulseWake() { interactive = true }
        override fun isDeviceSecure(): Boolean = false
        override fun isDeviceAdminActive(): Boolean = false
        override fun lockNow(): Boolean = false
        override fun canWriteSystemSettings(): Boolean = true
        override fun canWriteSecureSettings(): Boolean = rig.store.canWriteSecure
        override fun screenOffTimeoutMs(): Int = rig.systemTimeoutMs
        override fun setScreenOffTimeoutMs(ms: Int): Boolean {
            if (!rig.acceptSystemTimeoutWrite) {
                if (partialWrite && ms <= 10_000) rig.systemTimeoutMs = ms
                return false
            }
            rig.systemTimeoutMs = ms
            // Simulate Portal OS recomputing sleep_timeout from sleep_timeout_charging on ambient change.
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] =
                rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] ?: 1_200_000
            if (ms <= 10_000) interactive = false
            return true
        }
        override fun stayOnWhilePluggedInMask(): Int = 0
        override fun setStayOnWhilePluggedInMask(mask: Int): Boolean = true
    }

    @Test fun `refused sleep leaves no stale timeouts to replay over later owner edits`() =
        restartAfterRefusal(partialWrite = false)

    @Test fun `a short timeout applied despite refusal still needs restoring`() =
        restartAfterRefusal(partialWrite = true)

    private fun restartAfterRefusal(partialWrite: Boolean) {
        val rig = Rig(acceptSystemTimeoutWrite = false)
        rig.config.setPreventIdleDim(false)
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
        fun screen() = ScreenController(
            backlight = rig.brightness,
            power = PortalPower(rig, partialWrite),
            route = ScreenOff.SCREEN_TIMEOUT,
            nap = {},
            displacedTimeout = ConfigDisplacedScreenTimeout(rig.config),
            beforeTimeoutDisplaced = rig.brightness::preparePortalStandbyForSleep,
            onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
        )
        screen().sleep()
        rig.acceptSystemTimeoutWrite = true
        if (partialWrite) {
            assertTrue(rig.systemTimeoutMs <= 10_000)
            screen()
            assertEquals(300_000, rig.systemTimeoutMs)
            assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
            return
        }
        rig.systemTimeoutMs = 420_000
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 900_000
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 2_400_000
        screen()
        rig.brightness.applyPreventIdleDimAtStart(rig.config)
        assertEquals(420_000, rig.systemTimeoutMs)
        assertEquals(900_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(2_400_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
    }

    @Test fun `ordinary screen sleep and wake preserve distinct standby without a timeout override`() {
        for (scenario in listOf("ordinary", "repeat OFF", "legacy", "pending standby")) {
            val legacyDisplacement = scenario == "legacy"
            val rig = Rig(initialSystemTimeoutMs = if (legacyDisplacement) 10_000 else 300_000)
            rig.config.setPreventIdleDim(false)
            if (scenario == "pending standby") {
                rig.store.canWriteSecure = false
                rig.config.savedScreenOffTimeout = 120_000 // Earlier, completed dim cycle.
            }
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
            val displaced = ConfigDisplacedScreenTimeout(rig.config)
            // A prior release could save only the ambient timeout before an interrupted sleep.
            if (legacyDisplacement) displaced.displacedMs = 300_000
            val screen = ScreenController(
                backlight = rig.brightness,
                power = PortalPower(rig),
                route = ScreenOff.SCREEN_TIMEOUT,
                nap = {},
                displacedTimeout = displaced,
                beforeTimeoutDisplaced = rig.brightness::preparePortalStandbyForSleep,
                onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
            )
            if (!legacyDisplacement) {
                assertEquals(SleepOutcome.APPLIED, screen.sleep())
                assertEquals(1_800_000, rig.config.savedPortalSleepTimeoutEffective)
                // Repeating OFF must not replace the ordinary wake target with a fallback.
                if (scenario == "repeat OFF") {
                    assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
                }
                assertTrue(screen.wake())
            }
            assertEquals(-1, displaced.displacedMs)
            if (scenario == "pending standby") {
                assertEquals(300_000, rig.systemTimeoutMs)
                val retry = runCatching { rig.command(false) }
                assertEquals(300_000, rig.systemTimeoutMs)
                assertTrue(retry.exceptionOrNull() is IllegalStateException)
                assertEquals(1_800_000, rig.config.savedPortalSleepTimeoutEffective)
                rig.store.canWriteSecure = true
                rig.command(false)
                assertFalse(rig.writeLog.any { it.startsWith("system:") })
            }
            assertEquals(300_000, rig.systemTimeoutMs)
            assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
            assertNull(rig.config.savedPortalSleepTimeoutEffective)
        }
    }

    @Test fun `held screen-timeout OFF defers standby release until wake so ambient recompute preserves distinct effective baseline`() {
        for (originalEffective in listOf(-1, 1_800_000)) {
            val rig = Rig(isBatteryPortal = false, initialSystemTimeoutMs = 60_000)
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 1_200_000
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = originalEffective

            // 1. Enable prevent_idle_dim while awake.
            assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)
            assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutCharging)
            assertEquals(originalEffective, rig.config.savedPortalSleepTimeoutEffective)
            assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
            assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])

            // 2. Real ScreenController.sleep() via ScreenOff.SCREEN_TIMEOUT holds ambient in displacedMs.
            val displaced = ConfigDisplacedScreenTimeout(rig.config)
            val power = PortalPower(rig)
            val screen = ScreenController(
                backlight = rig.brightness,
                power = power,
                route = ScreenOff.SCREEN_TIMEOUT,
                nap = {},
                displacedTimeout = displaced,
                onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
            )
            assertEquals(SleepOutcome.APPLIED, screen.sleep())
            assertFalse(power.interactive)
            assertEquals(NEVER_SCREEN_TIMEOUT_MS, displaced.displacedMs)

            // 3. Owner turns prevent_idle_dim OFF while asleep.
            assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
            assertEquals(60_000, displaced.displacedMs)
            assertEquals(
                "distinct baseline ($originalEffective) must survive until wake writes ambient timeout",
                originalEffective,
                rig.config.savedPortalSleepTimeoutEffective,
            )

            // 4. First wake via ScreenController.wake() writes the deferred ambient timeout (triggering Portal OS's
            // recompute) and runs onDisplacedTimeoutRestored to finish restoring both charging and distinct effective.
            assertTrue(screen.wake())
            assertTrue(power.interactive)

            assertEquals(60_000, rig.systemTimeoutMs)
            assertEquals(-1, displaced.displacedMs)
            assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
            assertEquals(
                "wake after held OFF must preserve original effective=$originalEffective",
                originalEffective,
                rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT],
            )
            assertNull(rig.config.savedPortalSleepTimeoutCharging)
            assertNull(rig.config.savedPortalSleepTimeoutEffective)
            assertFalse(rig.config.portalSleepTimeoutApplied)
        }
    }

    @Test fun `held screen-timeout OFF preserves distinct effective baseline when restart ambient restore is rejected`() {
        for (originalEffective in listOf(-1, 1_800_000)) {
            val rig = Rig(isBatteryPortal = false, initialSystemTimeoutMs = 60_000)
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 1_200_000
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = originalEffective

            assertTrue(rig.brightness.applyPreventIdleDim(true, rig.config).effective)

            val displaced = ConfigDisplacedScreenTimeout(rig.config)
            var interactive = true
            var rejectAmbientWrite = false
            val power = object : ScreenPower {
                override fun isInteractive(): Boolean = interactive
                override fun pulseWake() { interactive = true }
                override fun isDeviceSecure(): Boolean = false
                override fun isDeviceAdminActive(): Boolean = false
                override fun lockNow(): Boolean = false
                override fun canWriteSystemSettings(): Boolean = true
                override fun canWriteSecureSettings(): Boolean = true
                override fun screenOffTimeoutMs(): Int = rig.systemTimeoutMs
                override fun setScreenOffTimeoutMs(ms: Int): Boolean {
                    if (rejectAmbientWrite) return false
                    rig.systemTimeoutMs = ms
                    rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] =
                        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] ?: 1_200_000
                    if (ms <= 10_000) interactive = false
                    return true
                }
                override fun stayOnWhilePluggedInMask(): Int = 0
                override fun setStayOnWhilePluggedInMask(mask: Int): Boolean = true
            }
            val firstScreen = ScreenController(
                backlight = rig.brightness,
                power = power,
                route = ScreenOff.SCREEN_TIMEOUT,
                nap = {},
                displacedTimeout = displaced,
                onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
            )
            assertEquals(SleepOutcome.APPLIED, firstScreen.sleep())
            assertFalse(interactive)

            // Owner turns prevent_idle_dim OFF while held asleep.
            rig.config.setPreventIdleDim(false)
            assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
            assertEquals(60_000, displaced.displacedMs)

            // Service restarts while the first ambient restore write is rejected: ScreenController
            // keeps displaced=60_000 for retry, so startup must NOT release Secure custody early.
            rejectAmbientWrite = true
            val restartedScreen = ScreenController(
                backlight = rig.brightness,
                power = power,
                route = ScreenOff.SCREEN_TIMEOUT,
                nap = {},
                displacedTimeout = displaced,
                onDisplacedTimeoutRestored = { rig.brightness.settlePortalStandbyAfterWake(rig.config) },
            )
            assertEquals(60_000, displaced.displacedMs)
            assertNull(rig.brightness.applyPreventIdleDimAtStart(rig.config))
            assertEquals(
                "baselines must stay intact while displaced ambient restore is still pending",
                originalEffective,
                rig.config.savedPortalSleepTimeoutEffective,
            )

            // Later wake succeeds in writing ambient=60_000 (Portal OS recompute runs), then settles Secure custody.
            rejectAmbientWrite = false
            assertTrue(restartedScreen.wake())
            assertTrue(interactive)
            assertEquals(60_000, rig.systemTimeoutMs)
            assertEquals(-1, displaced.displacedMs)
            assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
            assertEquals(
                "wake after rejected startup restore must preserve original effective=$originalEffective",
                originalEffective,
                rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT],
            )
            assertNull(rig.config.savedPortalSleepTimeoutCharging)
            assertNull(rig.config.savedPortalSleepTimeoutEffective)
            assertFalse(rig.config.portalSleepTimeoutApplied)
        }
    }

    @Test fun `missing WRITE_SECURE_SETTINGS leaves screen_off_timeout working and retries standby later`() {
        val rig = Rig(canWriteSecure = false)
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000

        val result = rig.brightness.applyPreventIdleDim(true, rig.config)

        assertTrue(result.effective)
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, rig.systemTimeoutMs)
        assertTrue(rig.config.preventIdleDimApplied)
        assertFalse(rig.config.portalSleepTimeoutApplied)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])

        // Once WRITE_SECURE_SETTINGS is granted, the next startup settles standby custody once.
        rig.store.canWriteSecure = true
        rig.writeLog.clear()
        rig.brightness.applyPreventIdleDimAtStart(rig.config)

        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertTrue(rig.config.portalSleepTimeoutApplied)
        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
    }

    @Test fun `a failed baseline commit cannot let ambient recomputation erase the owner timeout`() {
        for (explicit in listOf(false, true)) {
            val rig = Rig()
            rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
            rig.prefs.failNextPortalBaselineCommit = true
            fun applyTimeout() = if (explicit) rig.brightness.setScreenOffTimeout(600_000, null)
                else rig.brightness.applyPreventIdleDim(true, rig.config).effective

            assertFalse(applyTimeout())
            assertTrue(rig.writeLog.isEmpty())
            assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
            assertTrue(applyTimeout())
            assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
            assertEquals(1_800_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        }
    }

    @Test fun `first upgrade with vendor dream values takes custody before any recovery`() {
        val rig = Rig(screensaver = "com.facebook.alohaapps.launcher/.HomeDreamService")
        rig.config.preventIdleDimApplied = true
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 900_000
        assertFalse(rig.brightness.recoverPortalVendorDreamResetIfNeeded(rig.config) { false })
        assertTrue(rig.writeLog.isEmpty())
        rig.brightness.applyPreventIdleDimAtStart(rig.config)
        assertEquals(300_000, rig.systemTimeoutMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertEquals(900_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
    }

    private fun legacyOwnerWithoutSecure(): Rig {
        val legacy = Rig(canWriteSecure = false, initialSystemTimeoutMs = NEVER_SCREEN_TIMEOUT_MS)
        legacy.config.setPreventIdleDim(true)
        legacy.config.savedScreenOffTimeout = 300_000
        legacy.config.preventIdleDimApplied = true
        legacy.brightness.applyPreventIdleDimAtStart(legacy.config)
        assertTrue(legacy.writeLog.isEmpty())
        return legacy
    }

    @Test fun `failed OFF preparation leaves a pending ambient capture available for retry`() {
        val rig = Rig(initialSystemTimeoutMs = NEVER_SCREEN_TIMEOUT_MS)
        assertTrue(rig.config.commitPortalAmbientTimeout(300_000))
        rig.prefs.failNextPortalBaselineCommit = true
        assertTrue(runCatching { rig.command(false) }.exceptionOrNull() is IllegalStateException)
        assertTrue(rig.config.portalAmbientPending)
        rig.command(false)
        assertEquals(300_000, rig.systemTimeoutMs)
        assertFalse(rig.config.portalAmbientPending)
    }

    @Test fun `failed OFF preparation retains legacy ambient ownership across restart and grant`() {
        val legacy = legacyOwnerWithoutSecure()
        legacy.prefs.failNextPortalBaselineCommit = true
        assertTrue(runCatching { legacy.command(false) }.exceptionOrNull() is IllegalStateException)
        assertTrue(legacy.writeLog.isEmpty())
        assertFalse(legacy.config.preventIdleDim)

        val granted = Rig(initialSystemTimeoutMs = legacy.systemTimeoutMs, prefs = legacy.prefs)
        granted.brightness.applyPreventIdleDimAtStart(granted.config)
        granted.command(false)
        assertEquals(300_000, granted.systemTimeoutMs)
        assertEquals(listOf("system:screen_off_timeout=300000"), granted.writeLog.filter { it.startsWith("system:") })
    }

    @Test fun `legacy ambient owner restores standby edits made before the Secure grant`() {
        val legacy = legacyOwnerWithoutSecure()
        legacy.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] = 900_000
        legacy.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT] = 1_800_000
        val granted = Rig(initialSystemTimeoutMs = legacy.systemTimeoutMs, prefs = legacy.prefs)
        granted.store.secure.putAll(legacy.store.secure)
        granted.brightness.applyPreventIdleDimAtStart(granted.config)
        assertEquals(-1, granted.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, granted.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        granted.command(false)
        assertEquals(900_000, granted.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_800_000, granted.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertEquals(300_000, granted.systemTimeoutMs)
    }

    @Test fun `upgrade from prior release settles standby keys once without overwriting owner timeout`() {
        val rig = Rig(isBatteryPortal = false, initialSystemTimeoutMs = 180_000)
        rig.config.preventIdleDimApplied = true
        assertFalse(rig.config.portalSleepTimeoutApplied)

        assertNull(rig.brightness.applyPreventIdleDimAtStart(rig.config))

        assertEquals("owner-adjusted ambient timeout stays intact", 180_000, rig.systemTimeoutMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT])
        assertTrue(rig.config.portalSleepTimeoutApplied)

        // A later start writes nothing more.
        rig.writeLog.clear()
        assertNull(rig.brightness.applyPreventIdleDimAtStart(rig.config))
        assertEquals(emptyList<String>(), rig.writeLog)
    }

    @Test fun `vendor dream recovery works in prevent_idle_dim and explicit timeout modes and matches HomeDreamService only`() {
        // Exact component matching rejects SuperframeDream and bare package substrings.
        assertTrue(PortalSleepTimeoutCustody.isVendorHomeDream("com.facebook.alohaapps.launcher/com.facebook.alohaapps.launcher.HomeDreamService"))
        assertTrue(PortalSleepTimeoutCustody.isVendorHomeDream("com.facebook.alohaapps.launcher/.HomeDreamService"))
        assertTrue(PortalSleepTimeoutCustody.isVendorHomeDream("com.facebook.portal.home/.HomeDreamService"))
        assertFalse(PortalSleepTimeoutCustody.isVendorHomeDream("com.facebook.alohaapps.superframe/.SuperframeDream"))
        assertFalse(PortalSleepTimeoutCustody.isVendorHomeDream("com.facebook.alohaapps.launcher"))
        assertFalse(PortalSleepTimeoutCustody.isVendorHomeDream("com.example.other/com.facebook.aloha.HomeDreamService"))

        // 1. prevent_idle_dim mode preserves owner baseline (60s / 1200s) across recovery.
        val rig = Rig(
            screensaver = "com.facebook.alohaapps.launcher/com.facebook.alohaapps.launcher.HomeDreamService",
            initialSystemTimeoutMs = 60_000,
        )
        rig.brightness.applyPreventIdleDim(true, rig.config)
        rig.writeLog.clear()

        rig.systemTimeoutMs = PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_AMBIENT_MS
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] =
            PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_STANDBY_MS

        assertTrue(rig.brightness.recoverPortalVendorDreamResetIfNeeded(rig.config, isHeld = { false }))
        assertEquals(NEVER_SCREEN_TIMEOUT_MS, rig.systemTimeoutMs)
        assertEquals(-1, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(60_000, rig.config.savedScreenOffTimeout)
        assertEquals(1_200_000, rig.config.savedPortalSleepTimeoutCharging)

        // Disabling prevent_idle_dim after recovery restores the owner's 60s / 1200s, never 300s / 900s.
        assertTrue(rig.brightness.applyPreventIdleDim(false, rig.config).effective)
        assertEquals(60_000, rig.systemTimeoutMs)
        assertEquals(1_200_000, rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])

        // Second identical reset does not loop.
        rig.brightness.applyPreventIdleDim(true, rig.config)
        rig.writeLog.clear()
        rig.systemTimeoutMs = PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_AMBIENT_MS
        rig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] =
            PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_STANDBY_MS
        assertFalse(rig.brightness.recoverPortalVendorDreamResetIfNeeded(rig.config, isHeld = { false }))
        assertEquals(emptyList<String>(), rig.writeLog)

        // 2. Explicit timeout mode (prevent_idle_dim=false) also recovers once to the explicit timeout + standby=-1.
        val explicitRig = Rig(
            screensaver = "com.facebook.alohaapps.launcher/.HomeDreamService",
            initialSystemTimeoutMs = 60_000,
        )
        explicitRig.config.setPreventIdleDim(false)
        assertTrue(explicitRig.brightness.setScreenOffTimeout(600_000, held = null))
        explicitRig.systemTimeoutMs = PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_AMBIENT_MS
        explicitRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] =
            PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_STANDBY_MS

        assertTrue(explicitRig.brightness.recoverPortalVendorDreamResetIfNeeded(explicitRig.config, isHeld = { false }))
        assertEquals(600_000, explicitRig.systemTimeoutMs)
        assertEquals(-1, explicitRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING])
        assertEquals(1_200_000, explicitRig.config.savedPortalSleepTimeoutCharging)

        // 3. Recovery reads live held/OFF state inside lock and refuses when OFF or held.
        explicitRig.config.setPreventIdleDim(false)
        assertTrue(explicitRig.brightness.applyPreventIdleDim(false, explicitRig.config).effective)
        explicitRig.writeLog.clear()
        explicitRig.systemTimeoutMs = PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_AMBIENT_MS
        explicitRig.store.secure[PortalSleepTimeoutCustody.SLEEP_TIMEOUT_CHARGING] =
            PortalSleepTimeoutCustody.VENDOR_DREAM_RESET_STANDBY_MS
        assertFalse(explicitRig.brightness.recoverPortalVendorDreamResetIfNeeded(explicitRig.config, isHeld = { false }))
        assertFalse(rig.brightness.recoverPortalVendorDreamResetIfNeeded(rig.config, isHeld = { true }))
        assertEquals(emptyList<String>(), explicitRig.writeLog)
    }
}
