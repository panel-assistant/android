package io.panelassistant.android.state

import io.panelassistant.android.MdnsAdvertiser
import io.panelassistant.android.PaneldService
import io.panelassistant.android.ServiceDisplay
import io.panelassistant.android.ServiceTeardownBoundary
import io.panelassistant.android.control.BrightnessSetting
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.ServiceRuntimeOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: a brightness-zero panel that went dark at the owner's level L relights at L, whichever
 * process wakes it: the one that turned it off, or one that replaced it (an app update or a crash) while
 * the backlight was still at zero. The off never blanks before L is durable; a newer positive level
 * written meanwhile wins.
 *
 * Driven through the production dispatcher, screen owner and the service's never-blank guard. A
 * replacement is a second runtime with a new Config opened over the same durable store and the same
 * Android brightness setting, built without closing the first, as a killed process is.
 */
internal class ScreenLevelAcrossReplacementTest : PanelRuntimeRig() {
    @After fun restoreRenderer() { BuiltinDashboard.onScreenAwake(true) }

    /** Android's `SCREEN_BRIGHTNESS`: the one physical level both processes read and write. */
    private class Setting(var level: Int) : BrightnessSetting {
        val writes = mutableListOf<Int>()
        override fun read() = level
        override fun write(value: Int): Boolean { writes += value; level = value; return true }
    }

    private enum class Wake { HA_ON_COMMAND, NEVER_BLANK_GUARD }

