package io.panelassistant.android

import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.NetworkAdbDisableTransitionMarker
import io.panelassistant.android.control.SuBootHistory
import io.panelassistant.android.panelassistant.AdbLeaseCustody
import io.panelassistant.android.panelassistant.PanelAssistantRecoveryObservation
import io.panelassistant.android.util.guardDbBootNonce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BootIdentityTest {
    @get:Rule val temporary = TemporaryFolder()

    private val uuidA = "12345678-1234-1234-1234-1234567890ab"
    private val uuidB = "12345678-1234-1234-1234-1234567890ac"
    private val nonce = "a".repeat(64)
    private val builds = AdbController.ReplacementBuilds("1".repeat(64), "2".repeat(64))

    @Test fun `panel boot identity prefers direct kernel uuid without reading boot count`() {
        var bootCountCalls = 0
        val identity = panelBootIdentity(
            readDirect = { "$uuidA\n" },
            readBootCount = { bootCountCalls++; 9 },
        )
        assertEquals(uuidA, identity)
        assertEquals(0, bootCountCalls)
    }

    @Test fun `panel boot identity falls back to android boot count when proc is denied`() {
        assertEquals(
            "boot-count-1",
            panelBootIdentity(readDirect = { null }, readBootCount = { 1 }),
        )
        assertEquals(
            "boot-count-42",
            panelBootIdentity(readDirect = { "not-a-uuid" }, readBootCount = { 42 }),
        )
    }

    @Test fun `panel boot identity stays null when both proc and boot count are unavailable or non-positive`() {
        for (badCount in listOf(null, 0, -1, Int.MIN_VALUE)) {
            assertNull(
                "count=$badCount must stay unknown",
                panelBootIdentity(readDirect = { null }, readBootCount = { badCount }),
            )
        }
    }

    @Test fun `panel boot identity validation accepts only canonical uuid or positive boot count`() {
        assertTrue(isValidPanelBootIdentity(uuidA))
        assertTrue(isValidPanelBootIdentity("boot-count-1"))
        assertTrue(isValidPanelBootIdentity("boot-count-99999"))
        for (bad in listOf(
            "",
            " ",
            "boot-count-0",
            "boot-count-01",
            "boot-count--1",
            "boot-count-1 extra",
            "boot-count-1\n",
            uuidA.uppercase(),
            "$uuidA extra",
            "not-a-boot-id",
        )) {
            assertFalse("must reject '$bad'", isValidPanelBootIdentity(bad))
        }
    }

    @Test fun `kernel boot identity falls back from direct to root then helper without skipping ahead`() {
        var rootCalls = 0
        var helperCalls = 0
        assertEquals(
            uuidA,
            readKernelBootIdentity(
                readDirect = { "$uuidA\n" },
                readRoot = { rootCalls++; uuidB },
                readHelper = { helperCalls++; uuidB },
            ),
        )
        assertEquals(0, rootCalls)
        assertEquals(0, helperCalls)

        assertEquals(
            uuidA,
            readKernelBootIdentity(
                readDirect = { null },
                readRoot = { rootCalls++; "$uuidA\n" },
                readHelper = { helperCalls++; uuidB },
            ),
        )
        assertEquals(1, rootCalls)
        assertEquals(0, helperCalls)

        assertEquals(
            uuidB,
            readKernelBootIdentity(
                readDirect = { null },
                readRoot = { rootCalls++; null },
                readHelper = { helperCalls++; uuidB },
            ),
        )
        assertEquals(2, rootCalls)
        assertEquals(1, helperCalls)

        assertNull(
            readKernelBootIdentity(
                readDirect = { null },
                readRoot = { "Permission denied" },
                readHelper = { "not-a-uuid" },
            ),
        )
    }

    @Test fun `su boot history persists and isolates boot count identities and refuses unknown`() {
        val dir = temporary.newFolder("su-boot-count")
        val first = SuBootHistory(dir) { "boot-count-7" }
        assertFalse(first.answeredThisBoot)
        first.recordAnswer()
        assertTrue(first.answeredThisBoot)

        assertTrue("same boot count survives restart", SuBootHistory(dir) { "boot-count-7" }.answeredThisBoot)
        assertFalse("next boot count does not inherit", SuBootHistory(dir) { "boot-count-8" }.answeredThisBoot)
        assertFalse("prefix-matching boot count does not match", SuBootHistory(dir) { "boot-count-70" }.answeredThisBoot)
        assertFalse("unknown boot refuses", SuBootHistory(dir) { null }.answeredThisBoot)
        assertFalse("zero boot count refuses", SuBootHistory(dir) { "boot-count-0" }.answeredThisBoot)
    }

    @Test fun `adb lease custody remembers and isolates boot count identities and refuses unknown`() {
        val dir = temporary.newFolder("adb-lease-boot-count")
        val unknown = AdbLeaseCustody(dir) { null }
        unknown.remember(nonce)
        assertNull(unknown.read())

        val invalid = AdbLeaseCustody(dir) { "boot-count-0" }
        invalid.remember(nonce)
        assertNull(invalid.read())

        val boot7 = AdbLeaseCustody(dir) { "boot-count-7" }
        boot7.remember(nonce)
        assertEquals(nonce, AdbLeaseCustody(dir) { "boot-count-7" }.read())
        assertNull(AdbLeaseCustody(dir) { "boot-count-8" }.read())
        assertNull(AdbLeaseCustody(dir) { null }.read())
    }

    @Test fun `adb controller scopes helper replacement by boot count and refuses unknown`() {
        val config = Config(fakePreferences().instance)
        val marker = NetworkAdbDisableTransitionMarker(temporary.newFile("disable-marker"))
        fun controller(boot: String?) = AdbController(
            config = config,
            disableMarker = marker,
            root = FakeRootShell(),
            daemon = FakeDaemon(),
            bootIdentity = { boot },
        )

        assertNull("unknown boot refuses replacement", controller(null).beforeReplacement(builds, preservesAdb = true))
        assertNull("invalid boot refuses replacement", controller("boot-count-0").beforeReplacement(builds, preservesAdb = true))

        val attempt = controller("boot-count-7").beforeReplacement(builds, preservesAdb = true)
        assertNotNull(attempt)
        assertEquals(builds, controller("boot-count-7").pendingReplacement())
        assertNull("next boot ignores prior replacement", controller("boot-count-8").pendingReplacement())
        assertFalse("unknown boot refuses cancel", controller(null).cancelReplacement(builds, attempt!!))
        assertTrue(controller("boot-count-7").cancelReplacement(builds, attempt))
        assertNull(controller("boot-count-7").pendingReplacement())
    }

    @Test fun `guard boot nonce and recovery observation use kernel fallback and refuse unknown`() {
        val fromFallback = readKernelBootIdentity(
            readDirect = { null },
            readRoot = { null },
            readHelper = { uuidA },
        )
        assertEquals(guardDbBootNonce { uuidA }, guardDbBootNonce { fromFallback })
        assertNull(guardDbBootNonce { null })

        val observed = PanelAssistantRecoveryObservation.observe(
            bootId = { fromFallback },
            uptime = { "12.34" },
            home = { "io.panelassistant.android/.DashboardActivity" },
        )
        assertEquals(uuidA, observed?.getString("boot_id"))
        assertNull(
            PanelAssistantRecoveryObservation.observe(
                bootId = { null },
                uptime = { "12.34" },
                home = { "io.panelassistant.android/.DashboardActivity" },
            ),
        )
    }

    @Test fun `live setting authority stalls across distinct boot count boots and stays unstalled when unknown`() {
        val values = linkedMapOf<String, LiveSettingAuthority.Pending>()
        val journal = object : LiveSettingAuthority.Journal {
            override fun load(): Map<String, LiveSettingAuthority.Pending> = values.toMap()
            override fun put(key: String, value: LiveSettingAuthority.Pending): Boolean { values[key] = value; return true }
            override fun remove(key: String): Boolean { values.remove(key); return true }
        }
        val key = "silence_boot_chime"
        LiveSettingAuthority(setOf(key), journal, bootIdentity = { null }).apply {
            applyOrQueueOutcome(key, "true", "false") { _, _, _ -> LiveSettingApplyResult.UNAVAILABLE }
            assertEquals(emptySet<String>(), pendingStalledSnapshot())
        }
        LiveSettingAuthority(setOf(key), journal, bootIdentity = { "boot-count-7" }).apply {
            replay { _, _, _ -> LiveSettingApplyResult.UNAVAILABLE }
            assertEquals(emptySet<String>(), pendingStalledSnapshot())
        }
        LiveSettingAuthority(setOf(key), journal, bootIdentity = { "boot-count-8" }).apply {
            replay { _, _, _ -> LiveSettingApplyResult.UNAVAILABLE }
            assertEquals(setOf(key), pendingStalledSnapshot())
        }
    }
}
