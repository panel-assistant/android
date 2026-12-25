package io.panelassistant.android.state

import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Companion's update channel through the real state core: offered only while a Companion is installed. */
internal class NativeCompanionChannelTest : PanelRuntimeRig() {
    private val absent = updateSources().copy(companionMinimalVersion = null, companionFullVersion = null)

    @Test fun readingTheShapeDoesNotLookTheCompanionUpAgain() = withRig { rig ->
        observe(rig)
        val reads = rig.updateSourceReads.get()
        repeat(20) { assertCompanion(rig, served = true) }
        assertEquals(reads, rig.updateSourceReads.get())
    }

    @Test fun theShapeFollowsTheCompanionBeingRemovedAndInstalled() = withRig { rig ->
        observe(rig)
        assertCompanion(rig, served = true)
        rig.updateSources.set(absent)
        observe(rig)
        assertCompanion(rig, served = false)
        rig.updateSources.set(updateSources())
        observe(rig)
        assertCompanion(rig, served = true)
    }

    @Test fun aFailedLookupIsNotKeptAsAnAnswer() = withRig { rig ->
        rig.updateSources.set(absent.copy(companionPresenceUnknown = true))
        observe(rig)
        assertCompanion(rig, served = true)
        rig.updateSources.set(absent)
        assertCompanion(rig, served = false)
    }

    private fun withRig(test: (Rig) -> Unit) {
        val rig = rig()
        try { test(rig) } finally { rig.close() }
    }

    private fun observe(rig: Rig) {
        rig.core.publishSoftwareUpdates()
        drainStatePump()
    }

    private fun assertCompanion(rig: Rig, served: Boolean) {
        val shape = rig.core.nativeChannelShape()
        if (served) {
            assertTrue("served", "update_companion" in shape.served)
            assertFalse("not unsupported", "update_companion" in shape.unsupported)
        } else {
            assertFalse("not served", "update_companion" in shape.served)
            assertTrue("unsupported", "update_companion" in shape.unsupported)
        }
    }
}
