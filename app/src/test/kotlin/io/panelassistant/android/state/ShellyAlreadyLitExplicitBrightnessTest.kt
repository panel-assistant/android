package io.panelassistant.android.state

import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.Config
import io.panelassistant.android.control.BrightnessSetting
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.LocalRpcVendorScreen
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * End-to-end tests through [PanelRuntimeRig] (production `PanelCommandDispatcher`,
 * `ScreenCommandPolicy`, `ScreenController`, `BrightnessController`, `LocalRpcVendorScreen`,
 * loopback Stargate HTTP RPC, and `PanelStateCore` state publication) for explicit brightness
 * commands on an already-lit Shelly vendor-backed display.
 */
internal class ShellyAlreadyLitExplicitBrightnessTest : PanelRuntimeRig() {

    private class LoopbackStargate(
        initialSysfs: Int = 153,
        initialSetting: Int = 153,
    ) : AutoCloseable {
        @Volatile var sysfs: Int = initialSysfs
        @Volatile var androidSetting: Int = initialSetting
        @Volatile var overlayVisible: Boolean = false
        @Volatile var configuredLevelPct: Int = ((initialSysfs * 100 + 127) / 255).coerceIn(1, 100)
        @Volatile var androidDrivesSysfs: Boolean = false
        @Volatile var refuseScreenSetOn: Boolean = false
        @Volatile var refuseSetConfig: Boolean = false
        @Volatile var ignoreSetConfigHardwareWrite: Boolean = false
        @Volatile var sysfsReadable: Boolean = true
        @Volatile var hideSysfsAfterSetConfig: Boolean = false
        @Volatile var hideSysfsOnSettingWrite: Boolean = false
        @Volatile var truncatePercentToSysfs: Boolean = false
        @Volatile var fixedSysfsAfterSetConfig: Int? = null
        @Volatile var customLevelRead: (() -> Int?)? = null

        val rpcCalls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val setConfigPayloads: MutableList<JSONObject> = Collections.synchronizedList(mutableListOf())

        private val pool = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/rpc/") { exchange ->
                val method = exchange.requestURI.path.substringAfter("/rpc/")
                val rawQuery = exchange.requestURI.rawQuery.orEmpty()
                rpcCalls += if (rawQuery.isEmpty()) method else "$method?$rawQuery"
                val (code, body) = handleRpc(method, rawQuery)
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        val port: Int get() = server.address.port

        private fun percentToSysfs(pct: Int): Int =
            if (truncatePercentToSysfs) ((pct * 255) / 100).coerceIn(1, 255)
            else ((pct * 255 + 50) / 100).coerceIn(1, 255)

        private fun handleRpc(method: String, rawQuery: String): Pair<Int, String> = when (method) {
            "Ui.GetConfig" -> 200 to """{"brightness":{"auto":false,"level":$configuredLevelPct}}"""
            "Ui.Screen.Set" -> {
                val on = rawQuery.contains("on=true")
                if (!on) {
                    overlayVisible = true
                    sysfs = 0
                    200 to "{}"
                } else if (refuseScreenSetOn) {
                    200 to """{"code":-1,"message":"refused"}"""
                } else {
                    if (overlayVisible) {
                        overlayVisible = false
                        sysfs = percentToSysfs(configuredLevelPct)
                    }
                    200 to "{}"
                }
            }
            "Ui.SetConfig" -> {
                val decoded = URLDecoder.decode(rawQuery.substringAfter("config=", ""), "UTF-8")
                val json = JSONObject(decoded)
                if (hideSysfsAfterSetConfig) sysfsReadable = false
                if (refuseSetConfig) {
                    200 to """{"code":-1,"message":"refused"}"""
                } else {
                    setConfigPayloads += json
                    json.optJSONObject("brightness")?.let { b ->
                        if (b.has("level")) {
                            configuredLevelPct = b.getInt("level").coerceIn(1, 100)
                            if (!ignoreSetConfigHardwareWrite) {
                                sysfs = fixedSysfsAfterSetConfig ?: percentToSysfs(configuredLevelPct)
                            }
                        }
                    }
                    200 to "{}"
                }
            }
            else -> 404 to """{"code":404}"""
        }

        @Volatile var settingWrites = 0
        val setting = object : BrightnessSetting {
            override fun read(): Int = androidSetting
            override fun write(value: Int): Boolean {
                settingWrites++
                if (value != androidSetting) {
                    androidSetting = value
                    if (androidDrivesSysfs) sysfs = value
                }
                if (hideSysfsOnSettingWrite) sysfsReadable = false
                return true
            }
        }

        fun vendorScreen(): VendorScreen {
            val config = Config(fakePreferences().instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(port, config.vendorBrightnessCustody())
            return object : VendorScreen {
                override fun set(on: Boolean): Boolean = rpc.set(on)
                override fun setOutcome(on: Boolean) = rpc.setOutcome(on)
                override fun level(): Int? {
                    val custom = customLevelRead
                    return if (custom != null) custom() else if (sysfsReadable) sysfs else null
                }
                override fun holdBrightness(): Boolean = rpc.holdBrightness()
                override fun holdBrightness(whileHeld: () -> Unit): Boolean = rpc.holdBrightness(whileHeld)
                override fun autoBrightness(): Boolean? = rpc.autoBrightness()
                override fun autoDim(): Boolean? = rpc.autoDim()
                override fun vendorDimmerActive(): Boolean? = rpc.vendorDimmerActive()
                override fun relight(level: Int): Boolean = rpc.relight(level)
                override fun reachable(): Boolean = rpc.reachable()
            }
        }

        override fun close() {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun startAndCollectScreenStates(rig: Rig): CopyOnWriteArrayList<JSONObject> {
        val states = CopyOnWriteArrayList<JSONObject>()
        rig.core.addStateSink { channel, observation ->
            if (channel == "screen" && observation is StateConverger.Observation.Known) {
                states += JSONObject(observation.payload)
            }
        }
        rig.start()
        rig.core.reconcile("screen")
        drainStatePump()
        return states
    }

    @Test fun alreadyLitExplicitOnDrivesPhysicalNodeViaVendorRpcAndPublishesAcceptedLevel() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(153, states.last().getInt("brightness"))
                stargate.rpcCalls.clear()

                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertEquals(PanelAssistantCommandResult.Applied, result)
                assertEquals("physical sysfs must move to 204 via Ui.SetConfig", 204, stargate.sysfs)
                assertEquals(204, stargate.androidSetting)
                assertEquals(204, states.last().getInt("brightness"))
                assertEquals("ON", states.last().getString("state"))
                assertEquals(1, stargate.setConfigPayloads.size)
                val brightnessPayload = stargate.setConfigPayloads.single().getJSONObject("brightness")
                assertEquals(80, brightnessPayload.getInt("level"))
                assertFalse("explicit brightness RPC must not touch auto", brightnessPayload.has("auto"))
                assertFalse("explicit brightness RPC must not touch brightness.auto_dim", brightnessPayload.has("auto_dim"))
                assertFalse("explicit brightness RPC must not touch top-level auto_dim", stargate.setConfigPayloads.single().has("auto_dim"))
                assertTrue("already-lit change must not call Ui.Screen.Set", stargate.rpcCalls.none { it.startsWith("Ui.Screen.Set") })

                rig.core.requestLocalObservation { true }
                drainStatePump()
                assertEquals(204, states.last().getInt("brightness"))
            } finally {
                rig.close()
            }
        }
    }

