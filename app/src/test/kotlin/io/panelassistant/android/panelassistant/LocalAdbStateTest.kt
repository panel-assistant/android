package io.panelassistant.android.panelassistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** One definition of "Panel Assistant holds network ADB off", shared by the ADB switch and the Guard DB proof. */
class LocalAdbStateTest {
    @Test fun managedOffNeedsAVerifiedHoldWithNoRecoveryReopen() {
        assertTrue(LocalAdbState(managed = true, recoveryHold = false).managedOff)
        assertFalse(LocalAdbState(managed = false, recoveryHold = false).managedOff)
        assertFalse(LocalAdbState(managed = true, recoveryHold = true).managedOff)
        assertFalse(LocalAdbState(managed = true, recoveryHold = false, securityUnverified = true).managedOff)
    }
}
