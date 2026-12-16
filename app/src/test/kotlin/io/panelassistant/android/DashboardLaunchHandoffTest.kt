package io.panelassistant.android

import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Test

/** Run the injected script with separate frame objects and deliver mutations only to observed roots. */
class DashboardLaunchHandoffTest {
    private fun runPage(scenario: String) { launchPage(scenario) }

    @Test fun absentLaunchMarkerDoesNotAuthorizeReveal() = runPage("""
        commit();
        mutate(document);
        assert.deepEqual(messages, []);
        ready();
        ready();
        assert.deepEqual(messages, [loaded]);
    """)

    @Test fun earlyLoadedBelongsToTheFirstCommitOnly() = runPage("""
        ready();
        assert.deepEqual(messages, []);
        commit();
        ${DashboardLaunchHandoff.commit(42, true)}
        assert.deepEqual(messages, [loaded]);
    """)

    @Test fun lateRetryInsideTheExistingInitPagesShadowRootUncoversRecovery() = runPage("""
        commit();
        let button;
        const shadowRoot = {querySelector: name => name === 'ha-button' && button};
        init = {shadowRoot};
        box = {childElementCount: 1, querySelector: name => name === 'ha-init-page' && init};
        mutate(document);
        assert.deepEqual(messages, []);
        init.error = true;
        button = {};
        mutate(shadowRoot);
        assert.deepEqual(messages, [recovery]);
        assert.equal(roots.size, 0);
        ready();
        assert.deepEqual(messages, [recovery, loaded]);
    """)

    @Test fun delayedBootstrapErrorIsAnExplicitRecoveryExit() = runPage("""
        commit();
        box = {childElementCount: 0, textContent: 'Failed to load', querySelector() {}};
        mutate(document);
        assert.deepEqual(messages, [recovery]);
    """)

    @Test fun leavingThePageStopsWatching() = runPage("""
        commit();
        events.dispatchEvent(new Event('pagehide'));
        assert.deepEqual(messages, []);
    """)
}

internal fun launchPage(scenario: String): String {
    Node.assumeAvailable()
    val result = Node.run(stdin = """
        const assert = require('node:assert/strict');
        const window = globalThis;
        window.top = window;
        const events = new EventTarget();
        window.addEventListener = events.addEventListener.bind(events);
        window.removeEventListener = events.removeEventListener.bind(events);
        window.externalAppV2 = new EventTarget();
        const messages = [];
        window.haPaneldV2 = {postMessage: data => messages.push(JSON.parse(data))};
        const ready = () => externalAppV2.dispatchEvent(
          Object.assign(new Event('message'), {data: '${DashboardLaunchHandoff.LOADED}'}));
        const roots = new Map();
        class MutationObserver {
          constructor(fn) { this.fn = fn; }
          observe(node) { roots.set(node, this.fn); }
          disconnect() { roots.clear(); }
        }
        const mutate = node => { if (roots.has(node)) roots.get(node)(); };
        let init, box;
        const document = {querySelector() {}, getElementById: () => box};
        ${DashboardLaunchHandoff.start}
        function commit() { ${DashboardLaunchHandoff.commit(41, true)} }
        const loaded = {type: 'launchLoaded', epoch: '41'};
        const recovery = {type: 'launchRecovery', epoch: '41'};
        $scenario
        assert.equal(roots.size, 0);
    """.trimIndent())
    assertEquals(result.output, 0, result.exitCode)
    return result.output.trim()
}