    @Test fun bareOnOnAlreadyLitVendorPanelIsIdempotentAndIssuesNoWritesOrRpc() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                val writesBefore = stargate.settingWrites
                stargate.rpcCalls.clear()

                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = null))
                assertEquals(PanelAssistantCommandResult.Applied, result)
                assertEquals("bare ON must not write Settings.System", writesBefore, stargate.settingWrites)
                assertTrue("bare ON must issue no vendor RPCs: ${stargate.rpcCalls}", stargate.rpcCalls.isEmpty())
                assertEquals(153, stargate.sysfs)
                assertEquals(153, states.last().getInt("brightness"))
            } finally {
                rig.close()
            }
        }
    }

    @Test fun refusedVendorChangeFailsRollsBackSettingNeverPublishesAndRecoversOnRetry() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.refuseSetConfig = true
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(153, states.last().getInt("brightness"))
                stargate.rpcCalls.clear()

                val refused = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("refused vendor brightness must fail: $refused", refused is PanelAssistantCommandResult.Failed)
                assertTrue("Ui.SetConfig was attempted", stargate.rpcCalls.any { it.startsWith("Ui.SetConfig") })
                assertEquals(153, stargate.sysfs)
                assertEquals("setting must roll back to physical 153", 153, stargate.androidSetting)
                assertFalse("rejected 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Subsequent local observation and bare ON must still never publish the rejected 204.
                rig.core.requestLocalObservation { true }
                drainStatePump()
                assertFalse("local sync must never publish rejected 204", states.any { it.optInt("brightness") == 204 })

                stargate.rpcCalls.clear()
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true)))
                assertTrue("bare ON after refusal issues no RPC", stargate.rpcCalls.isEmpty())
                assertEquals(153, states.last().getInt("brightness"))
                assertFalse(states.any { it.optInt("brightness") == 204 })

                // Once Stargate accepts Ui.SetConfig again, retry applies and publishes 204.
                stargate.refuseSetConfig = false
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204)))
                assertEquals(204, stargate.sysfs)
                assertEquals(204, stargate.androidSetting)
                assertEquals(204, states.last().getInt("brightness"))
            } finally {
                rig.close()
            }
        }
    }

    @Test fun unconfirmedVendorSetConfigHttp200WithoutPhysicalChangeFailsAndRollsBack() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.ignoreSetConfigHardwareWrite = true
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("HTTP 200 without moving physical node must fail: $result", result is PanelAssistantCommandResult.Failed)
                assertEquals(153, stargate.sysfs)
                assertEquals(153, stargate.androidSetting)
                assertFalse(states.any { it.optInt("brightness") == 204 })
            } finally {
                rig.close()
            }
        }
    }

    @Test fun rpcRoundingWithinToleranceIsAcceptedAndOutOfToleranceFails() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                stargate.rpcCalls.clear()
                stargate.setConfigPayloads.clear()

                // 200 -> 78% -> rounded sysfs 199 (delta 1 <= 2): accepted and publishes 200.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 200)))
                assertEquals(78, stargate.configuredLevelPct)
                assertEquals(199, stargate.sysfs)
                assertEquals(200, stargate.androidSetting)
                assertEquals(200, states.last().getInt("brightness"))

                // Repeating 200 while physical node is already at rounded 199 issues no redundant RPC.
                stargate.rpcCalls.clear()
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 200)))
                assertTrue("repeating rounded level must not resend Ui.SetConfig: ${stargate.rpcCalls}", stargate.rpcCalls.isEmpty())

                // Truncating Stargate: 14 -> 5% -> floor(5*255/100) = 12 (delta 2 <= 2): accepted.
                stargate.truncatePercentToSysfs = true
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 14)))
                assertEquals(5, stargate.configuredLevelPct)
                assertEquals(12, stargate.sysfs)
                assertEquals(14, stargate.androidSetting)
                assertEquals(14, states.last().getInt("brightness"))

                // Out-of-tolerance hardware clamp: requesting 200 when Stargate stops at 197 (delta 3 > 2) fails & rolls back.
                stargate.fixedSysfsAfterSetConfig = 197
                val clamped = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 200))
                assertTrue("delta 3 outside RPC rounding bound must fail: $clamped", clamped is PanelAssistantCommandResult.Failed)
                assertEquals(197, stargate.sysfs)
                assertEquals("setting rolls back to actual physical 197", 197, stargate.androidSetting)
                assertEquals(14, states.last().getInt("brightness"))
            } finally {
                rig.close()
            }
        }
    }

    @Test fun alreadyLitWhenSettingsDrivesPhysicalNodeIssuesNoVendorRpc() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.androidDrivesSysfs = true
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                stargate.rpcCalls.clear()

                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204)))
                assertEquals(204, stargate.sysfs)
                assertEquals(204, stargate.androidSetting)
                assertEquals(204, states.last().getInt("brightness"))
                assertTrue("no vendor RPC needed when Android setting already drove sysfs", stargate.rpcCalls.isEmpty())

                // If Stargate later moved sysfs to 153 while Android's setting still held 204, an equal
                // Settings write is a framework no-op, so explicit 204 must still converge via Ui.SetConfig.
                stargate.sysfs = 153
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204)))
                assertEquals(204, stargate.sysfs)
                assertEquals(1, stargate.setConfigPayloads.size)
            } finally {
                rig.close()
            }
        }
    }

    @Test fun x2iMinimumBrightnessThreeAppliesOnAlreadyLitAndDarkWake() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
                minBrightness = 3,
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 3)))
                assertEquals(1, stargate.configuredLevelPct)
                assertEquals(3, stargate.sysfs)
                assertEquals(3, stargate.androidSetting)
                assertEquals(3, states.last().getInt("brightness"))

                // Sleep then explicit wake to 3: must target 3 directly, not MIN_ON (10).
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                stargate.configuredLevelPct = 4 // overlay dismissal restores 10
                stargate.refuseSetConfig = true
                val refusedWake = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 3))
                assertTrue("wake to 3 refused when physical stays 10: $refusedWake", refusedWake is PanelAssistantCommandResult.Failed)
                assertEquals(10, stargate.sysfs)
                assertEquals(10, stargate.androidSetting)
            } finally {
                rig.close()
            }
        }
    }

    @Test fun applyExplicitBrightnessRefusesWhenPanelEnteredOffBeforeWrite() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                val writesBefore = stargate.settingWrites
                stargate.rpcCalls.clear()

                assertFalse(rig.screen.applyExplicitBrightness(204) { stargate.setting.write(it) })
                assertEquals("must not write Settings while intentionally off", writesBefore, stargate.settingWrites)
                assertTrue("must not issue vendor RPC while intentionally off", stargate.rpcCalls.isEmpty())
                assertEquals(0, stargate.sysfs)
            } finally {
                rig.close()
            }
        }
    }

    @Test fun missingConfirmationAfterInitialMismatchRetainsLastReadableLevelFailsAndRollsBack() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                stargate.ignoreSetConfigHardwareWrite = true
                stargate.hideSysfsAfterSetConfig = true

                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("vanishing readback after mismatch must fail: $result", result is PanelAssistantCommandResult.Failed)
                assertEquals("setting rolls back to last readable physical 153", 153, stargate.androidSetting)
                assertFalse("unconfirmed 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Same on dark wake: overlay dismisses to 153, Ui.SetConfig readback vanishes -> fail & roll back.
                stargate.sysfsReadable = true
                stargate.hideSysfsAfterSetConfig = false
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                stargate.configuredLevelPct = 60 // overlay dismissal restores 153, mismatching requested 204
                stargate.hideSysfsAfterSetConfig = true
                val wakeResult = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("wake with vanishing confirmation after mismatch must fail: $wakeResult", wakeResult is PanelAssistantCommandResult.Failed)
                assertEquals("wake rolls back to last readable physical 153", 153, stargate.androidSetting)
                assertFalse(states.any { it.optInt("brightness") == 204 })
            } finally {
                rig.close()
            }
        }
    }

    @Test fun refusedExplicitChangeRollsBackSubFloorPhysicalLevelWithoutClamping() {
        LoopbackStargate(initialSysfs = 1, initialSetting = 1).use { stargate ->
            stargate.refuseSetConfig = true
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
                minBrightness = 5, // U1 profile floor
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(1, states.last().getInt("brightness"))

                val refused = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 5))
                assertTrue("refused explicit 5 at physical 1 must fail: $refused", refused is PanelAssistantCommandResult.Failed)
                assertEquals(1, stargate.sysfs)
                assertEquals("rollback must preserve physical 1 without clamping to floor 5", 1, stargate.androidSetting)
                assertFalse("rejected 5 must never be published", states.any { it.optInt("brightness") == 5 })

                // Subsequent bare ON must publish 1, never the rejected 5.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true)))
                assertEquals(1, states.last().getInt("brightness"))
                assertFalse(states.any { it.optInt("brightness") == 5 })
            } finally {
                rig.close()
            }
        }
    }

    @Test fun physicalZeroNeverSatisfiesLowTargetTolerance() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
                minBrightness = 1, // XL profile floor
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                stargate.overlayVisible = false
                stargate.refuseSetConfig = true

                for (lowTarget in listOf(1, 2)) {
                    val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = lowTarget))
                    assertTrue("physical 0 must never satisfy target $lowTarget: $result", result is PanelAssistantCommandResult.Failed)
                    assertEquals(0, stargate.sysfs)
                    assertEquals(153, stargate.androidSetting)
                    assertFalse(states.any { it.optInt("brightness") == lowTarget })
                }

                // Direct already-lit applyExplicitBrightness with physical 0 must also reject targets 1..2.
                stargate.refuseSetConfig = false
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 1)))
                assertEquals("1% relight lights physical node to 3 (>0, within ±2 of 1)", 3, stargate.sysfs)
                assertEquals(1, states.last().getInt("brightness"))

                stargate.sysfs = 0
                stargate.refuseSetConfig = true
                assertFalse("already-lit applyExplicitBrightness must reject physical 0 for target 1", rig.screen.applyExplicitBrightness(1) { stargate.setting.write(it) })
                assertEquals(0, stargate.sysfs)
            } finally {
                rig.close()
            }
        }
    }

    @Test fun alreadyLitExplicitOnFailsAndRollsBackWhenSysfsVanishesOnSettingsWrite() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(153, states.last().getInt("brightness"))
                stargate.ignoreSetConfigHardwareWrite = true
                stargate.hideSysfsOnSettingWrite = true

                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("vanishing sysfs on Settings write after reading 153 must fail: $result", result is PanelAssistantCommandResult.Failed)
                assertEquals(153, stargate.sysfs)
                assertEquals("setting must roll back to 153", 153, stargate.androidSetting)
                assertFalse("unconfirmed 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Once sysfs is readable again, local sync and bare ON still report 153, never 204.
                stargate.hideSysfsOnSettingWrite = false
                stargate.sysfsReadable = true
                rig.core.requestLocalObservation { true }
                drainStatePump()
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = true)))
                assertEquals(153, states.last().getInt("brightness"))
                assertFalse(states.any { it.optInt("brightness") == 204 })
            } finally {
                rig.close()
            }
        }
    }

    @Test fun darkWakeExplicitOnFailsAndRollsBackWhenInitialRelightLeavesLampDarkAndSysfsVanishes() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)

                // Overlay flag false -> Ui.Screen.Set(on=true) is a no-op leaving sysfs 0;
                // initial Ui.SetConfig returns 200 without lighting the lamp and sysfs disappears.
                stargate.overlayVisible = false
                stargate.ignoreSetConfigHardwareWrite = true
                stargate.hideSysfsAfterSetConfig = true

                val result = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("dark wake with unconfirmed relight and vanishing sysfs must fail: $result", result is PanelAssistantCommandResult.Failed)
                assertEquals(0, stargate.sysfs)
                assertEquals("setting must roll back to prior 153", 153, stargate.androidSetting)
                assertTrue("panel must remain intendedOff after unconfirmed dark wake", rig.screen.isIntendedOff())
                assertFalse("unconfirmed 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Later external relight at 153 reconciles at 153, never rejected 204.
                stargate.hideSysfsAfterSetConfig = false
                stargate.sysfsReadable = true
                stargate.sysfs = 153
                rig.core.requestLocalObservation { true }
                drainStatePump()
                assertEquals(153, states.last().getInt("brightness"))
                assertFalse(states.any { it.optInt("brightness") == 204 })

                // Sole readable 0 returned only on the post-relight-refusal check (null before and after):
                // must retain that 0, fail the wake, keep intendedOff, roll back to 153, and never publish 204.
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                stargate.overlayVisible = false
                stargate.refuseSetConfig = true
                stargate.rpcCalls.clear()
                var returnedSoleZero = false
                stargate.customLevelRead = {
                    if (!returnedSoleZero && stargate.rpcCalls.any { it.startsWith("Ui.SetConfig") }) {
                        returnedSoleZero = true
                        0
                    } else null
                }
                val soleZeroResult = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                assertTrue("sole readable 0 on relight refusal must fail wake: $soleZeroResult", soleZeroResult is PanelAssistantCommandResult.Failed)
                assertTrue("sole zero sample was actually read", returnedSoleZero)
                assertEquals("setting must roll back to 153", 153, stargate.androidSetting)
                assertTrue("panel must remain intendedOff for retry", rig.screen.isIntendedOff())
                assertFalse("rejected 204 must never be published", states.any { it.optInt("brightness") == 204 })
            } finally {
                rig.close()
            }
        }
    }

    @Test fun darkWakeExplicitOnConfirmsSoleCompletionSampleBeforeClearingOff() {
        LoopbackStargate(initialSysfs = 153, initialSetting = 153).use { stargate ->
            val power = FakeScreenPower()
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenPower = power,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                val states = startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)

                stargate.overlayVisible = false
                stargate.ignoreSetConfigHardwareWrite = true

                // Sole readable 153 arriving only at completeWake (null before pulseWake and null after):
                // must not collapse 153 to boolean lit; must fail, retain OFF, roll back to 153, never publish 204.
                var pulsesBefore = power.pulses
                var returnedCompletion153 = false
                stargate.customLevelRead = {
                    if (!returnedCompletion153 && power.pulses > pulsesBefore) {
                        returnedCompletion153 = true
                        153
                    } else null
                }
                val mismatchedResult = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                drainStatePump()
                assertTrue("sole completion sample 153 for requested 204 must fail wake: $mismatchedResult", mismatchedResult is PanelAssistantCommandResult.Failed)
                assertTrue("completion sample 153 was actually read", returnedCompletion153)
                assertEquals("setting must roll back to 153", 153, stargate.androidSetting)
                assertTrue("panel must remain intendedOff for retry", rig.screen.isIntendedOff())
                assertFalse("rejected 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Sole readable 0 arriving only at completeWake (null before pulseWake and null after):
                // must fail, retain OFF, roll back to 153, and never publish 204.
                pulsesBefore = power.pulses
                var returnedCompletionZero = false
                stargate.customLevelRead = {
                    if (!returnedCompletionZero && power.pulses > pulsesBefore) {
                        returnedCompletionZero = true
                        0
                    } else null
                }
                val darkResult = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                drainStatePump()
                assertTrue("sole completion sample 0 must fail wake: $darkResult", darkResult is PanelAssistantCommandResult.Failed)
                assertTrue("completion sample 0 was actually read", returnedCompletionZero)
                assertEquals("setting must roll back to 153", 153, stargate.androidSetting)
                assertTrue("panel must remain intendedOff for retry", rig.screen.isIntendedOff())
                assertFalse("rejected 204 must never be published", states.any { it.optInt("brightness") == 204 })

                // Positive control: readable 204 arriving at completeWake matches target and publishes 204.
                pulsesBefore = power.pulses
                var returnedCompletion204 = false
                stargate.customLevelRead = {
                    if (power.pulses > pulsesBefore) {
                        returnedCompletion204 = true
                        204
                    } else null
                }
                val matchingResult = submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 204))
                drainStatePump()
                assertEquals(PanelAssistantCommandResult.Applied, matchingResult)
                assertTrue("completion sample 204 was actually read", returnedCompletion204)
                assertFalse("panel must clear intendedOff on confirmed matching wake", rig.screen.isIntendedOff())
                assertEquals(204, states.last().getInt("brightness"))
            } finally {
                rig.close()
            }
        }
    }

    /**
     * When a state pass sees a lit panel while `intendedOff` holds and Stargate refuses overlay
     * dismissal, a subsequent `reconcile("screen")` can still observe lit and raise
     * `lastScreenBrightness >= 0`. The next `syncLocalState()` once Stargate answers again must
     * still retry `reconcileObservedLit` so the panel does not stay `intendedOff` with a frozen
     * dashboard.
     */
    @Test fun syncLocalStateRetriesReconcileObservedLitAfterVendorRefusal() {
        LoopbackStargate(initialSysfs = 150, initialSetting = 150).use { stargate ->
            stargate.androidDrivesSysfs = true
            val rig = rig(
                screenOff = ScreenOff.VENDOR_RPC,
                brightnessSetting = stargate.setting,
                screenVendor = stargate.vendorScreen(),
            )
            try {
                startAndCollectScreenStates(rig)
                assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(on = false)))
                assertEquals(0, stargate.sysfs)
                assertTrue(rig.screen.isIntendedOff())
                assertFalse("dashboard frozen while dark", io.panelassistant.android.control.BuiltinDashboard.screenAwakeNow)

                // Backlight lights externally while Stargate refuses dismissal; first pass refuses reconcile,
                // and channel("screen") observes lit (setting lastScreenBrightness >= 0).
                stargate.sysfs = 128
                stargate.refuseScreenSetOn = true
                kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } }
                rig.core.reconcile("screen")
                drainStatePump()
                assertTrue("still intendedOff while Stargate refuses dismissal", rig.screen.isIntendedOff())

                // Once Stargate answers again, the next syncLocalState pass must retry reconcileObservedLit.
                stargate.refuseScreenSetOn = false
                kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } }
                drainStatePump()
                assertFalse("intendedOff cleared on retry pass", rig.screen.isIntendedOff())
                assertTrue("dashboard unfrozen on retry pass", io.panelassistant.android.control.BuiltinDashboard.screenAwakeNow)
                assertEquals("app level restored on retry pass", 150, stargate.sysfs)
            } finally {
                rig.close()
            }
        }
    }
}