    /**
     * Raw-zero route, through the Home Assistant dispatcher: a refused OFF holds the floor, the owner moves the
     * setting or the panel's effective level (or neither), the retry commits, and a replacement process's ON
     * relights at the owner's level. Ported from the review witness ss02-r6-raw-zero-retry.
     */
    @Test fun aRawZeroRetryRecordsTheOwnersLevelWhicheverWayItMovedWhileHeld() {
        val ownerLevel = 90
        for (change in listOf("untouched", "setting only", "node only")) {
            val node = io.panelassistant.android.control.FakeVendorScreen(node = ownerLevel)
            val backlight = io.panelassistant.android.control.SettingBacklight(node, setting = ownerLevel)
            val commits = AtomicBoolean(true)
            val store = MemoryPreferences { commits.get() }
            val first = rig(sharedPrefs = store, screenBacklight = backlight)
            var second: Rig? = null
            try {
                first.start()
                commits.set(false)
                assertNotEquals(change, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertTrue("$change: held at the visible floor", backlight.getCommanded() in 1 until ownerLevel)
                when (change) {
                    "setting only" -> backlight.setting = 130
                    "node only" -> node.node = 130
                }
                commits.set(true)
                assertEquals(change, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                val expected = if (change == "untouched") ownerLevel else 130
                second = rig(sharedPrefs = store, screenBacklight = backlight).also { it.start() }
                assertEquals(change, PanelAssistantCommandResult.Applied, submitNative(second!!, "screen", CommandValue.Light(true)))
                assertEquals("$change: relit", expected, backlight.getBrightness())
            } finally {
                second?.close()
                first.close()
            }
        }
    }

    /** The vendor route's setting, which interposes an automatic off between a bare ON's wake and its level read. */
    private class InterposingSetting(val backlight: io.panelassistant.android.control.SettingBacklight) : BrightnessSetting {
        var onPolicyRead: (() -> Unit)? = null
        override fun read(): Int {
            val action = onPolicyRead
            if (action != null && StackWalker.getInstance().walk { frames ->
                    frames.anyMatch { it.className == io.panelassistant.android.control.ScreenCommandPolicy::class.java.name }
                }) {
                onPolicyRead = null
                action()
            }
            return backlight.getCommanded()
        }
        override fun write(value: Int): Boolean { backlight.setBrightness(value); return true }
    }

    private fun vendorRig(store: MemoryPreferences, setting: InterposingSetting, node: io.panelassistant.android.control.FakeVendorScreen): Rig {
        val rig = rig(sharedPrefs = store, brightnessSetting = setting, screenOff = io.panelassistant.android.device.ScreenOff.VENDOR_RPC)
        // One panel: the vendor node behind the dispatcher's brightness setting.
        for ((field, value) in listOf("backlight" to setting.backlight, "vendor" to node)) {
            io.panelassistant.android.control.ScreenController::class.java.getDeclaredField(field)
                .apply { isAccessible = true }.set(rig.screen, value)
        }
        return rig.also { it.start() }
    }

    /**
     * A bare Home Assistant ON overtaken by the vendor route's automatic off, between its wake and its level read,
     * on a panel whose setting (90) and node (130) differ: the off records 130, and the ON's late reading of the
     * setting it left behind never replaces it, so the next ON relights at 130 in the same process as after a
     * replacement. Ported from the review witness ss02-r7-vendor-bare-on-race.
     */
    @Test fun aBareOnOvertakenByAnAutomaticOffNeverReplacesTheLevelThatOffRecorded() {
        for (replaced in listOf(false, true)) {
            val node = io.panelassistant.android.control.FakeVendorScreen(130, true, true, true, 128)
            val setting = InterposingSetting(io.panelassistant.android.control.SettingBacklight(node, setting = 90))
            val store = MemoryPreferences { true }
            val first = vendorRig(store, setting, node)
            var second: Rig? = null
            try {
                setting.onPolicyRead = { assertNotEquals("automatic off admitted", null, first.screen.sleepAutomatically()) }
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(true)))
                assertEquals("replaced=$replaced: the off darkened", 0, node.node)
                assertEquals("replaced=$replaced: recorded", 130, first.config.displacedScreenOnLevel)
                val waker = if (replaced) vendorRig(store, setting, node).also { second = it } else first
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(waker, "screen", CommandValue.Light(true)))
                assertEquals("replaced=$replaced: relit", 130, node.node)
            } finally {
                second?.close()
                first.close()
            }
        }
    }

    /**
     * A repeated vendor OFF on a panel already dark, over owner level × whether the node reads back × whether the
     * record commits: a refused
     * repeat never strands the panel dark without its touch wake, and a person can still tap it back. At an owner
     * level equal to the floor, the floor write cannot move the node, so the armed tap is the only way back.
     * Ported from the review witnesses ss02-vendor-repeat-failed-save-*.
     */
    @Test fun aRefusedRepeatVendorOffNeverStrandsADarkPanelWithoutItsTouchWake() {
        for (level in listOf(90, 10)) for (readable in listOf(true, false)) for (commitsRepeat in listOf(true, false)) {
            val case = "owner=$level readable=$readable commits=$commitsRepeat"
            val node = io.panelassistant.android.control.FakeVendorScreen(level, true, true, readable, 128)
            val backlight = io.panelassistant.android.control.SettingBacklight(node, setting = level)
            val setting = object : BrightnessSetting {
                override fun read() = backlight.getCommanded()
                override fun write(value: Int): Boolean { backlight.setBrightness(value); return true }
            }
            val tap = FakeWakeTap()
            val commits = AtomicBoolean(true)
            val store = MemoryPreferences { commits.get() }
            val rig = rig(sharedPrefs = store, brightnessSetting = setting, screenOff = io.panelassistant.android.device.ScreenOff.VENDOR_RPC, screenWakeTap = tap)
            io.panelassistant.android.control.ScreenController::class.java.getDeclaredField("vendor")
                .apply { isAccessible = true }.set(rig.screen, node)
            rig.start()
            try {
                assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
                assertEquals("$case: first off dark", 0, node.node)
                commits.set(commitsRepeat)
                val repeat = submitNative(rig, "screen", CommandValue.Light(false))
                assertTrue("$case: visible or still tap-wakeable", node.node > 0 || tap.armed)
                if (commitsRepeat) {
                    assertEquals(case, PanelAssistantCommandResult.Applied, repeat)
                } else {
                    assertNotEquals(case, PanelAssistantCommandResult.Applied, repeat)
                    assertEquals("$case: no further vendor call", 1, node.calls.size)
                }
                if (tap.armed) {
                    tap.fireTap()
                    assertTrue("$case: a tap brings it back", node.node > 0)
                }
            } finally {
                rig.close()
            }
        }
    }

    private enum class RepeatWake { ORIGINAL_TAP, ORIGINAL_HA_ON, REPLACEMENT_HA_ON }

    /** A vendor rig whose effective level comes through the production BLREAD fallback, unreadable on demand. */
    private fun vendorBlreadRig(
        store: android.content.SharedPreferences,
        setting: BrightnessSetting,
        node: io.panelassistant.android.control.FakeVendorScreen,
        tap: FakeWakeTap,
        screenOff: io.panelassistant.android.device.ScreenOff = io.panelassistant.android.device.ScreenOff.VENDOR_RPC,
    ): Rig {
        val rig = rig(sharedPrefs = store, brightnessSetting = setting, screenOff = screenOff, screenWakeTap = tap)
        io.panelassistant.android.control.ScreenController::class.java.getDeclaredField("vendor")
            .apply { isAccessible = true }.set(rig.screen, node)
        val replies = object : HashMap<String, String>() {
            override fun get(key: String): String? = if (key == "BLREAD" && node.readable) "${node.node} 255" else null
        }
        io.panelassistant.android.control.BrightnessController::class.java.getDeclaredField("daemon")
            .apply { isAccessible = true }.set(brightnessOf(rig), io.panelassistant.android.control.FakeDaemon(replies, true))
        return rig.also { it.start() }
    }

    private fun brightnessOf(rig: Rig) = io.panelassistant.android.control.ScreenController::class.java
        .getDeclaredField("backlight").apply { isAccessible = true }.get(rig.screen) as io.panelassistant.android.control.BrightnessController

    private fun refreshEffectiveRead(rig: Rig) =
        (io.panelassistant.android.control.BrightnessController::class.java.getDeclaredField("effective")
            .apply { isAccessible = true }.get(brightnessOf(rig)) as io.panelassistant.android.util.Cached<*>).invalidate()

    /**
     * A refused repeat vendor OFF that keeps the earlier off keeps its restore level too: on a panel whose node (130)
     * and setting (90) differ, the earlier off recorded 130, and whether the node reads back or not during the repeat,
     * a tap or Home Assistant ON in the same process relights at 130, as a replacement process does.
     * Ported from the review witness VendorRepeatRestoreLevelReview.
     */
    @Test fun aRefusedRepeatVendorOffKeepsTheEarlierOffsRestoreLevelInEveryProcess() {
        for (readable in listOf(true, false)) for (wake in RepeatWake.values()) {
            val case = "readable=$readable wake=$wake"
            val node = io.panelassistant.android.control.FakeVendorScreen(130, true, true, true, 128)
            val backlight = io.panelassistant.android.control.SettingBacklight(node, setting = 90)
            val setting = object : BrightnessSetting {
                override fun read() = backlight.getCommanded()
                override fun write(value: Int): Boolean { backlight.setBrightness(value); return true }
            }
            val tap = FakeWakeTap()
            val commits = AtomicBoolean(true)
            val store = MemoryPreferences { commits.get() }
            val first = vendorBlreadRig(store, setting, node, tap)
            var second: Rig? = null
            try {
                refreshEffectiveRead(first)
                assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertEquals("$case: first record", 130, first.config.displacedScreenOnLevel)
                node.readable = readable
                refreshEffectiveRead(first)
                commits.set(false)
                assertNotEquals(case, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertTrue("$case: tap kept", tap.armed)
                when (wake) {
                    RepeatWake.ORIGINAL_TAP -> tap.fireTap()
                    RepeatWake.ORIGINAL_HA_ON ->
                        assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(true)))
                    RepeatWake.REPLACEMENT_HA_ON -> {
                        second = vendorBlreadRig(store, setting, node, FakeWakeTap())
                        assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(second!!, "screen", CommandValue.Light(true)))
                    }
                }
                assertEquals("$case: relit", 130, node.node)
            } finally {
                second?.close()
                first.close()
            }
        }
    }

    /** The production persistence under the preferences facade, refusing one write when told. */
    private class RefusingPersistence : io.panelassistant.android.persistence.StateNamespacePersistence {
        val disk = HashMap<String, Any>()
        var refuseNext = false
        var failures = 0
        private fun refuses() = refuseNext.also { if (it) { refuseNext = false; failures++ } }
        @Synchronized override fun initialize(): Map<String, Any> = HashMap(disk)
        @Synchronized override fun persist(mutation: io.panelassistant.android.persistence.StateMutation): Boolean {
            if (refuses()) return false
            mutation.changes.forEach { (key, value) -> if (value == null) disk.remove(key) else disk[key] = value }
            return true
        }
        @Synchronized override fun replace(snapshot: Map<String, Any>): Boolean {
            if (refuses()) return false
            disk.clear(); disk.putAll(snapshot); return true
        }
    }

    /**
     * The refused repeat's record never reaches disk, even when an unrelated Config write follows it, through the
     * production preferences facade: on a node (130) that differs from the setting (90), the earlier off's 130 is
     * what a tap, a same-process ON and a replacement ON all relight at, with the node readable or not.
     * Ported from the review witness VendorRepeatDurabilityReview.
     */
    @Test fun aRefusedRepeatRecordNeverReachesDiskThroughALaterUnrelatedWrite() {
        for (readable in listOf(true, false)) for (unrelatedWrite in listOf(false, true)) for (wake in RepeatWake.values()) {
            val case = "readable=$readable unrelatedWrite=$unrelatedWrite wake=$wake"
            val node = io.panelassistant.android.control.FakeVendorScreen(130, true, true, true, 128)
            val backlight = io.panelassistant.android.control.SettingBacklight(node, setting = 90)
            val setting = object : BrightnessSetting {
                override fun read() = backlight.getCommanded()
                override fun write(value: Int): Boolean { backlight.setBrightness(value); return true }
            }
            val tap = FakeWakeTap()
            val persistence = RefusingPersistence()
            val writers = listOf(java.util.concurrent.Executors.newSingleThreadExecutor(), java.util.concurrent.Executors.newSingleThreadExecutor())
            val store = io.panelassistant.android.persistence.SqliteStatePreferences(persistence, writers[0])
            val first = vendorBlreadRig(store, setting, node, tap)
            var second: Rig? = null
            try {
                refreshEffectiveRead(first)
                assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertEquals("$case: first record", 130, first.config.displacedScreenOnLevel)
                node.readable = readable
                refreshEffectiveRead(first)
                persistence.refuseNext = true
                val repeat = submitNative(first, "screen", CommandValue.Light(false))
                if (readable) {
                    // The dark node offers no new level, so the repeat has nothing to write that could be refused.
                    assertEquals(case, PanelAssistantCommandResult.Applied, repeat)
                    persistence.refuseNext = false
                } else {
                    assertNotEquals(case, PanelAssistantCommandResult.Applied, repeat)
                }
                assertEquals("$case: refused writes", if (readable) 0 else 1, persistence.failures)
                if (unrelatedWrite) assertTrue(case, first.config.commitBootChimeSilenced(true))
                assertEquals("$case: on disk", 130, persistence.initialize()["displaced_screen_on_level"])
                when (wake) {
                    RepeatWake.ORIGINAL_TAP -> tap.fireTap()
                    RepeatWake.ORIGINAL_HA_ON ->
                        assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(true)))
                    RepeatWake.REPLACEMENT_HA_ON -> {
                        val reopened = io.panelassistant.android.persistence.SqliteStatePreferences(persistence, writers[1])
                        second = vendorBlreadRig(reopened, setting, node, FakeWakeTap())
                        assertEquals(case, PanelAssistantCommandResult.Applied, submitNative(second!!, "screen", CommandValue.Light(true)))
                    }
                }
                assertEquals("$case: relit", 130, node.node)
            } finally {
                second?.close()
                first.close()
                writers.forEach { it.shutdown() }
            }
        }
    }

    private data class Case(
        val name: String,
        val replaced: Boolean,
        val wake: Wake,
        val relitMeanwhile: Int? = null,
        /** The first off finds the store refusing commits; the retry is the very next off, from the floor. */
        val firstOffUnsaved: Boolean = false,
    )

    @Test(timeout = 120_000)
    fun aDarkPanelRelightsAtTheOwnersLevel() {
        val ownerLevel = 90
        val cases = listOf(
            Case("same process, Home Assistant ON", replaced = false, wake = Wake.HA_ON_COMMAND),
            Case("replaced process, Home Assistant ON", replaced = true, wake = Wake.HA_ON_COMMAND),
            Case("replaced process, never-blank guard", replaced = true, wake = Wake.NEVER_BLANK_GUARD),
            Case("replaced process, relit at 40 before the ON", replaced = true, wake = Wake.HA_ON_COMMAND, relitMeanwhile = 40),
            Case("replaced process, the first off could not save the level", replaced = true, wake = Wake.HA_ON_COMMAND, firstOffUnsaved = true),
            Case("replaced process, guard, the first off could not save the level", replaced = true, wake = Wake.NEVER_BLANK_GUARD, firstOffUnsaved = true),
        )
        for (case in cases) {
            val commits = AtomicBoolean(true)
            val store = MemoryPreferences { commits.get() }
            val setting = Setting(ownerLevel)
            val firstTap = FakeWakeTap()
            val first = rig(sharedPrefs = store, brightnessSetting = setting, screenWakeTap = firstTap)
            var second: Rig? = null
            try {
                first.start()
                if (case.firstOffUnsaved) {
                    commits.set(false)
                    assertNotEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                    assertFalse("${case.name}: never blanked before the level was durable", 0 in setting.writes)
                    assertFalse("${case.name}: no touch overlay is left over a visible dashboard", firstTap.armed)
                    assertTrue("${case.name}: held at the visible floor, ${setting.level}", setting.level in 1 until ownerLevel)
                    // The retry is the next OFF, straight from the floor.
                    commits.set(true)
                }
                assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertEquals(case.name, 0, setting.level)

                val waking = if (case.replaced) {
                    rig(sharedPrefs = store, brightnessSetting = setting).also { second = it; it.start() }
                } else first
                case.relitMeanwhile?.let { setting.level = it }

                when (case.wake) {
                    Wake.HA_ON_COMMAND ->
                        assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(waking, "screen", CommandValue.Light(true)))
                    Wake.NEVER_BLANK_GUARD -> guard(waking).relightIfUnexpectedlyDark()
                }
                assertEquals(case.name, case.relitMeanwhile ?: ownerLevel, setting.level)
            } finally {
                second?.close()
                first.close()
            }
        }
    }

    /** The service entries that can find a vendor panel dark when a process starts. */
    private enum class StartupTrigger(val run: (ServiceDisplay) -> Unit) {
        VENDOR_UP(ServiceDisplay::restoreLevelOverVendor),
        VENDOR_HOLD(ServiceDisplay::holdLevelAgainstVendor),
        NEVER_BLANK_GUARD(ServiceDisplay::relightIfUnexpectedlyDark),
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.flatMap { first -> permutations(items - first).map { listOf(first) + it } }

    /**
     * Invariant: a replacement process relights a vendor panel its predecessor darkened at the on level that off
     * recorded, whichever of vendor-up, the periodic vendor hold or the never-blank guard runs first, and the relight
     * ends the record. The setting (90) and the node (130) differ, so the record is the only source of 130.
     * Controls: a process's own off stays dark, a dark with no record relights at the retained setting, a lit node
     * at the vendor's own level still takes the commanded one, and with the hold refused the guard alone relights.
     * Each row runs the three triggers through the service's display owner, in one order.
     */
    @Test fun aReplacementRelightsAnInheritedVendorDarkAtTheRecordedLevelWhicheverStartupTriggerRunsFirst() {
        data class Row(
            val name: String,
            val order: List<StartupTrigger>,
            val replaced: Boolean = true,
            val recorded: Boolean = true,
            val lit: Boolean = false,
            val holdAllowed: Boolean = true,
            val readable: Boolean = true,
            val clearCommits: Boolean = true,
            /** Android's interactivity in the replacement; false is Android's own sleep, which nothing here wakes. */
            val interactive: Boolean = true,
            /** The owner's brightness while lit, after the order; every trigger then runs again and must keep it. */
            val ownerAfter: Int? = null,
            /** The screen-off route; a profile may name a vendor service beside another route. */
            val route: io.panelassistant.android.device.ScreenOff = io.panelassistant.android.device.ScreenOff.VENDOR_RPC,
            /** The first process's wake fails to clear its record, then the owner sets this level while lit. */
            val staleRecordOwner: Int? = null,
            /** The replacement turns the panel off itself, a person wakes it at the vendor, then the owner sets this. */
            val offThenPhysicalWakeOwner: Int? = null,
            /** A lit panel: no trigger asks the vendor to switch the screen on. */
            val noVendorWake: Boolean = false,
            /** The node after the first trigger and after the last; null for "the same as after the first". */
            val afterFirst: Int,
            val atEnd: Int? = null,
        )
        val all = StartupTrigger.values().toList()
        val rows = permutations(all).map { Row("inherited dark, ${it.joinToString(" then ")}", it, afterFirst = 130) } + listOf(
            Row("inherited dark, the store refuses the clear", all, clearCommits = false, afterFirst = 130),
            Row("inherited dark, node unreadable, vendor-up first", all, readable = false, afterFirst = 130),
            Row("inherited dark, vendor hold refused, the guard relights", all, holdAllowed = false, afterFirst = 0, atEnd = 130),
            Row("inherited dark, Android asleep, nothing relights it at the setting", all, interactive = false, afterFirst = 0),
            Row("inherited dark, the store refuses the clear, then the owner's level", all, clearCommits = false, afterFirst = 130, ownerAfter = 200),
            Row("lit over a stale record at the owner's level", all, staleRecordOwner = 200, afterFirst = 200),
            // Named exclusion: a stale record (failed clear) and an unreadable node at startup look like an inherited
            // dark; the record wins, visibly lit at its level rather than the owner's later one. Two faults at once.
            Row("lit over a stale record, node unreadable: the record wins", all, staleRecordOwner = 200, readable = false, afterFirst = 130),
            Row("own off in the replacement, then a physical wake, then the owner's level", listOf(StartupTrigger.VENDOR_UP),
                offThenPhysicalWakeOwner = 200, readable = false, afterFirst = 200),
            Row("brightness-zero route beside a vendor service, vendor-up and hold leave it as before",
                listOf(StartupTrigger.VENDOR_UP, StartupTrigger.VENDOR_HOLD), route = io.panelassistant.android.device.ScreenOff.BRIGHTNESS_ZERO, afterFirst = 0),
            Row("own off, vendor-up and hold leave it dark", listOf(StartupTrigger.VENDOR_UP, StartupTrigger.VENDOR_HOLD), replaced = false, afterFirst = 0),
            Row("dark without a record, vendor-up", all, recorded = false, afterFirst = 90),
            Row("dark without a record, guard", all.reversed(), recorded = false, afterFirst = 90),
            Row("lit at the vendor's own level, vendor-up", all, lit = true, afterFirst = 90),
            Row("lit at the vendor's own level, hold", listOf(StartupTrigger.VENDOR_HOLD), lit = true, afterFirst = 90),
            Row("lit, node unreadable, vendor-up", listOf(StartupTrigger.VENDOR_UP), lit = true, readable = false, afterFirst = 90, noVendorWake = true),
        )
        // Every row runs, so a failure names each order it breaks rather than only the first.
        val failures = mutableListOf<String>()
        for (row in rows) try {
            val node = io.panelassistant.android.control.FakeVendorScreen(130, true, true, true, 128)
            val backlight = io.panelassistant.android.control.SettingBacklight(node, setting = 90)
            val setting = object : BrightnessSetting {
                override fun read() = backlight.getCommanded()
                override fun write(value: Int): Boolean { backlight.setBrightness(value); return true }
            }
            val commits = AtomicBoolean(true)
            val store = MemoryPreferences { commits.get() }
            val first = vendorBlreadRig(store, setting, node, FakeWakeTap(), row.route)
            var second: Rig? = null
            try {
                refreshEffectiveRead(first)
                val vendorRoute = row.route == io.panelassistant.android.device.ScreenOff.VENDOR_RPC
                if (!row.lit) {
                    if (row.recorded) {
                        assertEquals(row.name, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                        if (vendorRoute) assertEquals("${row.name}: recorded", 130, first.config.displacedScreenOnLevel)
                        else assertTrue("${row.name}: recorded", first.config.displacedScreenOnLevel in 1..255)
                    } else node.node = 0  // an older build's vendor off, which kept no record
                    assertEquals("${row.name}: dark", 0, node.node)
                    if (vendorRoute) assertEquals("${row.name}: the setting kept the owner's", 90, backlight.getCommanded())
                }
                row.staleRecordOwner?.let { owner ->
                    commits.set(false)
                    assertTrue(row.name, first.screen.wake())
                    commits.set(true)
                    assertEquals("${row.name}: the record outlived the wake", 130, first.config.displacedScreenOnLevel)
                    backlight.setBrightness(owner)
                }
                val waking = if (row.replaced) vendorBlreadRig(store, setting, node, FakeWakeTap(), row.route).also { second = it } else first
                node.holdAllowed = row.holdAllowed
                row.offThenPhysicalWakeOwner?.let { owner ->
                    refreshEffectiveRead(waking)
                    assertEquals(row.name, PanelAssistantCommandResult.Applied, submitNative(waking, "screen", CommandValue.Light(false)))
                    node.node = 128  // woken at the vendor's own control
                    assertTrue("${row.name}: the physical wake is adopted", waking.screen.reconcilePhysicalWake())
                    backlight.setBrightness(owner)
                }
                node.readable = row.readable
                commits.set(row.clearCommits)
                (io.panelassistant.android.control.ScreenController::class.java.getDeclaredField("power")
                    .apply { isAccessible = true }.get(waking.screen) as io.panelassistant.android.control.FakeScreenPower)
                    .interactive = row.interactive
                val display = guard(waking, node)
                row.order.forEachIndexed { index, trigger ->
                    trigger.run(display)
                    if (index == 0) {
                        node.readable = true
                        assertEquals("${row.name}: after ${trigger.name}", row.afterFirst, node.node)
                    }
                }
                assertEquals("${row.name}: at the end", row.atEnd ?: row.afterFirst, node.node)
                if (row.noVendorWake) assertFalse("${row.name}: no vendor wake on a lit panel", true in node.calls)
                row.ownerAfter?.let { owner ->
                    backlight.setBrightness(owner)
                    node.readable = false  // a lit, unreadable node over the record the failed clear left
                    all.forEach { it.run(display) }
                    assertEquals("${row.name}: the owner's later level", owner, node.node)
                }
                if (vendorRoute && row.replaced && row.recorded && row.clearCommits && row.interactive && row.staleRecordOwner == null && row.offThenPhysicalWakeOwner == null) {
                    assertEquals("${row.name}: the relight ended the record", -1, waking.config.displacedScreenOnLevel)
                }
            } finally {
                second?.close()
                first.close()
            }
        } catch (failure: AssertionError) {
            failures += failure.message.orEmpty()
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun blPowerOffRecordPersistsAcrossProcessReplacementAndClearsOnConfirmedWake() {
        var blPower = 0
        var helperPresent = true
        val daemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = helperPresent
            override fun send(cmd: String): String? {
                if (!helperPresent) return null
                return when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val store = MemoryPreferences()
        val first = rig(
            sharedPrefs = store,
            screenOff = ScreenOff.DAEMON_BLPOWER,
            screenRoot = FakeRootShell(available = false, runResult = false),
            screenDaemon = daemon,
        )
        var second: Rig? = null
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
            assertEquals(4, blPower)
            assertTrue("bl_power off must persist to Config", first.config.displacedBlPowerOff)

            helperPresent = false
            second = rig(
                sharedPrefs = store,
                screenOff = ScreenOff.DAEMON_BLPOWER,
                screenRoot = FakeRootShell(available = false, runResult = false),
                screenDaemon = daemon,
            )
            assertTrue("replacement process reads persisted bl_power off", second.config.displacedBlPowerOff)
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(second, "screen", CommandValue.Light(true)))
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(second, "screen", CommandValue.Light(true, brightness = 180)))
            assertEquals(4, blPower)

            helperPresent = true
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(second, "screen", CommandValue.Light(true)))
            assertEquals(0, blPower)
            assertFalse("confirmed wake clears persisted bl_power off", second.config.displacedBlPowerOff)
        } finally {
            second?.close()
            first.close()
        }
    }

    /** The service's display owner over [rig]'s screen, as PaneldService runs its periodic guard. */
    private fun guard(rig: Rig, vendor: io.panelassistant.android.platform.VendorScreen? = null): ServiceDisplay {
        val runtime = ServiceRuntimeOwner(
            PaneldService.NetworkRuntime(rig.core, rig.commands, allocate(MdnsAdvertiser::class.java)),
            "screen-level-guard-test",
        )
        val display = ServiceDisplay(
            service = FakeContext(rig.tmp, MemoryPreferences()),
            scope = CoroutineScope(Dispatchers.Unconfined),
            teardownBoundary = ServiceTeardownBoundary(),
            config = { rig.config },
            profile = { error("the guard reads no profile") },
            runtime = { runtime },
            runtimeInstalled = { true },
            liveSettingAuthority = { error("the guard queues no live setting") },
            haLinks = { error("the guard touches no HA link") },
            sensors = { error("the guard reads no sensor") },
            sensorsReady = { false },
            controls = { error("the guard uses no system control") },
        )
        ServiceDisplay::class.java.getDeclaredField("screen").apply { isAccessible = true }.set(display, rig.screen)
        vendor?.let { ServiceDisplay::class.java.getDeclaredField("vendorScreen").apply { isAccessible = true }.set(display, it) }
        return display
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocate(type: Class<T>): T {
        val unsafe = Class.forName("sun.misc.Unsafe")
        val field = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }
        return unsafe.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type) as T
    }
}
