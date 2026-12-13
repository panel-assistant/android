package io.panelassistant.android.control

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DataDeviceProfile
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileBackup
import io.panelassistant.android.device.profile.ProfileBackupRestoreOutcome
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.ResolvedProfile
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.ZigbeeReadFixture
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The NSPanel Pro Gen2 relays switch mains loads, so they are offered only on the Gen2's own identity.
 * Each case resolves the shipped profiles from Android identity facts, then asks the relay controller
 * built from the chosen profile what it offers, against a helper that reports four `st_relay` nodes
 * (the first-generation 120P shows four with no relay behind them).
 */
class NspanelProGen2RelayTest {

    @Test fun firstGenerationIdentitiesGetNoRelay() {
        // ro.product.device px30_evb is what every first-generation 86P and 120P update package requires.
        val firstGeneration = listOf(
            DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_1.5.5"),
            DeviceFacts("px30_evb", "px30_evb", "NSPanel120P_3.7.1"),
            DeviceFacts("px30_evb", "px30_evb", "s6_android_2.9.9"),
            DeviceFacts("px30_evb", "px30_evb", ""),
            DeviceFacts("PX30_EVB", "PX30_EVB", "NSPanel86P_4.9.5"),
        )
        for (facts in firstGeneration) {
            val resolved = resolve(facts)
            assertEquals("$facts", "nspanel-pro", resolved.profile.id)
            assertTrue("$facts: ${resolved.issues}", resolved.issues.none { it.message.contains("Ambiguous") })
            val root = FakeRootShell()
            val relay = RelayController(resolved.profile, root, fourNodeHelper().client)
            assertEquals("$facts", 0, relay.count())
            assertFalse(relay.set(1, true))
            assertTrue(root.ran.isEmpty())
        }
    }

    @Test fun secondGenerationIdentityGetsExactlyTwoRelays() {
        // ro.product.device PX30_Android11 is what every Gen2 update package requires. The product
        // version is unknown, so cases with none and with a first-generation-shaped one both count.
        val secondGeneration = listOf(
            DeviceFacts("unknown", "PX30_Android11", ""),
            DeviceFacts("PX30_Android11", "PX30_Android11", "NSPanel86P_4.9.0"),
            DeviceFacts("rk3326", "px30_android11", "unknown"),
        )
        for (facts in secondGeneration) {
            val resolved = resolve(facts)
            assertEquals("$facts", "nspanel-pro-gen2", resolved.profile.id)
            val root = FakeRootShell()
            val relay = RelayController(resolved.profile, root, fourNodeHelper().client)
            assertEquals("$facts", 2, relay.count())
            assertFalse(relay.set(3, true))
            assertTrue(root.ran.isEmpty())
            assertTrue(relay.set(2, true))
            assertEquals(1, root.ran.size)
            assertTrue(root.ran.single(), root.ran.single().contains("/sys/class/st_relay/relay2"))
        }
    }

