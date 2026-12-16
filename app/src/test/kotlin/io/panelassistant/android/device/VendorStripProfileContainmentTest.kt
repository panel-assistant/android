package io.panelassistant.android.device

import io.panelassistant.android.device.profile.BundledProfileFixtures
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retained vendor adoption profiles must preserve safe home hand-back behavior. */
class VendorStripProfileContainmentTest {

    private val profile = BundledProfileFixtures.profile("tpa10")

    @Test fun `the stock launcher is named by the profile`() {
        // Called out on its own because this is the package whose absence produces FallbackHome, and the
        // other adoption entries must not obscure its required presence.
        assertTrue(
            "tpa10.yaml must name the stock launcher so a tamed panel can be handed its home screen back",
            profile.tameVendorCandidates.any { it.pkg == "com.smartos.xinch.launcher" },
        )
    }

    @Test fun `launcher and systemui are never default tame picks`() {
        // The launcher and system UI are listed so a provisioner-tamed panel can be REPAIRED;
        // a `recommended` importance would offer to disable the panel's own home screen or system
        // UI from the vendor-packages picker.
        val candidates = profile.tameVendorCandidates
        assertTrue("the profile must offer vendor packages", candidates.isNotEmpty())
        val restoreOnly = setOf("com.smartos.xinch.launcher", "com.smartos.xinch.systemui")
        assertTrue(
            "TPA10 launcher and systemui must never be default tame picks",
            candidates.filter { it.pkg in restoreOnly }.none { it.defaultTame },
        )
    }
}
