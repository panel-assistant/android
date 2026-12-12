package io.panelassistant.android.panelassistant

import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.CompanionDataOperationGate
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant: on a Companion-rendered panel, every `navigate` command the dispatcher answers Applied has
 * handed its target deep link to Android, and the reported path (`lastNavigate`) changes only then. A
 * repeated target is no exception: the page may have moved by touch since, so the panel sends the target
 * again rather than reloading Companion, which force-stops it and reopens the configured home instead.
 *
 * Driven through the HA-facing production dispatcher with real Companion routing over a fake helper and a
 * recording platform start. Each row is one unattended way the second command can arrive.
 */
internal class CompanionRepeatedNavigateTest : PanelRuntimeRig() {
    private data class Case(
        val name: String,
        val home: String,
        /** The helper's answer to a Companion reload, had the panel asked for one. */
        val reloadReply: String = "OK",
        /** A Companion data operation (backup or restore) owns Companion while the second command runs. */
        val dataOperationDuringSecond: Boolean = false,
    )

    private val pkg = "io.homeassistant.companion.android.minimal"
    private val target = "/lovelace/a"
    private val deepLink = "$pkg:homeassistant://navigate$target"

    @Test(timeout = 120_000)
    fun aRepeatedNavigateSendsItsTargetAgainAndAnswersTruthfully() {
        val cases = listOf(
            Case("home differs from the target", home = "/lovelace/home"),
            Case("home is the target", home = target),
            Case("no explicit home route", home = ""),
            Case("the helper would refuse a reload", home = "/lovelace/home", reloadReply = "BUSY"),
            Case("a Companion data operation is running", home = "/lovelace/home", dataOperationDuringSecond = true),
        )
        for (case in cases) {
            val starts = mutableListOf<String>()
            val homeReturns = mutableListOf<String>()
            val daemon = FakeDaemon(replies = mapOf("RELOAD $pkg" to case.reloadReply))
            val rig = rig(
                navigateStarts = starts,
                companionHomeReturns = homeReturns,
                systemDaemon = daemon,
                rebootSucceeds = false,
                configure = {
                    it.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), pkg)
                    it.setRaw(requireNotNull(SettingsRegistry.spec("home_dashboard")), case.home)
                },
            )
            try {
                rig.start()
                assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(rig, "navigate", target))
                assertEquals(case.name, listOf(deepLink), starts)
                // The owner then taps to another view inside Companion; nothing tells the panel.

                val lease = if (case.dataOperationDuringSecond) CompanionDataOperationGate.acquire(pkg) else null
                val second = try {
                    submitNative(rig, "navigate", target)
                } finally {
                    lease?.close()
                }

                assertTrue(case.name, daemon.sent.none { it.startsWith("RELOAD") })
                assertEquals(case.name, emptyList<String>(), homeReturns)
                if (case.dataOperationDuringSecond) {
                    assertTrue("${case.name}: nothing reached Companion, so not Applied", second is PanelAssistantCommandResult.Failed)
                    assertEquals(case.name, listOf(deepLink), starts)
                } else {
                    assertEquals(case.name, PanelAssistantCommandResult.Applied, second)
                    assertEquals(case.name, listOf(deepLink, deepLink), starts)
                }
                assertEquals(case.name, target, rig.config.lastNavigate)
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun theSelectedCompanionBuildTakesTheLinkWhateverItsHome() {
        val full = "io.homeassistant.companion.android"
        for (home in listOf("", "/lovelace/home")) {
            val starts = mutableListOf<String>()
            val rig = rig(
                navigateStarts = starts,
                rebootSucceeds = false,
                // Both builds installed; the owner picked the full one.
                systemEnv = io.panelassistant.android.control.FakeSystemEnv(installed = setOf(pkg, full)),
                configure = {
                    it.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), full)
                    it.setRaw(requireNotNull(SettingsRegistry.spec("home_dashboard")), home)
                },
            )
            try {
                rig.start()
                assertEquals("home '$home'", PanelAssistantCommandResult.Applied, submitNative(rig, "navigate", target))
                assertEquals("home '$home'", PanelAssistantCommandResult.Applied, submitNative(rig, "navigate", target))
                val link = "$full:homeassistant://navigate$target"
                assertEquals("home '$home'", listOf(link, link), starts)
            } finally {
                rig.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun aTargetWithNoPathIsNotReportedOrRecorded() {
        val starts = mutableListOf<String>()
        val rig = rig(
            navigateStarts = starts,
            rebootSucceeds = false,
            configure = {
                it.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), pkg)
                it.setRaw(requireNotNull(SettingsRegistry.spec("home_dashboard")), "/lovelace/home")
            },
        )
        try {
            rig.start()
            for (wire in listOf("", "   ", "\"\"")) {
                val result = submitNative(rig, "navigate", CommandValue.Text(wire))
                assertTrue("'$wire' opens nothing, so not Applied: $result", result == PanelAssistantCommandResult.Refused("invalid_value"))
            }
            assertEquals(emptyList<String>(), starts)
            assertEquals("", rig.config.lastNavigate)
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 60_000)
    fun aNavigateNothingCouldDeliverIsNotReportedOrRecorded() {
        val starts = mutableListOf<String>()
        val rig = rig(
            navigateStarts = starts,
            rebootSucceeds = false,
            configure = {
                it.setRaw(requireNotNull(SettingsRegistry.spec("dashboard_package")), pkg)
                it.setRaw(requireNotNull(SettingsRegistry.spec("home_dashboard")), "/lovelace/home")
            },
        )
        val lease = requireNotNull(CompanionDataOperationGate.acquire(pkg))
        try {
            rig.start()
            val result = submitNative(rig, "navigate", target)
            assertTrue("suppressed by the data operation, so not Applied", result is PanelAssistantCommandResult.Failed)
            assertEquals(emptyList<String>(), starts)
            assertEquals("", rig.config.lastNavigate)
        } finally {
            lease.close()
            rig.close()
        }
    }
}
