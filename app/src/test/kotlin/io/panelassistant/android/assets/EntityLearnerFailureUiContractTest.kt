package io.panelassistant.android.assets

import io.panelassistant.android.testsupport.Node
import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityLearnerFailureUiContractTest {
    @Test fun `learner failure message reaches the status, list and scan result`() {
        val fixture = TestSources.appFile("src/test/js/entity-learner-failure-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity learner failure cases passed"))
    }

    @Test fun `a refused panel socket is not reopened faster than the transport backoff`() {
        val fixture = TestSources.appFile("src/test/js/entity-socket-outage-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity socket outage cases passed"))
    }

    @Test fun `a list that alone fails after a healthy load names the failure and recovers`() {
        val fixture = TestSources.appFile("src/test/js/entity-list-refresh-failure-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity list refresh failure cases passed"))
    }

    @Test fun `a started scan keeps its status-read failure and is not called complete unseen`() {
        val fixture = TestSources.appFile("src/test/js/entity-scan-accepted-failure-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity accepted scan failure cases passed"))
    }

    @Test fun `a panel that answers a failed family after a refused reconnect is read without forcing reconnects`() {
        val fixture = TestSources.appFile("src/test/js/entity-socket-reconnect-failure-test.mjs")
        // Source-text reason: executes the shipped entities.js in a node behaviour fixture.
        val asset = TestSources.appFile("src/main/assets/entities.js")
        val (code, output) = Node.run(fixture.absolutePath, asset.absolutePath)

        assertEquals(output, 0, code)
        assertTrue(output, output.contains("entity socket reconnect failure cases passed"))
    }
}
