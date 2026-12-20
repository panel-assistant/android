package io.panelassistant.android.control

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.os.SystemClock
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.PanelButtonKeys
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileDocument
import io.panelassistant.android.device.profile.ProfileIssueSeverity
import io.panelassistant.android.device.profile.ProfileMetadata
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileProximityCalibration
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.testProfileDocument
import io.panelassistant.android.hardware.GpioControl
import io.panelassistant.android.input.AccessibilityKeyRouter
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantReportResult
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.sensors.StkRawProximityReader
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.ZigbeeReadFixture
import kotlinx.coroutines.runBlocking
import java.io.File
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end caller-level verification for the Shelly Wall Display 7-SKU hardware matrix:
 * X1 (Stargate), X2 (Pegasus), XL/XLi (Blake), X2i (Jenna), X1i (Cally), U1 (Maverick), D1 (Dayna).
 */
internal class ShellySevenSkuMatrixTest : PanelRuntimeRig() {

    private fun resolveProfile(facts: DeviceFacts, coreVersion: String = BuildConfig.VERSION_NAME): DeviceProfile {
        val dir = scratchDirectory("shelly-7sku-resolve").toFile()
        val prefs = object : ProfilePreferences {
            private val map = mutableMapOf<String, Any?>()
            override fun getString(key: String, default: String) = map[key] as? String ?: default
            override fun getLong(key: String, default: Long) = map[key] as? Long ?: default
            override fun put(vararg values: Pair<String, Any?>): Boolean {
                values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
        }
        return try {
            RuntimeProfileRegistry(
                filesDir = dir,
                preferences = prefs,
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = coreVersion,
                clock = { 1_000L },
            ).resolveForStartup().profile
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun declaredReleaseVersionName(): String {
        val propsFile = listOf(File("version.properties"), File("app/version.properties"))
            .firstOrNull(File::isFile)
            ?: error("version.properties not found")
        val versionLine = propsFile.readLines().firstOrNull { it.startsWith("versionName=") }
            ?: error("versionName missing from ${propsFile.path}")
        return versionLine.substringAfter("versionName=").trim()
    }

    private fun wire() = ZigbeeReadFixture().apply { version = "HELPER version=1.12.0 proto=1.12" }

    @Test fun allSevenSkusResolveByCodenameAndSawdModelWithExactMatrixProperties() {
        data class ExpectedSku(
            val id: String,
            val codename: String,
            val sawdModel: String,
            val relayBase: String?,
            val relayCount: Int?,
            val relayPolarity: RelayPolarity,
            val minBrightness: Int,
            val proximityDeclared: Boolean?,
            val proximityTech: String?,
            val expectedProximityPolarity: String?, // "inverted" (near>clear), "normal" (near<clear), "keys" (1=near), null (absent)
            val buttonKeys: PanelButtonKeys,
        )

        val matrix = listOf(
            ExpectedSku("shelly-wall-display-x1", "Stargate", "SAWD-0A1XX10EU1", "/sys/devices/platform/leds", 1, RelayPolarity.NORMAL, 1, false, null, null, PanelButtonKeys.UNKNOWN),
            ExpectedSku("shelly-wall-display-x2", "Pegasus", "SAWD-2A1XX10EU1", "/sys/devices/platform/leds", 1, RelayPolarity.NORMAL, 1, null, "Infrared", "normal", PanelButtonKeys.UNKNOWN),
            ExpectedSku("shelly-wall-display-xl", "Blake", "SAWD-3A1XE10EU2", "/sys/class/strelay", 1, RelayPolarity.INVERTED, 1, null, "Radar", "keys", PanelButtonKeys.PROFILED),
            ExpectedSku("shelly-wall-display-x2i", "Jenna", "SAWD-5A1XX10EU0", "/sys/class/strelay", 2, RelayPolarity.NORMAL, 3, null, "Infrared", "inverted", PanelButtonKeys.NONE),
            ExpectedSku("shelly-wall-display-x1i", "Cally", "SAWD-6A1XX10EU0", "/sys/class/strelay", 2, RelayPolarity.NORMAL, 3, null, "Infrared", "inverted", PanelButtonKeys.UNKNOWN),
            ExpectedSku("shelly-wall-display-u1", "Maverick", "SAWD-4A1XE10US0", "/sys/class/strelay", 2, RelayPolarity.NORMAL, 5, null, "Infrared", "inverted", PanelButtonKeys.UNKNOWN),
            ExpectedSku("shelly-wall-display-d1", "Dayna", "SAWD-6A0XX0EU0", null, null, RelayPolarity.NORMAL, 3, null, "Infrared", "inverted", PanelButtonKeys.NONE),
        )

        val releaseVersion = declaredReleaseVersionName()
        for (sku in matrix) {
            val byCodename = resolveProfile(DeviceFacts(sku.codename, sku.codename, ""), coreVersion = releaseVersion)
            val bySawdDevice = resolveProfile(DeviceFacts("rk3326", sku.sawdModel, ""), coreVersion = releaseVersion)
            val bySawdModel = resolveProfile(DeviceFacts(sku.sawdModel, "rk3326", ""), coreVersion = releaseVersion)
            assertEquals("codename ${sku.codename} at release $releaseVersion", sku.id, byCodename.id)
            assertEquals("SAWD device ${sku.sawdModel} at release $releaseVersion", sku.id, bySawdDevice.id)
            assertEquals("SAWD model ${sku.sawdModel} at release $releaseVersion", sku.id, bySawdModel.id)

            assertEquals("${sku.id} relayBase", sku.relayBase, byCodename.relayBase)
            assertEquals("${sku.id} relayCount", sku.relayCount, byCodename.relayCount)
            assertEquals("${sku.id} relayPolarity", sku.relayPolarity, byCodename.relayPolarity)
            assertEquals("${sku.id} minBrightness", sku.minBrightness, byCodename.minBrightness)
            assertEquals("${sku.id} proximityDeclared", sku.proximityDeclared, byCodename.proximityDeclared)
            assertEquals("${sku.id} proximityTech", sku.proximityTech, byCodename.proximityTech)
            assertEquals("${sku.id} buttonKeys", sku.buttonKeys, byCodename.buttonKeys())
            assertEquals("${sku.id} suForm", io.panelassistant.android.device.SuForm.NONE, byCodename.suForm)
            assertFalse("${sku.id} appCanSu", byCodename.appCanSu)

            when (sku.expectedProximityPolarity) {
                null -> assertNull("${sku.id} must have no proximity calibration", byCodename.proximityCalibration)
                "normal" -> {
                    val cal = requireNotNull(byCodename.proximityCalibration) { "${sku.id} missing proximity calibration" }
                    assertEquals(1f, cal.clearRaw, 0f)
                    assertEquals(0f, cal.nearRaw, 0f)
                }
                "inverted", "keys" -> {
                    val cal = requireNotNull(byCodename.proximityCalibration) { "${sku.id} missing proximity calibration" }
                    assertEquals(0f, cal.clearRaw, 0f)
                    assertEquals(1f, cal.nearRaw, 0f)
                }
            }
        }
    }

    @Test fun blakeInvertedRelayThreadsPolarityThroughReadBackStartupRestoreAndHaEntity() {
        val sysfs = scratchDirectory("blake-inverted-relay").toFile()
        try {
            val strelay = File(sysfs, "strelay").apply { mkdirs() }
            // On Blake (XL), wire 1 = OFF and wire 0 = ON. Start physically OFF (1) and leave a phantom relay2.
            val relay1 = File(strelay, "relay1").apply { writeText("1\n") }
            val relay2 = File(strelay, "relay2").apply { writeText("0\n") }

            val profile = resolveProfile(DeviceFacts("Blake", "Blake", ""))
            assertEquals("shelly-wall-display-xl", profile.id)
            assertEquals(RelayPolarity.INVERTED, profile.relayPolarity)

            val root = FakeRootShell(available = false)
            val helper = wire().apply { missing = true }
            fun buildRelay() = RelayController(
                profile = profile,
                root = root,
                daemon = helper.client,
                relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
            )

            // 1) Startup / power-on read-back when physical node is 1 (OFF on Blake): HA entity reports OFF,
            //    never mutates the physical file, and relay2 above relay_count=1 is hidden.
            val controller = buildRelay()
            val rig = rig(relayController = controller)
            try {
                val native = PanelAssistantStateReporter(log = {}).also { rep ->
                    rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
                }
                rig.start()
                assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
                val descriptors = native.offer().descriptors
                val relay1Desc = descriptors.single { it.channel == "relay1" }
                assertEquals("switch", relay1Desc.platform)
                assertTrue("relay2 above relay_count=1 must not be offered", descriptors.none { it.channel == "relay2" })
                assertEquals(1, controller.count())
                assertEquals(false, controller.read(1))
                assertEquals(false, controller.get(1))
                assertNull(controller.read(2))

                val initialSync = fullSync(native)
                assertEquals("known", observation(initialSync, "relay1").getString("state"))
                assertEquals(false, observation(initialSync, "relay1").getBoolean("value"))
                assertEquals("1\n", relay1.readText())
                assertEquals("0\n", relay2.readText())

                // 2) HA switch turn_on writes "0" to sysfs and reads back true (ON) on the HA entity.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "relay1", CommandValue.Switch(true)))
                barrier(rig, "relay1")
                assertEquals("0", relay1.readText())
                assertEquals(true, controller.read(1))
                assertEquals(true, controller.get(1))
                rig.core.reconcile("relay1")
                val onDelta = JSONObject(requireNotNull(native.next(4, "native-session", 0L)))
                assertEquals("known", observation(onDelta, "relay1").getString("state"))
                assertEquals(true, observation(onDelta, "relay1").getBoolean("value"))
                native.onResult(PanelAssistantReportResult.Acknowledged(4, emptyMap()), 0L)

                // 3) Restart / power-on restore with physical node already "0" (ON): fresh controller & core
                //    preserve physical state and publish true (ON) to HA without writing to sysfs.
                val restartedController = buildRelay()
                val restartedRig = rig(relayController = restartedController)
                try {
                    val restartedNative = PanelAssistantStateReporter(log = {}).also { rep ->
                        restartedRig.core.addStateSink(rep.bindShape(restartedRig.core::nativeChannelShape))
                    }
                    restartedRig.start()
                    assertTrue(runBlocking { restartedRig.core.observeForNativeHello { true } })
                    assertEquals(true, restartedController.read(1))
                    val restartedSync = fullSync(restartedNative)
                    assertEquals("known", observation(restartedSync, "relay1").getString("state"))
                    assertEquals(true, observation(restartedSync, "relay1").getBoolean("value"))
                    assertEquals("0", relay1.readText())
                } finally {
                    restartedRig.close()
                }

                // 4) HA switch turn_off writes "1" to sysfs and reads back false (OFF) on the HA entity.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "relay1", CommandValue.Switch(false)))
                barrier(rig, "relay1")
                assertEquals("1", relay1.readText())
                assertEquals(false, controller.read(1))
                rig.core.reconcile("relay1")
                val offDelta = JSONObject(requireNotNull(native.next(5, "native-session", 0L)))
                assertEquals("known", observation(offDelta, "relay1").getString("state"))
                assertEquals(false, observation(offDelta, "relay1").getBoolean("value"))
                native.onResult(PanelAssistantReportResult.Acknowledged(5, emptyMap()), 0L)

                // 5) Unreadable/non-binary sysfs stays unknown (never inverted to ON).
                relay1.writeText("invalid\n")
                assertNull(controller.read(1))
                assertFalse(controller.get(1))
                rig.core.reconcile("relay1")
                val unknownDelta = JSONObject(requireNotNull(native.next(6, "native-session", 0L)))
                assertEquals("unavailable", observation(unknownDelta, "relay1").getString("state"))

                // Strict direct-only: zero helper or root traffic.
                assertTrue(root.ran.isEmpty())
                assertEquals(0, root.availabilityChecks)
                assertTrue(helper.bytes.isEmpty())
            } finally {
                rig.close()
            }
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun invertedPolarityAppliesAcrossHelperRootAndGpioControlRoutesAndDirectOnlyRetries() {
        // Privileged helper + su route with inverted polarity.
        val helper = wire().apply {
            replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=1\n".toByteArray()
            replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=1\n".toByteArray()
        }
        val root = FakeRootShell()
        val privileged = RelayController(
            fakeProfile(appCanSu = true, relayBase = "/sys/class/strelay", relayCount = 1, relayPolarity = RelayPolarity.INVERTED),
            root,
            helper.client,
        )
        assertEquals(1, privileged.count())
        assertEquals(false, privileged.read(1)) // wire 1 = logical OFF
        assertTrue(privileged.set(1, true)) // logical ON writes 0
        assertEquals(listOf("printf '%s' '0' > /sys/class/strelay/relay1"), root.ran)
        helper.replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=0\n".toByteArray()
        assertEquals(true, privileged.read(1)) // wire 0 = logical ON

        // GPIO control route with inverted polarity.
        val gpioState = mutableMapOf(4 to true) // wire high = logical OFF
        val gpio = object : GpioControl {
            override fun available() = true
            override fun read(gpio: Int): Boolean? = gpioState[gpio]
            override fun write(gpio: Int, on: Boolean): Boolean { gpioState[gpio] = on; return true }
        }
        val smt97Doc = BundledProfileFixtures.bundledById.getValue("zx-smt97").document
        val invertedGpioProfile = io.panelassistant.android.device.profile.DataDeviceProfile(
            document = smt97Doc.copy(hardware = smt97Doc.hardware.copy(relayPolarity = "inverted")),
            productVersion = "",
            revision = "test",
            trustedBundledContent = true,
        )
        val gpioRelay = RelayController(
            invertedGpioProfile,
            FakeRootShell(available = false),
            gpioControl = gpio,
            buildDevice = { "rk3566_t" },
            buildDisplay = { "ZX-SMT97-R128V1.2A-GG-9.7-J4.62-20250106" },
        )
        gpioState[5] = true
        assertEquals(2, gpioRelay.count())
        assertEquals(false, gpioRelay.read(1))
        assertTrue(gpioRelay.set(1, true))
        assertEquals(false, gpioState[4]) // wire low = logical ON
        assertEquals(true, gpioRelay.read(1))

        // Direct-only no-su profile (Blake): when POSIX mode bits allow write (canWrite == true)
        // but SELinux/kernfs denies the non-creating, non-truncating write-open probe, discovery
        // offers 0 relays, leaves node state unaltered, never calls helper/root, and retries cleanly.
        val sysfs = scratchDirectory("blake-direct-retry").toFile()
        try {
            var openDenied = true
            val strelay = File(sysfs, "strelay").apply { mkdirs() }
            val relay1 = File(strelay, "relay1").apply { writeText("1\n") }
            val liveHelper = wire().apply {
                replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=2\n".toByteArray()
                replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=0\n".toByteArray()
            }
            val liveRoot = FakeRootShell()
            val blake = resolveProfile(DeviceFacts("blake", "blake", ""))
            val direct = RelayController(
                profile = blake,
                root = liveRoot,
                daemon = liveHelper.client,
                relayFile = { path ->
                    object : File(sysfs, path.removePrefix("/sys/class/")) {
                        // Keep canRead()/canWrite() true while redirecting toPath() to a directory
                        // so Files.newOutputStream(WRITE) fails even as root (SELinux/kernfs denial).
                        override fun toPath(): java.nio.file.Path =
                            if (openDenied && name == "relay1") sysfs.toPath() else super.toPath()
                    }
                },
            )
            assertTrue("POSIX mode check alone must be true under SELinux-denial simulation", relay1.canWrite())
            assertEquals(0, direct.count())
            assertFalse(direct.set(1, true))
            assertNull(direct.read(1))
            assertEquals("write-open denial must not alter node state", "1\n", relay1.readText())
            assertTrue(liveHelper.bytes.isEmpty())
            assertTrue(liveRoot.ran.isEmpty())

            // Once write-open succeeds, discovery retries, preserves state without truncation, and inverts polarity.
            openDenied = false
            assertEquals(1, direct.count())
            assertEquals("discovery write-open probe must not alter or truncate node state", "1\n", relay1.readText())
            assertEquals(false, direct.read(1))
            assertTrue(direct.set(1, true))
            assertEquals("0", relay1.readText())
            assertEquals(true, direct.read(1))
            assertTrue(liveHelper.bytes.isEmpty())
            assertTrue(liveRoot.ran.isEmpty())
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun x2PegasusDrivesRedEnableAndX1StargateSupportsRedEnableOrStrelayFallback() {
        val sysfs = scratchDirectory("shelly-x1-x2-relays").toFile()
        try {
            val leds = File(sysfs, "leds").apply { mkdirs() }
            val red = File(leds, "red_enable").apply { writeText("0\n") }
            val green = File(leds, "green_enable").apply { writeText("0\n") }

            // X2 (Pegasus): normal polarity on /sys/devices/platform/leds/red_enable only.
            val x2 = resolveProfile(DeviceFacts("Pegasus", "Pegasus", ""))
            assertEquals("shelly-wall-display-x2", x2.id)
            val x2Relay = RelayController(
                x2, FakeRootShell(available = false), wire().apply { missing = true }.client,
                relayFile = { path -> File(sysfs, path.removePrefix("/sys/devices/platform/")) },
            )
            assertEquals(1, x2Relay.count())
            assertEquals(false, x2Relay.read(1))
            assertTrue(x2Relay.set(1, true))
            assertEquals("1\n", red.readText())
            assertEquals(true, x2Relay.read(1))
            assertEquals("0\n", green.readText())

            // X1 (Stargate): red_enable when present, or falls back to /sys/class/strelay/relay1.
            val x1 = resolveProfile(DeviceFacts("Stargate", "Stargate", ""))
            assertEquals("shelly-wall-display-x1", x1.id)
            val x1Red = RelayController(
                x1, FakeRootShell(available = false), wire().apply { missing = true }.client,
                relayFile = { path ->
                    File(sysfs, path.removePrefix("/sys/devices/platform/").removePrefix("/sys/class/"))
                },
            )
            assertEquals(1, x1Red.count())
            assertTrue(x1Red.set(1, false))
            assertEquals("0\n", red.readText())

            // Remove red_enable and provide strelay/relay1 -> X1 falls back to direct strelay/relay1.
            red.delete()
            val strelay = File(sysfs, "strelay").apply { mkdirs() }
            val r1 = File(strelay, "relay1").apply { writeText("0\n") }
            val x1Strelay = RelayController(
                x1, FakeRootShell(available = false), wire().apply { missing = true }.client,
                relayFile = { path ->
                    File(sysfs, path.removePrefix("/sys/devices/platform/").removePrefix("/sys/class/"))
                },
            )
            assertEquals(1, x1Strelay.count())
            assertTrue(x1Strelay.set(1, true))
            assertEquals("1", r1.readText())
            assertEquals(true, x1Strelay.read(1))
        } finally {
            sysfs.deleteRecursively()
        }
    }

    private class ShellyRedEnableFixture(
        private val sysfs: File,
        createRedEnable: Boolean = true,
        initialRed: String = "1\n",
        initialGreen: String = "0\n",
    ) {
        val leds: File = File(sysfs, "leds").apply { mkdirs() }
        val redEnable: File = File(leds, "red_enable").apply { if (createRedEnable) writeText(initialRed) }
        val greenEnable: File = File(leds, "green_enable").apply { writeText(initialGreen) }
        var openDenied: Boolean = false
        var readable: Boolean = true
        var writable: Boolean = true
        var redEnableLookups: Int = 0
            private set

        fun createStrelay(initial: String = "0\n"): File =
            File(File(sysfs, "strelay").apply { mkdirs() }, "relay1").apply { writeText(initial) }

        fun relayFile(path: String): File {
            val mapped = File(sysfs, path.removePrefix("/sys/devices/platform/").removePrefix("/sys/class/"))
            if (path != "/sys/devices/platform/leds/red_enable") return mapped
            redEnableLookups++
            return object : File(mapped.path) {
                override fun canRead(): Boolean = readable && super.canRead()
                override fun canWrite(): Boolean = writable && super.canWrite()
                // Redirect toPath() to a directory so Files.newOutputStream(WRITE) fails even as root
                // while keeping POSIX mode checks intact (SELinux/kernfs open denial).
                override fun toPath(): java.nio.file.Path = if (openDenied) sysfs.toPath() else super.toPath()
            }
        }
    }

    @Test fun x2RedEnableRetriesDiscoveryAfterAccessFailureThroughCountAndCommandCallers() {
        val sysfs = scratchDirectory("shelly-x2-red-enable-retry").toFile()
        try {
            val fixture = ShellyRedEnableFixture(sysfs, initialRed = "1\n", initialGreen = "0\n").apply {
                openDenied = true
            }
            val x2 = resolveProfile(DeviceFacts("Pegasus", "Pegasus", ""))
            assertEquals("shelly-wall-display-x2", x2.id)

            val root = FakeRootShell(available = true)
            val helper = wire().apply {
                replies["RELAYREAD STRELAY COUNT"] = "RELAYREAD STRELAY COUNT=2\n".toByteArray()
                replies["RELAYREAD STRELAY 1"] = "RELAYREAD STRELAY RELAY=1 VALUE=0\n".toByteArray()
            }
            val controller = RelayController(
                profile = x2,
                root = root,
                daemon = helper.client,
                relayFile = fixture::relayFile,
            )
            val rig = rig(relayController = controller, adbRoot = FakeRootShell(available = false))
            try {
                val native = PanelAssistantStateReporter(log = {}).also { rep ->
                    rig.core.addStateSink(rep.bindShape(rig.core::nativeChannelShape))
                }
                rig.start()

                // Phase 1: red_enable write-open denied while green_enable is fully accessible.
                assertTrue("POSIX mode allows read/write under SELinux-denial simulation", fixture.redEnable.canRead() && fixture.redEnable.canWrite())
                assertTrue(fixture.greenEnable.canRead() && fixture.greenEnable.canWrite())
                assertTrue(runBlocking { rig.core.observeForNativeHello { true } })
                assertTrue("no relay channel should be offered while red_enable is denied", native.offer().descriptors.none { it.channel.startsWith("relay") })
                assertEquals(0, controller.count())
                assertFalse(controller.available())
                assertNull(controller.read(1))
                assertEquals(
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    submitNative(rig, "relay1", CommandValue.Switch(false)),
                )
                val lookupsWhileDenied = fixture.redEnableLookups
                assertTrue("failed probes should have exercised red_enable more than once", lookupsWhileDenied >= 2)
                assertEquals("failed discovery must leave red_enable unchanged", "1\n", fixture.redEnable.readText())
                assertEquals("green_enable must remain untouched", "0\n", fixture.greenEnable.readText())
                assertTrue(root.ran.isEmpty())
                assertEquals(0, root.availabilityChecks)
                assertTrue(helper.bytes.isEmpty())

                // Phase 2: access recovers on the same RelayController instance; normal count caller discovers relay1.
                fixture.openDenied = false
                val recovered = rig.core.ensureCapabilityChannels(null)
                assertEquals(1, recovered.live.relays)
                assertEquals(1, recovered.possible.relays)
                assertTrue("relay1" in recovered.changedKeys())
                recovered.changedKeys().forEach(rig.core::reconcile)
                assertEquals(listOf("relay1"), native.offer().descriptors.map { it.channel }.filter { it.startsWith("relay") })
                assertEquals(1, controller.count())
                assertTrue(controller.available())
                assertEquals("recovery discovery must not alter or truncate red_enable", "1\n", fixture.redEnable.readText())
                assertEquals("green_enable must stay excluded and untouched", "0\n", fixture.greenEnable.readText())
                assertEquals(true, controller.read(1))
                assertNull(controller.read(2))

                val sync = fullSync(native)
                assertEquals("known", observation(sync, "relay1").getString("state"))
                assertEquals(true, observation(sync, "relay1").getBoolean("value"))
                assertEquals("1\n", fixture.redEnable.readText())

                // Normal command caller drives red_enable without truncating or touching green_enable.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "relay1", CommandValue.Switch(false)))
                barrier(rig, "relay1")
                assertEquals("0\n", fixture.redEnable.readText())
                assertEquals(false, controller.read(1))
                assertEquals("0\n", fixture.greenEnable.readText())

                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "relay1", CommandValue.Switch(true)))
                barrier(rig, "relay1")
                assertEquals("1\n", fixture.redEnable.readText())
                assertEquals(true, controller.read(1))
                assertEquals("0\n", fixture.greenEnable.readText())

                assertEquals(
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    submitNative(rig, "relay2", CommandValue.Switch(true)),
                )
                assertEquals("0\n", fixture.greenEnable.readText())
                assertTrue(root.ran.isEmpty())
                assertEquals(0, root.availabilityChecks)
                assertTrue(helper.bytes.isEmpty())
            } finally {
                rig.close()
            }

            // Phase 3: recovery triggered directly through the command caller without an intervening count() call.
            val cmdDir = File(sysfs, "cmd-first").apply { mkdirs() }
            val cmdFixture = ShellyRedEnableFixture(cmdDir, initialRed = "1\n", initialGreen = "0\n").apply {
                openDenied = true
            }
            val cmdRoot = FakeRootShell(available = true)
            val cmdHelper = wire()
            val cmdController = RelayController(x2, cmdRoot, cmdHelper.client, relayFile = cmdFixture::relayFile)
            val cmdRig = rig(relayController = cmdController, adbRoot = FakeRootShell(available = false))
            try {
                cmdRig.start()
                assertEquals(0, cmdRig.core.ensureCapabilityChannels(null).live.relays)
                assertEquals(
                    PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_HARDWARE_UNAVAILABLE),
                    submitNative(cmdRig, "relay1", CommandValue.Switch(false)),
                )
                assertEquals("1\n", cmdFixture.redEnable.readText())

                cmdFixture.openDenied = false
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(cmdRig, "relay1", CommandValue.Switch(false)))
                barrier(cmdRig, "relay1")
                assertEquals("0\n", cmdFixture.redEnable.readText())
                assertEquals("0\n", cmdFixture.greenEnable.readText())
                assertEquals(1, cmdController.count())
                assertEquals(false, cmdController.read(1))
                assertTrue(cmdRoot.ran.isEmpty())
                assertTrue(cmdHelper.bytes.isEmpty())
            } finally {
                cmdRig.close()
            }

            // Phase 4: POSIX readability / writability denial also retries cleanly on the same instance.
            for (denyRead in listOf(true, false)) {
                val permDir = File(sysfs, if (denyRead) "deny-read" else "deny-write").apply { mkdirs() }
                val permFixture = ShellyRedEnableFixture(permDir, initialRed = "1\n", initialGreen = "0\n").apply {
                    if (denyRead) readable = false else writable = false
                }
                val permRoot = FakeRootShell(available = true)
                val permHelper = wire()
                val permController = RelayController(x2, permRoot, permHelper.client, relayFile = permFixture::relayFile)
                assertEquals(0, permController.count())
                assertFalse(permController.set(1, false))
                assertEquals("1\n", permFixture.redEnable.readText())

                permFixture.readable = true
                permFixture.writable = true
                assertEquals(1, permController.count())
                assertEquals("1\n", permFixture.redEnable.readText())
                assertEquals(true, permController.read(1))
                assertTrue(permController.set(1, false))
                assertEquals("0\n", permFixture.redEnable.readText())
                assertEquals("0\n", permFixture.greenEnable.readText())
                assertTrue(permRoot.ran.isEmpty())
                assertTrue(permHelper.bytes.isEmpty())
            }
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun x2NonCreatingAbsenceAndX1FallbackOrderingWithRedEnableAccessFailure() {
        val sysfs = scratchDirectory("shelly-x2-absence-x1-order").toFile()
        try {
            // Absent red_enable on X2: probe never creates it, excludes green_enable, caches confirmed absence.
            val absentDir = File(sysfs, "x2-absent").apply { mkdirs() }
            val absentFixture = ShellyRedEnableFixture(absentDir, createRedEnable = false, initialGreen = "0\n")
            val x2 = resolveProfile(DeviceFacts("Pegasus", "Pegasus", ""))
            val absentRoot = FakeRootShell(available = true)
            val absentHelper = wire()
            val absentController = RelayController(x2, absentRoot, absentHelper.client, relayFile = absentFixture::relayFile)
            repeat(3) { assertEquals(0, absentController.count()) }
            assertFalse(absentController.set(1, true))
            assertFalse("probe must never create absent red_enable", absentFixture.redEnable.exists())
            assertEquals("0\n", absentFixture.greenEnable.readText())
            assertEquals("confirmed ENOENT should cache 0 without re-probing", 1, absentFixture.redEnableLookups)
            assertTrue(absentRoot.ran.isEmpty())
            assertTrue(absentHelper.bytes.isEmpty())

            val x1 = resolveProfile(DeviceFacts("Stargate", "Stargate", ""))
            assertEquals("shelly-wall-display-x1", x1.id)

            // X1 Case 1: both red_enable and strelay/relay1 accessible -> red_enable wins first, state unchanged on discovery.
            val bothDir = File(sysfs, "x1-both").apply { mkdirs() }
            val bothFixture = ShellyRedEnableFixture(bothDir, initialRed = "1\n", initialGreen = "0\n")
            val bothStrelay = bothFixture.createStrelay("0\n")
            val bothRoot = FakeRootShell(available = true)
            val bothHelper = wire()
            val bothController = RelayController(x1, bothRoot, bothHelper.client, relayFile = bothFixture::relayFile)
            assertEquals(1, bothController.count())
            assertEquals("1\n", bothFixture.redEnable.readText())
            assertEquals("0\n", bothStrelay.readText())
            assertEquals(true, bothController.read(1))
            assertTrue(bothController.set(1, false))
            assertEquals("0\n", bothFixture.redEnable.readText())
            assertEquals("0\n", bothStrelay.readText())
            assertTrue(bothRoot.ran.isEmpty())
            assertTrue(bothHelper.bytes.isEmpty())

            // X1 Case 2: red_enable access fails while strelay/relay1 is accessible -> falls back to strelay/relay1.
            val fallbackDir = File(sysfs, "x1-fallback").apply { mkdirs() }
            val fallbackFixture = ShellyRedEnableFixture(fallbackDir, initialRed = "1\n", initialGreen = "0\n").apply {
                openDenied = true
            }
            val fallbackStrelay = fallbackFixture.createStrelay("0\n")
            val fallbackRoot = FakeRootShell(available = true)
            val fallbackHelper = wire()
            val fallbackController = RelayController(x1, fallbackRoot, fallbackHelper.client, relayFile = fallbackFixture::relayFile)
            assertEquals(1, fallbackController.count())
            assertEquals("1\n", fallbackFixture.redEnable.readText())
            assertEquals("0\n", fallbackStrelay.readText())
            assertTrue(fallbackController.set(1, true))
            assertEquals("1", fallbackStrelay.readText())
            assertEquals("1\n", fallbackFixture.redEnable.readText())
            assertTrue(fallbackRoot.ran.isEmpty())
            assertTrue(fallbackHelper.bytes.isEmpty())

            // X1 Case 3: red_enable access fails and strelay is absent -> stays retryable and recovers on red_enable.
            val retryDir = File(sysfs, "x1-retry").apply { mkdirs() }
            val retryFixture = ShellyRedEnableFixture(retryDir, initialRed = "1\n", initialGreen = "0\n").apply {
                openDenied = true
            }
            val retryRoot = FakeRootShell(available = true)
            val retryHelper = wire()
            val retryController = RelayController(x1, retryRoot, retryHelper.client, relayFile = retryFixture::relayFile)
            assertEquals(0, retryController.count())
            assertFalse(retryController.set(1, false))
            assertEquals("1\n", retryFixture.redEnable.readText())

            retryFixture.openDenied = false
            assertEquals(1, retryController.count())
            assertEquals("1\n", retryFixture.redEnable.readText())
            assertEquals(true, retryController.read(1))
            assertTrue(retryController.set(1, false))
            assertEquals("0\n", retryFixture.redEnable.readText())
            assertTrue(retryRoot.ran.isEmpty())
            assertTrue(retryHelper.bytes.isEmpty())
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun proximityPolarityPerSkuAndStargateAbsenceWorkThroughSensorReporter() {
        class ProbeCounts(var stkProbes: Int = 0)
        fun withReporter(profile: DeviceProfile, block: (SensorReporter, ProximitySensorManager, ProbeCounts) -> Unit) {
            SystemClock.beginSensorTest()
            val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE)
            val counts = ProbeCounts()
            val files = scratchDirectory("shelly-prox-${profile.id}").toFile()
            val i2cDir = File(files, "i2c").apply { mkdirs() }
            val stkReader = StkRawProximityReader(
                valueFile = File(files, "psensor_value"),
                devices = object : File(i2cDir.path) {
                    override fun listFiles(): Array<File>? {
                        counts.stkProbes++
                        return super.listFiles()
                    }
                },
            )
            val prefs = memoryPrefs()
            val context = object : ContextWrapper(null) {
                private val resolver = object : ContentResolver(null) {}
                override fun getApplicationContext(): Context = this
                override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
                override fun getContentResolver(): ContentResolver = resolver
                override fun getFilesDir(): File = files
                override fun getNoBackupFilesDir(): File = files
                override fun getDatabasePath(name: String): File = File(files, name)
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
                override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
            }
            val constructor = Config::class.java.declaredConstructors.single {
                it.parameterTypes.contentEquals(arrayOf(
                    SharedPreferences::class.java, ContentResolver::class.java,
                    SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
                ))
            }.apply { isAccessible = true }
            val config = constructor.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config
            val reporter = SensorReporter(context, config, profile, stkRawReader = stkReader).apply { prepare() }
            try {
                reporter.start(onLux = {}, onProximity = { _, _, _ -> }, onPresenceApproach = {})
                SystemClock.advanceSensorTest(0)
                block(reporter, sensors, counts)
            } finally {
                try { reporter.stop().get() } finally {
                    SystemClock.endSensorTest()
                    files.deleteRecursively()
                }
            }
        }

        // Inverted SKUs: Jenna (X2i), Cally (X1i), Dayna (D1), Maverick (U1) -> 0 = clear, 1 = near.
        for (codename in listOf("Jenna", "Cally", "Dayna", "Maverick")) {
            val profile = resolveProfile(DeviceFacts(codename, codename, ""))
            withReporter(profile) { reporter, sensors, counts ->
                assertTrue("$codename should probe HAL proximity", sensors.proximityLookups > 0)
                assertTrue("$codename should probe STK raw sysfs", counts.stkProbes > 0)
                assertTrue("$codename must have proximity", reporter.hasProximity())
                assertEquals("near_is_higher", JSONObject(reporter.proximityJson()).getString("polarity"))
                sensors.emit(0f); SystemClock.advanceSensorTest(500)
                assertFalse("$codename: raw 0 must be clear", JSONObject(reporter.proximityJson()).getBoolean("near"))
                // Re-pair the timestamp gate after advancing virtual elapsed time without wall time.
                sensors.emit(0f); SystemClock.advanceSensorTest(1)
                sensors.emit(1f); SystemClock.advanceSensorTest(500)
                assertTrue("$codename: raw 1 must be near", JSONObject(reporter.proximityJson()).getBoolean("near"))
            }
        }

        // Normal HAL SKU: Pegasus (X2) -> 1 = clear, 0 = near.
        withReporter(resolveProfile(DeviceFacts("Pegasus", "Pegasus", ""))) { reporter, sensors, counts ->
            assertTrue("Pegasus should probe HAL proximity", sensors.proximityLookups > 0)
            assertTrue("Pegasus should probe STK raw sysfs", counts.stkProbes > 0)
            assertTrue(reporter.hasProximity())
            assertEquals("near_is_lower", JSONObject(reporter.proximityJson()).getString("polarity"))
            sensors.emit(1f); SystemClock.advanceSensorTest(500)
            assertFalse("Pegasus: raw 1 must be clear", JSONObject(reporter.proximityJson()).getBoolean("near"))
            sensors.emit(1f); SystemClock.advanceSensorTest(1)
            sensors.emit(0f); SystemClock.advanceSensorTest(500)
            assertTrue("Pegasus: raw 0 must be near", JSONObject(reporter.proximityJson()).getBoolean("near"))
        }

        // Normal key-pulse SKU: Blake (XL) -> F6 (64) = clear, F5 (63) = near.
        withReporter(resolveProfile(DeviceFacts("Blake", "Blake", ""))) { reporter, sensors, _ ->
            assertTrue(reporter.hasProximity())
            assertEquals(0, sensors.successfulRegistrations)
            AccessibilityKeyRouter.dispatch("gpio_keys", 64, true, 0, "KEYCODE_F6")
            SystemClock.advanceSensorTest(500)
            assertFalse("Blake: F6 (64) must be clear", JSONObject(reporter.proximityJson()).getBoolean("near"))
            AccessibilityKeyRouter.dispatch("gpio_keys", 63, true, 0, "KEYCODE_F5")
            SystemClock.advanceSensorTest(500)
            assertTrue("Blake: F5 (63) must be near", JSONObject(reporter.proximityJson()).getBoolean("near"))
        }

        // Absent SKU: Stargate (X1) -> suppressed before any HAL or STK probe runs.
        withReporter(resolveProfile(DeviceFacts("Stargate", "Stargate", ""))) { reporter, sensors, counts ->
            assertEquals("Stargate must not probe HAL proximity", 0, sensors.proximityLookups)
            assertEquals("Stargate must not probe STK raw sysfs", 0, counts.stkProbes)
            assertFalse("Stargate must suppress proximity", reporter.hasProximity())
            assertEquals(0, sensors.successfulRegistrations)
            assertFalse(JSONObject(reporter.proximityJson()).getBoolean("present"))
        }
    }

    @Test fun perSkuMinBrightnessAppliesThroughCommandDispatcherAndD1HasNoRelaysOrInputs() {
        val skuBrightnessCases = listOf(
            Triple("Stargate", 1, 1),
            Triple("Pegasus", 1, 1),
            Triple("Blake", 1, 1),
            Triple("Jenna", 3, 3),
            Triple("Cally", 3, 3),
            Triple("Dayna", 3, 3),
            Triple("Maverick", 5, 5),
        )
        for ((codename, expectedMin, requestedBelow) in skuBrightnessCases) {
            val profile = resolveProfile(DeviceFacts(codename, codename, ""))
            assertEquals(codename, expectedMin, profile.minBrightness)
            val written = mutableListOf<Int>()
            val setting = object : BrightnessSetting {
                var current = 128
                override fun write(value: Int): Boolean { current = value; written += value; return true }
                override fun read(): Int = current
            }
            val rig = rig(brightnessSetting = setting, minBrightness = requireNotNull(profile.minBrightness))
            try {
                // Requesting brightness below the SKU floor (0) clamps to expectedMin, not 0 and not 10.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(true, 0)))
                assertEquals("$codename floor", expectedMin, written.last())
                assertEquals("$codename exact minimum", requestedBelow, setting.current)
            } finally {
                rig.close()
            }
        }

        // Default unprofiled panel keeps MIN_VISIBLE (10).
        val genericWritten = mutableListOf<Int>()
        val genericSetting = object : BrightnessSetting {
            var current = 128
            override fun write(value: Int): Boolean { current = value; genericWritten += value; return true }
            override fun read(): Int = current
        }
        val genericRig = rig(brightnessSetting = genericSetting)
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(genericRig, "screen", CommandValue.Light(true, 1)))
            assertEquals(BrightnessController.MIN_VISIBLE, genericWritten.last())
        } finally {
            genericRig.close()
        }

        // D1 (Dayna): no relays and no inputs.
        val d1 = resolveProfile(DeviceFacts("Dayna", "Dayna", ""))
        assertEquals("shelly-wall-display-d1", d1.id)
        assertNull(d1.relayBase)
        assertNull(d1.relayCount)
        assertTrue(d1.evdevButtons.isEmpty())
        assertEquals(false, d1.hasPhysicalButtons)
        assertEquals(PanelButtonKeys.NONE, d1.buttonKeys())
        val sysfs = scratchDirectory("d1-no-relays").toFile()
        try {
            File(sysfs, "strelay").apply { mkdirs() }.let { File(it, "relay1").writeText("0\n") }
            val d1Relay = RelayController(
                d1, FakeRootShell(), wire().apply { missing = true }.client,
                relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
            )
            assertEquals(0, d1Relay.count())
            assertFalse(d1Relay.set(1, true))
        } finally {
            sysfs.deleteRecursively()
        }
    }

    @Test fun xlBezelKeysAndPowerKeyMatchSpecAndNewSchemaFieldsValidateAndRoundTrip() {
        val xl = resolveProfile(DeviceFacts("Blake", "Blake", ""))
        assertEquals(
            listOf(
                Triple("adc-keys", 59, "KEYCODE_F1"),
                Triple("adc-keys", 60, "KEYCODE_F2"),
                Triple("adc-keys", 61, "KEYCODE_F3"),
                Triple("adc-keys", 62, "KEYCODE_F4"),
                Triple("rk805 pwrkey", 68, "KEYCODE_F10"),
            ),
            xl.evdevButtons.map { Triple(it.deviceName, it.code, it.eventType) },
        )
        assertEquals("gpio_keys", xl.proximityKeys?.deviceName)
        assertEquals(63, xl.proximityKeys?.nearCode)
        assertEquals(64, xl.proximityKeys?.farCode)
        assertEquals("Radar", xl.proximityTech)

        val xlLimitations = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-xl").document.metadata.limitations.joinToString("\n")
        assertTrue("XL must document /dev/ttyS0 115200 8N1 radar UART", "/dev/ttyS0" in xlLimitations && "115200" in xlLimitations && "8N1" in xlLimitations)
        assertTrue("XL must document TYPE_PROXIMITY unregister quirk", "TYPE_PROXIMITY" in xlLimitations && "unregistered" in xlLimitations)
        assertTrue("XL must document swapped orientation mapping", "swaps landscape and portrait" in xlLimitations)
        assertTrue("XL must document wired SW input", "KEYCODE_1" in xlLimitations && "KEYCODE_BOOKMARK" in xlLimitations)

        val x1iLimitations = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x1i").document.metadata.limitations.joinToString("\n")
        assertTrue("X1i must document wired SW input on event5", "/dev/input/event5" in x1iLimitations)

        val u1Limitations = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-u1").document.metadata.limitations.joinToString("\n")
        assertTrue("U1 must document accelerometer and wired SW input", "accelerometer" in u1Limitations && "KEYCODE_1" in u1Limitations)

        val d1Limitations = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-d1").document.metadata.limitations.joinToString("\n")
        assertTrue("D1 must document disabled screen rotation", "CAN_ROTATE_SCREEN=false" in d1Limitations)

        // Metadata describes all three new fields.
        val fields = ProfileMetadata.schema.fields.associateBy { it.path }
        assertEquals(listOf("normal", "inverted"), fields.getValue("hardware.relay_polarity").enumValues)
        assertEquals("integer", fields.getValue("hardware.min_brightness").type)
        assertEquals("boolean", fields.getValue("sensors.proximity").type)

        // Round-trip + validator rejections for invalid polarity, out-of-range min_brightness, and proximity: false conflicts.
        val base = testProfileDocument()
        fun validate(doc: ProfileDocument) = ProfileValidator.validate(doc, BuildConfig.VERSION_NAME, bundled = false)

        val valid = base.copy(
            requires = base.requires.copy(drivers = base.requires.drivers + "relay.sysfs"),
            hardware = base.hardware.copy(relayBase = "/sys/class/strelay", relayCount = 1, relayPolarity = "inverted", minBrightness = 3),
            sensors = base.sensors.copy(proximityDeclared = false),
        )
        assertEquals(emptyList<Any>(), validate(valid))
        val reparsed = ProfileYaml.parse(ProfileYaml.serialize(valid))
        assertEquals(valid, reparsed.document)

        assertTrue(validate(valid.copy(hardware = valid.hardware.copy(relayPolarity = "active-low"))).any { it.path == "hardware.relay_polarity" && it.severity == ProfileIssueSeverity.ERROR })
        assertTrue(validate(base.copy(hardware = base.hardware.copy(relayPolarity = "inverted"))).any { it.path == "hardware.relay_polarity" && it.severity == ProfileIssueSeverity.ERROR })
        assertTrue(validate(base.copy(hardware = base.hardware.copy(minBrightness = 0))).any { it.path == "hardware.min_brightness" && it.severity == ProfileIssueSeverity.ERROR })
        assertTrue(validate(base.copy(hardware = base.hardware.copy(minBrightness = 128))).any { it.path == "hardware.min_brightness" && it.severity == ProfileIssueSeverity.ERROR })
        assertTrue(
            validate(base.copy(sensors = base.sensors.copy(
                proximityDeclared = false,
                proximityCalibration = ProfileProximityCalibration(1, "binary", 0f, 1f, "conflict", formatVersion = 2),
            ))).any { it.path == "sensors.proximity_calibration" && it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    private fun fullSync(native: PanelAssistantStateReporter): JSONObject {
        native.open(native.offer().descriptors)
        val begin = JSONObject(requireNotNull(native.next(2, "native-session", 0L)))
        assertEquals("full_begin", begin.getString("sync"))
        native.onResult(PanelAssistantReportResult.Acknowledged(2, emptyMap()), 0L)
        assertEquals("full_end", JSONObject(requireNotNull(native.next(3, "native-session", 0L))).getString("sync"))
        native.onResult(PanelAssistantReportResult.Acknowledged(3, emptyMap()), 0L)
        assertTrue(native.fullSyncComplete())
        return begin
    }

    private fun observation(report: JSONObject, channel: String): JSONObject {
        val observations = report.getJSONArray("observations")
        return (0 until observations.length()).map(observations::getJSONObject).singleOrNull { it.getString("channel") == channel }
            ?: throw AssertionError("$channel not reported in $report")
    }

    private fun memoryPrefs(): SharedPreferences {
        val values = mutableMapOf<String, Any>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                    val key = args!![0] as String
                    args[1]?.let { values[key] = it } ?: values.remove(key)
                    proxy
                }
                "remove" -> { values.remove(args!![0] as String); proxy }
                "clear" -> { values.clear(); proxy }
                "commit" -> true
                else -> null
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" -> values[args!![0]] ?: args[1]
                "contains" -> values.containsKey(args!![0])
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
    }
}