    @Test fun gen2DirectWritableStRelayWorksOfflineAndPreservesModeAndCap() {
        val sysfs = scratchDirectory("gen2-direct-rw").toFile()
        try {
            val stRelay = File(sysfs, "st_relay").apply { mkdirs() }
            val relay1 = File(stRelay, "relay1").apply { writeText("0\n") }
            val relay2 = File(stRelay, "relay2").apply { writeText("1\n") }
            // Sparse or non-binary nodes above relay_count and power-on mode must neither block nor be modified.
            val relay4 = File(stRelay, "relay4").apply { writeText("invalid\n") }
            val mode = File(stRelay, "mode").apply { writeText("2,0\n") }
            val resolved = resolve(GEN2)
            assertEquals("nspanel-pro-gen2", resolved.profile.id)
            val root = FakeRootShell(available = false)
            val helper = fourNodeHelper().apply { missing = true }
            val relay = RelayController(
                profile = resolved.profile,
                root = root,
                daemon = helper.client,
                relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
            )
            assertEquals(2, relay.count())
            assertEquals(false, relay.read(1))
            assertEquals(true, relay.read(2))
            assertNull(relay.read(3))
            assertTrue(relay.set(1, true))
            assertEquals("1", relay1.readText())
            assertFalse(relay.set(3, true))
            assertFalse(relay.set(4, true))
            assertEquals("invalid\n", relay4.readText())
            assertEquals("2,0\n", mode.readText())
            assertTrue(root.ran.isEmpty())
            assertEquals(0, root.availabilityChecks)
            assertTrue(helper.bytes.isEmpty())
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun gen2ReadableOnlyStRelayWithoutHelperReadsDirectlyAndWritesViaSu() {
        val sysfs = scratchDirectory("gen2-read-su").toFile()
        try {
            val stRelay = File(sysfs, "st_relay").apply { mkdirs() }
            File(stRelay, "relay1").writeText("1\n")
            File(stRelay, "relay2").writeText("0\n")
            // A sparse node strictly above relay_count (relay4 without relay3) must not suppress relay1..2.
            val relay4 = File(stRelay, "relay4").apply { writeText("0\n") }
            val mode = File(stRelay, "mode").apply { writeText("2,2\n") }
            val resolved = resolve(GEN2)
            assertEquals("nspanel-pro-gen2", resolved.profile.id)
            assertTrue(resolved.profile.appCanSu)
            val root = FakeRootShell()
            val helper = fourNodeHelper().apply { missing = true }
            val relay = RelayController(
                profile = resolved.profile,
                root = root,
                daemon = helper.client,
                relayFile = { path ->
                    object : File(sysfs, path.removePrefix("/sys/class/")) {
                        override fun canWrite() = false
                    }
                },
            )
            assertEquals(2, relay.count())
            assertEquals(true, relay.read(1))
            assertEquals(false, relay.read(2))
            // Passive discovery and state reads must never spawn su.
            assertTrue(root.ran.isEmpty())
            assertTrue(root.outputRan.isEmpty())
            assertEquals(0, root.availabilityChecks)
            assertTrue(relay.set(2, true))
            assertEquals(listOf("printf '%s' '1' > /sys/class/st_relay/relay2"), root.ran)
            assertFalse(relay.set(3, true))
            assertFalse(relay.set(4, true))
            assertEquals(1, root.ran.size)
            assertEquals("0\n", relay4.readText())
            assertEquals("2,2\n", mode.readText())
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun gen2ExcessContiguousNodesAboveCapStillExposeBothRelaysForBothPermissionPaths() {
        for (writable in listOf(true, false)) {
            val sysfs = scratchDirectory("gen2-excess-$writable").toFile()
            try {
                val stRelay = File(sysfs, "st_relay").apply { mkdirs() }
                (1..17).forEach { File(stRelay, "relay$it").writeText(if (it == 2) "1\n" else "0\n") }
                val mode = File(stRelay, "mode").apply { writeText("2,0\n") }
                val resolved = resolve(GEN2)
                assertEquals("nspanel-pro-gen2", resolved.profile.id)
                val root = FakeRootShell()
                val helper = fourNodeHelper().apply { missing = true }
                val relay = RelayController(
                    profile = resolved.profile,
                    root = root,
                    daemon = helper.client,
                    relayFile = { path ->
                        object : File(sysfs, path.removePrefix("/sys/class/")) {
                            override fun canWrite() = writable && super.canWrite()
                        }
                    },
                )
                assertEquals("writable=$writable", 2, relay.count())
                assertEquals("writable=$writable", false, relay.read(1))
                assertEquals("writable=$writable", true, relay.read(2))
                assertNull("writable=$writable", relay.read(3))
                assertTrue("writable=$writable", root.ran.isEmpty())
                assertEquals("writable=$writable", 0, root.availabilityChecks)
                assertTrue("writable=$writable", relay.set(1, true))
                assertFalse("writable=$writable", relay.set(3, true))
                if (writable) {
                    assertEquals("1", File(stRelay, "relay1").readText())
                    assertTrue(root.ran.isEmpty())
                } else {
                    assertEquals(listOf("printf '%s' '1' > /sys/class/st_relay/relay1"), root.ran)
                }
                assertEquals("2,0\n", mode.readText())
            } finally {
                sysfs.deleteRecursively()
            }
        }
    }

    @Test fun genericPx30EvbMatchesGen1WithoutOverridingExactS9eOrGen2Identity() {
        assertEquals("s9e", resolve(DeviceFacts("unknown", "px30_evb", "s9_android_1.1.0")).profile.id)
        assertEquals("nspanel-pro", resolve(DeviceFacts("unknown", "px30_evb", "")).profile.id)
        assertEquals("nspanel-pro", resolve(DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12")).profile.id)
        assertEquals("nspanel-pro", resolve(DeviceFacts("px30_evb", "px30_evb", "NSPanel120P_4.0.12")).profile.id)
        assertEquals("nspanel-pro-gen2", resolve(DeviceFacts("px30_evb", "PX30_Android11", "NSPanel86P_4.9.0")).profile.id)
    }

    @Test fun nearMissDevicesStayOffTheGen2Profile() {
        for (device in listOf("px30_android11_x", "px30_android1", "px30_android12", "rk3326_r")) {
            val resolved = resolve(DeviceFacts("unknown", device, ""))
            assertFalse(device, resolved.profile.id == "nspanel-pro-gen2")
            assertEquals(device, 0, RelayController(resolved.profile, FakeRootShell(), fourNodeHelper().client).count())
        }
    }

    @Test fun exportedGen2ProfileKeepsItsRelayCount() {
        // Export and managed delivery re-serialise the profile; a dropped count would lift the cap.
        val shipped = BundledProfileFixtures.bundledById.getValue("nspanel-pro-gen2").document
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(shipped)).document)
        assertEquals(shipped, reparsed)
        val profile = DataDeviceProfile(document = reparsed, productVersion = "", revision = "exported", trustedBundledContent = false)
        assertEquals(2, RelayController(profile, FakeRootShell(), fourNodeHelper().client).count())
    }

    // An owner's pin and a restored backup bypass automatic matching, so both refuse the Gen2 profile (and its
    // relays) on a first-generation panel and accept it on a Gen2.
    @Test fun gen2PinIsRefusedOnFirstGenerationAndAcceptedOnGen2() {
        for ((facts, accepted) in listOf(FIRST_GENERATION to false, GEN2 to true)) withRegistry(facts) { registry ->
            val selected = registry.select(ProfileSelection.Pinned(gen2Ref()), registry.status().catalogRevision)
            if (accepted) {
                assertTrue("$facts $selected", selected is ProfileMutation.Success)
                assertEquals(ProfileSelection.Pinned(gen2Ref()), registry.status().selection)
            } else {
                assertTrue("$facts $selected", selected is ProfileMutation.Rejected)
                assertTrue("$facts", (selected as ProfileMutation.Rejected).issues.any { it.path == "selection.match" })
                assertEquals(ProfileSelection.Auto, registry.status().selection)
                assertEquals("nspanel-pro", registry.resolveForStartup().profile.id)
            }
        }
    }

    @Test fun restoredGen2PinIsRefusedOnFirstGenerationAndAcceptedOnGen2() {
        val backup = ProfileBackup(
            revisions = emptyList(),
            selection = ProfileSelection.Pinned(gen2Ref()),
            active = gen2Ref(),
            lastKnownGood = ProfileSelection.Pinned(gen2Ref()),
        )
        for ((facts, accepted) in listOf(FIRST_GENERATION to false, GEN2 to true)) withRegistry(facts) { registry ->
            val plan = registry.planBackupRestore(backup)
            val result = registry.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals("$facts ${plan.issues}", accepted, plan.valid)
            if (accepted) {
                assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, result.outcome)
                assertTrue(result.selectionStaged)
                assertEquals(ProfileSelection.Pinned(gen2Ref()), registry.status().selection)
            } else {
                assertTrue("$facts", plan.issues.any { it.path == "profiles.selection" && it.presentation?.code == "activation-device-mismatch" })
                assertEquals(ProfileBackupRestoreOutcome.REJECTED, result.outcome)
                assertFalse(result.selectionStaged)
                assertEquals(ProfileSelection.Auto, registry.status().selection)
            }
        }
    }

    private fun gen2Ref() = BundledProfileFixtures.bundledById.getValue("nspanel-pro-gen2").let { ProfileRef(it.document.id, it.rawSha256) }

    private fun fourNodeHelper() = ZigbeeReadFixture().apply {
        version = "HELPER version=1.12.0 proto=1.12"
        replies["RELAYREAD ST_RELAY COUNT"] = "RELAYREAD ST_RELAY COUNT=4\n".toByteArray()
        replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=4\n".toByteArray()
        replies["RELAYREAD RELAY COUNT"] = "RELAYREAD RELAY COUNT=4\n".toByteArray()
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile = withRegistry(facts) { it.resolveForStartup() }

    private fun <T> withRegistry(facts: DeviceFacts, body: (RuntimeProfileRegistry) -> T): T {
        val filesDir = scratchDirectory("gen2-relay").toFile()
        return try {
            body(RuntimeProfileRegistry(
                filesDir = filesDir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ))
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private companion object {
        // ro.product.device as each generation's update packages require it.
        val FIRST_GENERATION = DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_1.5.5")
        val GEN2 = DeviceFacts("unknown", "PX30_Android11", "")
    }

    private class MemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
            return true
        }
    }
}
