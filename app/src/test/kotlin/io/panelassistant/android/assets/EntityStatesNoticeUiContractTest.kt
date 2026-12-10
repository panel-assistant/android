package io.panelassistant.android.assets

import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Entities page names a failed `/api/states` that the scan read around. */
class EntityStatesNoticeUiContractTest {
    @Test fun `the entities page names the Home Assistant states failure`() {
        val fixture = TestSources.appFile("src/test/js/entity-states-notice-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity states notice cases passed"))
    }
}
