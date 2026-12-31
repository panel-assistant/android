package io.panelassistant.android.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the decision behind CompanionInstaller.shouldInstallTarget. */
class ComponentUpdaterTest {
    // ---- isUpdate: the shared compare-and-decide core (identity + variant-normalized) ----

    @Test fun isUpdateTrueWhenStrictlyNewer() {
        assertTrue(ComponentUpdater.isUpdate("0.9.3", "0.9.2"))
        assertTrue(ComponentUpdater.isUpdate("0.9.2", "0.9.2-rc4"))
        assertTrue(ComponentUpdater.isUpdate("0.9.2-rc4", "0.9.2-rc3"))
        assertTrue(ComponentUpdater.isUpdate("0.9.2-rc1", "0.9.2-beta9"))
    }

    @Test fun isUpdateFalseWhenEqualOrOlder() {
        assertFalse(ComponentUpdater.isUpdate("0.9.2", "0.9.2"))
        assertFalse(ComponentUpdater.isUpdate("2026.5.4", "2026.5.4.0")) // trailing-zero equality
        assertFalse(ComponentUpdater.isUpdate("0.9.2-rc3", "0.9.2"))
        assertFalse(ComponentUpdater.isUpdate("0.9.1", "0.9.2"))
    }

    @Test fun isUpdateFailsClosedOnMalformedVersion() {
        // A malformed candidate must never read as newer (would otherwise install junk / flag a false update).
        assertFalse(ComponentUpdater.isUpdate("release-next", "0.9.2"))
        assertFalse(ComponentUpdater.isUpdate("2026.x.4", "2026.5.4"))
    }

    @Test fun forceApplysEvenWhenNotNewer() {
        // The deliberate manual / channel-switch downgrade path for Companion.
        assertTrue(ComponentUpdater.isUpdate("0.9.1", "0.9.2", force = true))
        assertTrue(ComponentUpdater.isUpdate("0.9.2", "0.9.2", force = true))
        assertTrue(ComponentUpdater.isUpdate("release-next", "0.9.2", force = true))
    }

    @Test fun installedNormalizeStripsVariantBeforeComparing() {
        val strip = UpdateChecker::stripVariant
        assertFalse(ComponentUpdater.isUpdate("2026.6.5", "2026.6.5-minimal", installedNormalize = strip))
        assertTrue(ComponentUpdater.isUpdate("2026.6.5", "2026.5.3-minimal", installedNormalize = strip))
        assertFalse(ComponentUpdater.isUpdate("2026.5.4", "2026.5.4-full", installedNormalize = strip))
    }

    @Test fun blankInstalledIsNeverNewerButForceStillApplies() {
        assertFalse(ComponentUpdater.isUpdate("2026.6.5", "", installedNormalize = UpdateChecker::stripVariant))
        assertTrue(ComponentUpdater.isUpdate("2026.6.5", "", force = true))
    }
}
