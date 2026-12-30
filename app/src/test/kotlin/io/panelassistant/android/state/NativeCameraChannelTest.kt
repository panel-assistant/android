package io.panelassistant.android.state

import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.util.SuccessStickyProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Camera enumeration through the production state core and the native hello's descriptor/unsupported offer. */
internal class NativeCameraChannelTest : PanelRuntimeRig() {
    @Test fun anUnsettledProbeKeepsTheCameraUntilEnumerationSettlesAbsent() {
        var now = 0L
        var enumerated: Boolean? = null
        val probe = SuccessStickyProbe(probe = { enumerated }, nowMs = { now })
        val rig = rig(cameraAvailability = probe::get)
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            assertCameraOffered(native, true)
            enumerated = false
            now = 1_000L
            assertCameraOffered(native, false)
            // A settled empty enumeration is sticky, even if a later service read would disagree.
            enumerated = true
            now = 2_000L
            assertCameraOffered(native, false)
        } finally {
            rig.close()
        }
    }

    @Test fun aFailingProbeKeepsTheCameraAcrossBackoffAndRetry() {
        var now = 0L
        var probes = 0
        val probe = SuccessStickyProbe<Boolean>(probe = { probes++; error("camera service starting") }, nowMs = { now })
        val rig = rig(cameraAvailability = probe::get)
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            assertCameraOffered(native, true)
            now = 999L
            assertCameraOffered(native, true)
            assertEquals(1, probes)
            now = 1_000L
            assertCameraOffered(native, true)
            assertEquals(2, probes)
        } finally {
            rig.close()
        }
    }

    @Test fun anUnsettledProbeKeepsTheCameraWhenEnumerationSettlesPresent() {
        var now = 0L
        var enumerated: Boolean? = null
        val probe = SuccessStickyProbe(probe = { enumerated }, nowMs = { now })
        val rig = rig(cameraAvailability = probe::get)
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            assertCameraOffered(native, true)
            enumerated = true
            now = 1_000L
            assertCameraOffered(native, true)
            enumerated = false
            now = 2_000L
            assertCameraOffered(native, true)
        } finally {
            rig.close()
        }
    }

    /** Described only once it is settled, so a panel with a camera never gets a second one and then loses it. */
    @Test fun soundWithoutAPictureIsDescribedOnlyOnceThePanelIsKnownToHaveNoCamera() {
        var offered: Boolean? = null
        val rig = rig(offersSound = { offered })
        try {
            val native = PanelAssistantStateReporter(log = {})
            rig.core.addStateSink(native.bindShape(rig.core::nativeChannelShape))
            fun described() = native.offer().descriptors.singleOrNull { it.channel == "intercom" }?.platform
            assertEquals("while Android has not answered", null, described())
            offered = false
            assertEquals("with a camera, or without a speaker", null, described())
            assertTrue("intercom" in native.offer().unsupported)
            offered = true
            assertEquals("camera", described())
            assertTrue(kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } })
            native.open(native.offer().descriptors, unknownGranted = true)
            val reports = generateSequence { native.next(1, "session", 0) }.take(1).single()
            assertTrue("a value, so the entity is available: $reports", reports.contains("\"channel\":\"intercom\"") && reports.contains("\"value\":true"))
        } finally {
            rig.close()
        }
    }

    private fun assertCameraOffered(native: PanelAssistantStateReporter, offered: Boolean) {
        val offer = native.offer()
        assertEquals("camera descriptor in hello", offered, offer.descriptors.any { it.channel == "camera_enabled" })
        assertEquals("only settled absence is explicitly unsupported", !offered, "camera_enabled" in offer.unsupported)
        if (offered) assertEquals("camera", offer.descriptors.single { it.channel == "camera_enabled" }.platform)
        assertTrue("unrelated screen channel stays described", offer.descriptors.any { it.channel == "screen" })
        assertFalse("screen is not withdrawn", "screen" in offer.unsupported)
    }
}
