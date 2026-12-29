package io.panelassistant.android

import android.content.Intent
import io.panelassistant.android.control.SystemController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchScreenPolicyTest {
    @Test fun aStartNobodyAskedForOpensAReadyDashboardWithKioskOff() = assertUnaskedOpensDashboard(kiosk = false)

    @Test fun aStartNobodyAskedForOpensAReadyDashboardOnANewVersionWithKioskOn() = assertUnaskedOpensDashboard(kiosk = true)

    private fun assertUnaskedOpensDashboard(kiosk: Boolean) {
        for (renderer in listOf(SystemController.BUILTIN_DASHBOARD, "com.example.renderer")) {
            for (lastShown in listOf<Long?>(null, VERSION - 1, VERSION)) {
                val decision = decide(kiosk, renderer, lastShown = lastShown, entry = LaunchEntry.UNASKED)
                assertEquals("$renderer $lastShown", LaunchDestination.DASHBOARD, decision.destination)
                assertFalse("the page was not shown", decision.rememberVersionShown)
            }
        }
    }

    @Test fun onlyTheAppIconAndTheAdminTileCountAsAsked() {
        assertEquals(LaunchEntry.UNASKED, launchEntry(categories = null, explicitAdminEntry = false))
        assertEquals(LaunchEntry.APP_ICON, launchEntry(setOf(Intent.CATEGORY_LAUNCHER), explicitAdminEntry = false))
        assertEquals(LaunchEntry.ADMIN_TILE, launchEntry(categories = null, explicitAdminEntry = true))
    }

    @Test fun appIconWithKioskOffKeepsIntroForBuiltinAndExternalRenderers() {
        assertIntro(decide(kiosk = false, renderer = SystemController.BUILTIN_DASHBOARD))
        assertIntro(decide(kiosk = false, renderer = "com.example.renderer"))
    }

    @Test fun builtinKioskShowsIntroOnFirstInstallThenBypassesForSameVersion() {
        val first = decide(lastShown = null)
        assertIntro(first)
        assertTrue(first.rememberVersionShown)

        val same = decide(lastShown = VERSION)
        assertEquals(LaunchDestination.DASHBOARD, same.destination)
        assertFalse(same.rememberVersionShown)
    }

    @Test fun builtinKioskShowsIntroForBothUpgradeAndDowngrade() {
        for (otherVersion in listOf(VERSION - 1, VERSION + 1)) {
            val decision = decide(lastShown = otherVersion)
            assertIntro(decision)
            assertTrue(decision.rememberVersionShown)
        }
    }

    @Test fun externalKioskBypassesIntroRegardlessOfRememberedVersion() {
        for (lastShown in listOf<Long?>(null, VERSION, VERSION - 1)) {
            assertEquals(
                LaunchDestination.DASHBOARD,
                decide(renderer = "com.example.renderer", lastShown = lastShown).destination,
            )
        }
    }

    @Test fun unavailableUnconfiguredAndCrashLoopingTargetsKeepRecoveryVisible() {
        for (entry in LaunchEntry.entries) {
            for (kiosk in listOf(false, true)) {
                assertIntro(decide(kiosk, launchAvailable = false, entry = entry))
                assertIntro(decide(kiosk, builtInUrlConfigured = false, entry = entry))
                assertIntro(decide(kiosk, crashLooping = true, entry = entry))
            }
        }
    }

    @Test fun explicitAdminEntryAlwaysKeepsIntroVisible() {
        val decision = decide(entry = LaunchEntry.ADMIN_TILE)
        assertIntro(decision)
        assertFalse(decision.rememberVersionShown)
    }

    @Test fun introAcknowledgementRequiresTheCurrentAttachedPresentedGeneration() {
        fun admitted(
            generation: Boolean = true,
            presented: Boolean = true,
            attached: Boolean = true,
            finishing: Boolean = false,
            destroyed: Boolean = false,
            chosen: Boolean = true,
        ) = mayAcknowledgePresentedIntro(
            generationMatches = generation,
            presentedViewMatches = presented,
            viewAttached = attached,
            activityFinishing = finishing,
            activityDestroyed = destroyed,
            startupChosen = chosen,
        )

        assertTrue(admitted())
        assertFalse(admitted(generation = false))
        assertFalse(admitted(presented = false))
        assertFalse(admitted(attached = false))
        assertFalse(admitted(finishing = true))
        assertFalse(admitted(destroyed = true))
        assertFalse(admitted(chosen = false))
    }

    @Test fun recreationBeforeFirstDrawRetainsPendingAcknowledgementAndReturnDeadline() {
        val plan = restoreLaunchIntro(
            saved = SavedLaunchIntroState(
                explicitAdminEntry = false,
                pendingVersionCode = VERSION,
                autoReturnRemainingMs = 88_000L,
                autoReturnNextAttemptRemainingMs = 6_000L,
            ),
            currentVersionCode = VERSION,
            lastShownVersionCode = null,
            minimumReturnDelayMs = 250L,
            maximumReturnWindowMs = 90_000L,
        )

        assertFalse(plan.explicitAdminEntry)
        assertEquals(VERSION, plan.pendingVersionCode)
        assertEquals(88_000L, plan.autoReturnRemainingMs)
        assertEquals(6_000L, plan.autoReturnDelayMs)
    }

    @Test fun recreationAfterAcknowledgementRetainsOnlyRemainingReturnSchedule() {
        val plan = restoreLaunchIntro(
            saved = SavedLaunchIntroState(
                explicitAdminEntry = false,
                // onSave may capture pending immediately before the first-draw commit completes;
                // durable config wins when the replacement activity restores that stale bundle.
                pendingVersionCode = VERSION,
                autoReturnRemainingMs = 87_000L,
                autoReturnNextAttemptRemainingMs = 5_000L,
            ),
            currentVersionCode = VERSION,
            lastShownVersionCode = VERSION,
            minimumReturnDelayMs = 250L,
            maximumReturnWindowMs = 90_000L,
        )

        assertNull(plan.pendingVersionCode)
        assertEquals(87_000L, plan.autoReturnRemainingMs)
        assertEquals(5_000L, plan.autoReturnDelayMs)
    }

    @Test fun explicitAdminRecreationNeverAcquiresAnAutoReturnSchedule() {
        val plan = restoreLaunchIntro(
            saved = SavedLaunchIntroState(
                explicitAdminEntry = true,
                pendingVersionCode = null,
                autoReturnRemainingMs = 87_000L,
                autoReturnNextAttemptRemainingMs = 5_000L,
            ),
            currentVersionCode = VERSION,
            lastShownVersionCode = VERSION,
            minimumReturnDelayMs = 250L,
            maximumReturnWindowMs = 90_000L,
        )

        assertTrue(plan.explicitAdminEntry)
        assertNull(plan.pendingVersionCode)
        assertNull(plan.autoReturnRemainingMs)
        assertNull(plan.autoReturnDelayMs)
    }

    @Test fun rebootLikeUptimeResetCannotExtendRestoredReturnBeyondOneWindow() {
        val plan = restoreLaunchIntro(
            saved = SavedLaunchIntroState(
                explicitAdminEntry = false,
                pendingVersionCode = null,
                autoReturnRemainingMs = Long.MAX_VALUE,
                autoReturnNextAttemptRemainingMs = 8_000L,
            ),
            currentVersionCode = VERSION,
            lastShownVersionCode = VERSION,
            minimumReturnDelayMs = 250L,
            maximumReturnWindowMs = 90_000L,
        )

        assertEquals(90_000L, plan.autoReturnRemainingMs)
        assertEquals(8_000L, plan.autoReturnDelayMs)
    }

    @Test fun slowStartupDoesNotConsumeVisibleIntroDwellTime() {
        val prepared = prepareVisibleAutoReturn(
            restoredRemainingMs = null,
            restoredDelayMs = null,
            defaultWindowMs = 90_000L,
            defaultFirstDelayMs = 8_000L,
        )
        assertEquals(PreparedVisibleAutoReturn(90_000L, 8_000L), prepared)

        // Simulate an old panel taking seven seconds between preparing the view and drawing it.
        val armed = armVisibleAutoReturn(requireNotNull(prepared), firstDrawAtMs = 8_000L)
        assertEquals(98_000L, armed.deadlineMs)
        assertEquals(16_000L, armed.firstAttemptMs)
    }

    @Test fun restoredReturnKeepsItsRemainingVisibleWindow() {
        val prepared = prepareVisibleAutoReturn(
            restoredRemainingMs = 60_000L,
            restoredDelayMs = 6_000L,
            defaultWindowMs = 90_000L,
            defaultFirstDelayMs = 8_000L,
        )
        assertEquals(PreparedVisibleAutoReturn(60_000L, 6_000L), prepared)

        val armed = armVisibleAutoReturn(requireNotNull(prepared), firstDrawAtMs = 12_000L)
        assertEquals(72_000L, armed.deadlineMs)
        assertEquals(18_000L, armed.firstAttemptMs)
    }

    private fun decide(
        kiosk: Boolean = true,
        renderer: String = SystemController.BUILTIN_DASHBOARD,
        builtInUrlConfigured: Boolean = true,
        launchAvailable: Boolean = true,
        crashLooping: Boolean = false,
        lastShown: Long? = VERSION,
        entry: LaunchEntry = LaunchEntry.APP_ICON,
    ): LaunchScreenDecision = LaunchScreenPolicy.decide(
        kioskEnabled = kiosk,
        configuredRenderer = renderer,
        builtInUrlConfigured = builtInUrlConfigured,
        dashboardLaunchAvailable = launchAvailable,
        dashboardRecoveryBlocked = crashLooping,
        currentVersionCode = VERSION,
        lastShownVersionCode = lastShown,
        entry = entry,
    )

    private fun assertIntro(decision: LaunchScreenDecision) {
        assertEquals(LaunchDestination.INTRO, decision.destination)
    }

    private companion object {
        const val VERSION = 323L
    }
}
