package io.panelassistant.android.control

import com.sun.net.httpserver.HttpServer
import io.panelassistant.android.Config
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.platform.LocalRpcVendorScreen
import io.panelassistant.android.platform.VendorScreen
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Caller-level tests through [ScreenCommandPolicy], [ScreenController], and [LocalRpcVendorScreen]
 * against a loopback fake Shelly Stargate 2.8.5 HTTP RPC that models both launcher quirks:
 *
 * 1. `Ui.Screen.Set?on=true` is a no-op (returns OK without touching sysfs) when Stargate's
 *    `GoBackHomeService.screenOffLayoutVisible()` flag is false, whereas `Ui.SetConfig`
 *    (`brightness.level` + `auto: false`) writes sysfs unconditionally.
 * 2. While `screenOffLayoutVisible` remains true, Stargate's `ACTION_TIME_TICK` minute handler
 *    forces both sysfs backlight and `Settings.System.screen_brightness` back to 0 whenever
 *    `actual_brightness > 0`.
 */
class ShellyVendorRpcQuirksTest {

    /** Fake Stargate loopback RPC + sysfs backlight + Android setting state machine,
     *  shaped like real 2.5.4 / 2.8.5 `Ui.GetConfig` replies (`auto_dim` and `auto_off` nested
     *  inside `brightness`, `screen_saver` at top level). */
    private class FakeStargateRpc(
        initialSysfs: Int = 128,
        initialSetting: Int = 128,
        initialAuto: Boolean = false,
        initialAutoDim: Boolean? = null,
        initialAutoOff: Boolean? = false,
        initialScreenSaver: Boolean? = false,
    ) : AutoCloseable {
        @Volatile var sysfs: Int = initialSysfs
        @Volatile var androidSetting: Int = initialSetting
        @Volatile var overlayVisible: Boolean = false
        @Volatile var autoBrightness: Boolean = initialAuto
        @Volatile var autoDimEnable: Boolean? = initialAutoDim
        @Volatile var autoOffEnable: Boolean? = initialAutoOff
        @Volatile var screenSaverEnable: Boolean? = initialScreenSaver
        @Volatile var legacyTopLevelAutoDimEnable: Boolean? = null
        @Volatile var configuredLevelPct: Int = ((initialSysfs * 100 + 127) / 255).coerceIn(1, 100)
        @Volatile var refuseScreenSetOn: Boolean = false
        @Volatile var refuseScreenSetOff: Boolean = false
        @Volatile var requireAuth: Boolean = false
        @Volatile var dropScreenSetReply: Boolean = false
        @Volatile var loseScreenSetOffReply: Boolean = false
        @Volatile var refuseSetConfig: Boolean = false
        @Volatile var refuseAutoDimSetConfig: Boolean = false
        @Volatile var refuseScreenSaverSetConfig: Boolean = false
        @Volatile var refuseAutoOffSetConfig: Boolean = false
        @Volatile var sysfsReadable: Boolean = true
        /** When false, Android `Settings.System` writes do not drive sysfs (e.g. DPC no-op). */
        @Volatile var androidDrivesSysfs: Boolean = true

        val rpcCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val setConfigPayloads = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        val androidSettingWrites = java.util.Collections.synchronizedList(mutableListOf<Int>())
        @Volatile var onSetConfig: (JSONObject) -> Unit = {}

        private val pool = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/rpc/") { exchange ->
                val method = exchange.requestURI.path.substringAfter("/rpc/")
                val rawQuery = exchange.requestURI.rawQuery.orEmpty()
                rpcCalls += if (rawQuery.isEmpty()) method else "$method?$rawQuery"
                if (method == "Ui.Screen.Set" && dropScreenSetReply) {
                    if (rawQuery.contains("on=false")) overlayVisible = true
                    exchange.close()
                    return@createContext
                }
                val (code, body) = if (requireAuth) 401 to """{"auth_type":"digest"}""" else handleRpc(method, rawQuery)
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        val port: Int get() = server.address.port

        private fun handleRpc(method: String, rawQuery: String): Pair<Int, String> = when (method) {
            "Ui.GetConfig" -> {
                val autoOffPart = autoOffEnable?.let { ""","auto_off":{"enable":$it,"by_lux":false,"timeout":0}""" }.orEmpty()
                val autoDimPart = autoDimEnable?.let { ""","auto_dim":{"enable":$it,"timeout":5}""" }.orEmpty()
                val screenSaverPart = screenSaverEnable?.let { ""","screen_saver":{"enable":$it,"timeout":20,"priority_element":"CLOCK"}""" }.orEmpty()
                val legacyTopLevelPart = legacyTopLevelAutoDimEnable?.let { ""","auto_dim":{"enable":$it,"timeout":5}""" }.orEmpty()
                200 to """{"brightness":{"auto":$autoBrightness,"level":$configuredLevelPct,"min_level":3$autoOffPart$autoDimPart},"lock_type":"none","disable_gestures_when_locked":false,"use_F":false$screenSaverPart,"relay_state_overlay":{"enable":true,"always_visible":false}$legacyTopLevelPart}"""
            }
            "Ui.Screen.Set" -> {
                val on = rawQuery.contains("on=true")
                if (!on) {
                    if (refuseScreenSetOff) {
                        200 to """{"code":-1,"message":"refused"}"""
                    } else {
                        overlayVisible = true
                        // Stargate writes 0 directly to sysfs without updating Settings.System.
                        sysfs = 0
                        if (loseScreenSetOffReply) 200 to """{"code":-1,"message":"timeout"}"""
                        else 200 to "{}"
                    }
                } else {
                    if (refuseScreenSetOn) {
                        200 to """{"code":-1,"message":"refused"}"""
                    } else {
                        // Quirk 1: Ui.Screen.Set(on=true) is gated on screenOffLayoutVisible().
                        if (overlayVisible) {
                            overlayVisible = false
                            sysfs = ((configuredLevelPct * 255 + 50) / 100).coerceIn(1, 255)
                        }
                        200 to "{}"
                    }
                }
            }
            "Ui.SetConfig" -> {
                val decoded = URLDecoder.decode(rawQuery.substringAfter("config=", ""), "UTF-8")
                val json = JSONObject(decoded)
                val nestedAutoDim = json.optJSONObject("brightness")?.has("auto_dim") == true
                val nestedAutoOff = json.optJSONObject("brightness")?.has("auto_off") == true
                val hasScreenSaver = json.has("screen_saver")
                if (refuseSetConfig ||
                    (refuseAutoDimSetConfig && nestedAutoDim) ||
                    (refuseAutoOffSetConfig && nestedAutoOff) ||
                    (refuseScreenSaverSetConfig && hasScreenSaver) ||
                    (nestedAutoDim && autoDimEnable == null) ||
                    (nestedAutoOff && autoOffEnable == null) ||
                    (hasScreenSaver && screenSaverEnable == null)
                ) {
                    200 to """{"code":-1,"message":"refused"}"""
                } else {
                    onSetConfig(json)
                    setConfigPayloads += json
                    json.optJSONObject("brightness")?.let { b ->
                        if (b.has("auto")) autoBrightness = b.getBoolean("auto")
                        if (b.has("level")) {
                            configuredLevelPct = b.getInt("level").coerceIn(1, 100)
                            // Quirk 1: Ui.SetConfig writes sysfs unconditionally regardless of overlayVisible.
                            sysfs = ((configuredLevelPct * 255 + 50) / 100).coerceIn(1, 255)
                        }
                        b.optJSONObject("auto_dim")?.let { ad ->
                            if (ad.has("enable")) autoDimEnable = ad.getBoolean("enable")
                        }
                        b.optJSONObject("auto_off")?.let { ao ->
                            if (ao.has("enable")) autoOffEnable = ao.getBoolean("enable")
                        }
                    }
                    json.optJSONObject("screen_saver")?.let { ss ->
                        if (ss.has("enable")) screenSaverEnable = ss.getBoolean("enable")
                    }
                    200 to "{}"
                }
            }
            else -> 404 to """{"code":404}"""
        }

        /** Quirk 2: Stargate's ACTION_TIME_TICK handler forces sysfs and Settings.System to 0 while overlay is up. */
        fun fireTimeTick() {
            if (overlayVisible && sysfs > 0) {
                sysfs = 0
                androidSetting = 0
            }
        }

        fun vendorScreen(config: Config, isLockedFirmware: () -> Boolean = { false }): VendorScreen {
            val rpc = LocalRpcVendorScreen(port, config.vendorBrightnessCustody(), isLockedFirmware)
            return object : VendorScreen {
                override fun set(on: Boolean): Boolean = rpc.set(on)
                override fun setOutcome(on: Boolean) = rpc.setOutcome(on)
                override fun level(): Int? = if (sysfsReadable) sysfs else null
                override fun holdBrightness(): Boolean = rpc.holdBrightness()
                override fun holdBrightness(whileHeld: () -> Unit): Boolean = rpc.holdBrightness(whileHeld)
                override fun autoBrightness(): Boolean? = rpc.autoBrightness()
                override fun autoDim(): Boolean? = rpc.autoDim()
                override fun vendorDimmerActive(): Boolean? = rpc.vendorDimmerActive()
                override fun relight(level: Int): Boolean = rpc.relight(level)
                override fun reachable(): Boolean = rpc.reachable()
            }
        }

        fun backlight(): Backlight = object : Backlight {
            override fun getBrightness(): Int = if (sysfsReadable) sysfs else androidSetting
            override fun getCommanded(): Int = androidSetting
            override fun setBrightness(level: Int) {
                val clamped = level.coerceIn(1, 255)
                androidSettingWrites += clamped
                if (clamped != androidSetting) {
                    androidSetting = clamped
                    if (androidDrivesSysfs) sysfs = clamped
                }
            }
            override fun setBrightnessRaw(level: Int) {
                val clamped = level.coerceIn(0, 255)
                androidSettingWrites += clamped
                if (clamped != androidSetting) {
                    androidSetting = clamped
                    if (androidDrivesSysfs) sysfs = clamped
                }
            }
        }

        override fun close() {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun newConfig(): Config = Config(fakePreferences().instance).also { it.initializeVendorBrightnessCustody() }

    /**
     * Quirk 1 (readable node): when Stargate's overlay flag is false and sysfs is 0, `Ui.Screen.Set(on=true)`
     * returns OK as a no-op. Even when Android settings alone do not drive sysfs, the app calls `Ui.SetConfig`
     * to light the backlight unconditionally at Home Assistant's brightness and only then reports ON.
     */
    @Test fun uiScreenSetNoOpWhenOverlayFlagFalseRelightsUnconditionallyViaUiSetConfig() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 153).use { stargate ->
            stargate.overlayVisible = false
            stargate.androidDrivesSysfs = false
            val config = newConfig()
            val power = FakeScreenPower()
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = null)),
                ensureOn = sc::ensureOn,
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteObservedLevel,
                publish = { published = it },
            )
            assertTrue("wake must succeed via Ui.SetConfig fallback", delivered)
            assertEquals(153, published)
            assertTrue("sysfs backlight must be lit", stargate.sysfs > 0)
            assertEquals(60, stargate.configuredLevelPct)
            assertFalse("Ui.SetConfig keeps auto-brightness off", stargate.autoBrightness)
            assertTrue("Ui.SetConfig was called", stargate.setConfigPayloads.isNotEmpty())
            assertFalse(sc.isIntendedOff())
        }
    }

    /**
     * Quirk 1 (unreadable node, enforcing SELinux): when sysfs cannot be read, `Ui.Screen.Set(on=true)`
     * returning OK cannot prove the overlay flag was true. Calling `Ui.SetConfig` unconditionally lights
     * the backlight even though sysfs readback is unavailable.
     */
    @Test fun unreadableSysfsStillCallsUiSetConfigAfterUiScreenSetNoOp() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128).use { stargate ->
            stargate.overlayVisible = false
            stargate.sysfsReadable = false
            stargate.androidDrivesSysfs = false
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
            assertTrue("Ui.SetConfig must write sysfs even when sysfs is unreadable", stargate.sysfs > 0)
            assertTrue(stargate.setConfigPayloads.isNotEmpty())
        }
    }

    /**
     * When both `Ui.Screen.Set(on=true)` (no-op) and `Ui.SetConfig` (refused) fail to light a readable
     * dark backlight, the app refuses to report the screen ON.
     */
    @Test fun appNeverReportsScreenOnWhenReadableBacklightRemainsDark() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128).use { stargate ->
            stargate.overlayVisible = false
            stargate.androidDrivesSysfs = false
            stargate.refuseSetConfig = true
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 128)),
                ensureOn = sc::ensureOn,
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertFalse("must not report ON while backlight is still 0", delivered)
            assertEquals(null, published)
            assertEquals(0, stargate.sysfs)
        }
    }

    /**
     * Quirk 2: while Stargate's screen-off overlay is up and Stargate is reachable, a failed
     * `Ui.Screen.Set(on=true)` must NEVER fall through to an Android-only wake path (no setting writes,
     * no wakelock pulse, no ON published), because Stargate's minute tick would force backlight + setting
     * back to 0 behind an ON state. Once Stargate accepts `Ui.Screen.Set(on=true)`, the wake succeeds
     * and survives subsequent minute ticks.
     */
    @Test fun noAndroidOnlyWakeRunsWhileReachableStargateOverlayRefusesDismissal() {
        FakeStargateRpc(initialSysfs = 128, initialSetting = 128).use { stargate ->
            val config = newConfig()
            val power = FakeScreenPower()
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue(stargate.overlayVisible)
            assertEquals(0, stargate.sysfs)

            stargate.refuseScreenSetOn = true
            stargate.androidSettingWrites.clear()
            val pulsesBefore = power.pulses
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = null)),
                ensureOn = sc::ensureOn,
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteObservedLevel,
                publish = { published = it },
            )
            assertFalse("wake must fail while Stargate overlay refuses dismissal", delivered)
            assertEquals("must not publish ON to HA", null, published)
            assertTrue("no Android-only setting write while overlay is up", stargate.androidSettingWrites.isEmpty())
            assertEquals("no Android-only wakelock pulse while overlay is up", pulsesBefore, power.pulses)
            assertTrue("controller keeps OFF ownership for retry", sc.isIntendedOff())
            assertTrue("touch wake stays armed", wakeTap.armed)

            // Once Stargate accepts Ui.Screen.Set(on=true), wake succeeds and survives ACTION_TIME_TICK.
            stargate.refuseScreenSetOn = false
            assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
            assertFalse(stargate.overlayVisible)
            assertEquals(128, stargate.sysfs)
            stargate.fireTimeTick()
            assertEquals("minute tick does not re-blank after overlay dismissed", 128, stargate.sysfs)
            assertEquals(128, stargate.androidSetting)
        }
    }

    /**
     * Quirk 2 on external wake reconciliation (`reconcilePhysicalWake` / `reconcileObservedLit`):
     * if something lights sysfs externally while Stargate's overlay is still up, reconciling the wake
     * dismisses Stargate's overlay first so `ACTION_TIME_TICK` cannot re-blank it a minute later;
     * if Stargate refuses dismissal while reachable, reconciliation refuses to report the screen ON.
     */
    @Test fun externalWakeReconciliationDismissesStargateOverlayOrRefusesWhileReachable() {
        FakeStargateRpc(initialSysfs = 128, initialSetting = 128).use { stargate ->
            val config = newConfig()
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue(stargate.overlayVisible)

            // External actor lights sysfs behind Stargate's back while overlay is still up.
            stargate.sysfs = 128
            stargate.refuseScreenSetOn = true
            assertFalse("must not adopt wake while Stargate refuses to dismiss overlay", sc.reconcilePhysicalWake())
            assertTrue(sc.isIntendedOff())
            assertTrue(wakeTap.armed)

            // Once Stargate accepts dismissal, reconciliation clears the overlay and survives minute ticks.
            stargate.refuseScreenSetOn = false
            assertTrue(sc.reconcilePhysicalWake())
            assertFalse(sc.isIntendedOff())
            assertFalse("overlay must be dismissed", stargate.overlayVisible)
            stargate.fireTimeTick()
            assertEquals("minute tick leaves screen lit", 128, stargate.sysfs)
        }
    }

    /**
     * Quirk 2 on `sleepByVendor` undo: if `Ui.Screen.Set(on=false)` applied (overlay up, lost reply)
     * and the undo `Ui.Screen.Set(on=true)` also fails while Stargate is reachable, the app must NOT
     * run Android-only relight or hand off to Android screen-timeout while Stargate's overlay is up.
     */
    @Test fun sleepUndoDoesNotHandOffToAndroidSleepWhileReachableStargateOverlayIsUp() {
        FakeStargateRpc(initialSysfs = 128, initialSetting = 128).use { stargate ->
            stargate.loseScreenSetOffReply = true
            stargate.refuseScreenSetOn = true
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            stargate.androidSettingWrites.clear()
            sc.sleep()
            assertEquals(ScreenOff.VENDOR_RPC, sc.routeSelection().selected)
            assertEquals(ScreenController.REASON_VENDOR_UNRESOLVED, sc.routeSelection().reason)
            assertTrue("touch wake stays armed", wakeTap.armed)
            assertTrue("no Android-only setting write while overlay is up", stargate.androidSettingWrites.isEmpty())
            assertEquals("never handed off to Android screen timeout", 0, power.timeoutWrites)
        }
    }

    /**
     * Custody fence: after removal has restored the owner's `auto: true`, `relight` may still write
     * `brightness.level` but must not overwrite `auto` back to `false`.
     */
    @Test fun relightRespectsRemovalCustodyFenceForAutoBrightness() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128, initialAuto = true).use { stargate ->
            val config = newConfig()
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody())
            assertTrue(rpc.holdBrightness())
            assertFalse(stargate.autoBrightness)
            assertEquals("restored", rpc.restoreBrightness())
            assertTrue(stargate.autoBrightness)

            assertTrue(rpc.relight(128))
            assertTrue("owner's restored auto=true is preserved", stargate.autoBrightness)
            assertTrue("sysfs is still lit", stargate.sysfs > 0)
        }
    }

    /**
     * Step 1: Shelly's `auto_dim.enable` is captured before first disable, switched off alongside
     * `brightness.auto`, re-asserted by periodic hold and launcher restart even when `brightness.auto`
     * is already false and the level matches, and restored to the owner's original value on removal.
     */
    @Test fun autoDimIsDisabledReassertedOnLauncherRestartAndRestoredOnRemoval() {
        for (originalAutoDim in listOf(true, false)) {
            FakeStargateRpc(
                initialSysfs = 100,
                initialSetting = 100,
                initialAuto = false,
                initialAutoDim = originalAutoDim,
            ).use { stargate ->
                val storage = fakePreferences()
                val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
                val vendor = stargate.vendorScreen(config)
                val sc = ScreenController(
                    stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                    ScreenOff.VENDOR_RPC, nap = {}, vendor = vendor,
                )

                // Initial takeover disables brightness.auto_dim alongside brightness.auto, never top-level.
                assertTrue(vendor.holdBrightness())
                assertEquals(false, stargate.autoDimEnable)
                assertFalse(stargate.autoBrightness)
                assertTrue("must never send top-level auto_dim", stargate.setConfigPayloads.none { it.has("auto_dim") })
                assertTrue(
                    "must send auto_dim inside brightness",
                    stargate.setConfigPayloads.any { it.optJSONObject("brightness")?.optJSONObject("auto_dim")?.optBoolean("enable") == false },
                )

                // Launcher restarts / resets auto_dim back to true while brightness.auto stays false and level matches.
                stargate.autoDimEnable = true
                sc.holdAgainstVendor()
                assertEquals("periodic hold re-asserts auto_dim off", false, stargate.autoDimEnable)

                // Launcher restart via VendorServiceStarter onUp (holdBrightness) also re-asserts auto_dim off.
                stargate.autoDimEnable = true
                assertTrue(vendor.holdBrightness { sc.restoreLevelOverVendor() })
                assertEquals("launcher restart hold re-asserts auto_dim off", false, stargate.autoDimEnable)

                // Removal restores the owner's original brightness.auto_dim value and fences future runtime holds.
                val rpc = LocalRpcVendorScreen(stargate.port, Config(storage.instance).vendorBrightnessCustody())
                assertEquals("restored", rpc.restoreBrightness())
                assertEquals("owner's original auto_dim restored", originalAutoDim, stargate.autoDimEnable)
                assertTrue("restore must never send top-level auto_dim", stargate.setConfigPayloads.none { it.has("auto_dim") })
                assertFalse("removal fences subsequent holdBrightness", vendor.holdBrightness())
            }
        }
    }

    /** Top-level `auto_dim` is not a real Shelly key and must neither be read nor written; 2.5.4 omits `brightness.auto_dim`. */
    @Test fun topLevelAutoDimIsIgnoredAnd254ShapeWithoutAutoDimLeavesItAbsent() {
        FakeStargateRpc(
            initialSysfs = 100,
            initialSetting = 100,
            initialAuto = true,
            initialAutoDim = null,
            initialAutoOff = false,
            initialScreenSaver = false,
        ).use { stargate ->
            stargate.legacyTopLevelAutoDimEnable = true
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody())

            assertEquals("top-level auto_dim must not be parsed", null, rpc.autoDim())
            assertTrue(rpc.holdBrightness())
            assertFalse(stargate.autoBrightness)
            assertEquals("custody must not record absent brightness.auto_dim", null, config.vendorBrightnessCustody().readAutoDim())
            assertTrue("must never send top-level auto_dim", stargate.setConfigPayloads.none { it.has("auto_dim") })
            assertTrue("must not send brightness.auto_dim when absent", stargate.setConfigPayloads.none { it.optJSONObject("brightness")?.has("auto_dim") == true })
            assertEquals("restored", rpc.restoreBrightness())
            assertTrue(stargate.autoBrightness)
        }
    }

    /**
     * On locked firmware (>= 2.8.6), `screen_saver.enable` and `brightness.auto_off.enable` are
     * switched off only when present and on, saved durably first, re-asserted across periodic holds
     * and live 2.8.5 -> 2.8.7 updates, and restored on removal (or refused/fenced when restore fails).
     */
    @Test fun lockedFirmwareDisablesAndRestoresScreenSaverAndAutoOffOnlyWhenPresentAndOn() {
        // 1. Present and on on locked firmware: saved before writing, switched off, re-asserted, restored on removal.
        FakeStargateRpc(
            initialSysfs = 100,
            initialSetting = 100,
            initialAuto = true,
            initialAutoDim = true,
            initialAutoOff = true,
            initialScreenSaver = true,
        ).use { stargate ->
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val vendor = stargate.vendorScreen(config, isLockedFirmware = { true })
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.ACCESSIBILITY_LOCK, nap = {}, vendor = vendor,
            )

            // Commit failure must refuse BEFORE changing Shelly's settings.
            storage.commitsSucceed.set(false)
            assertFalse(vendor.holdBrightness())
            assertEquals(true, stargate.screenSaverEnable)
            assertEquals(true, stargate.autoOffEnable)
            assertTrue("no Ui.SetConfig sent when custody write fails", stargate.setConfigPayloads.isEmpty())
            storage.commitsSucceed.set(true)

            assertTrue(vendor.holdBrightness())
            assertEquals(false, stargate.autoBrightness)
            assertEquals(false, stargate.autoDimEnable)
            assertEquals(false, stargate.screenSaverEnable)
            assertEquals(false, stargate.autoOffEnable)
            assertEquals("active:true", config.vendorBrightnessCustody().readScreenSaver())
            assertEquals("active:true", config.vendorBrightnessCustody().readAutoOff())
            assertTrue(
                "must write brightness.auto_off.enable=false and screen_saver.enable=false without timeout",
                stargate.setConfigPayloads.any { payload ->
                    val ao = payload.optJSONObject("brightness")?.optJSONObject("auto_off")
                    val ss = payload.optJSONObject("screen_saver")
                    ao?.optBoolean("enable") == false && !ao.has("timeout") &&
                        ss?.optBoolean("enable") == false && !ss.has("timeout")
                },
            )

            // Periodic hold re-asserts screen_saver and auto_off if re-enabled.
            stargate.screenSaverEnable = true
            stargate.autoOffEnable = true
            sc.holdAgainstVendor()
            assertEquals(false, stargate.screenSaverEnable)
            assertEquals(false, stargate.autoOffEnable)

            // Relight never writes screen_saver or auto_off.
            stargate.setConfigPayloads.clear()
            assertTrue(vendor.relight(128))
            val relightPayload = stargate.setConfigPayloads.single()
            assertFalse(relightPayload.has("screen_saver"))
            assertFalse(relightPayload.getJSONObject("brightness").has("auto_off"))

            // Failed restore on screen_saver or auto_off refuses removal, keeps fence, and succeeds on retry.
            val rpc = LocalRpcVendorScreen(stargate.port, Config(storage.instance).vendorBrightnessCustody())
            stargate.refuseScreenSaverSetConfig = true
            assertEquals("unrestored", rpc.restoreBrightness())
            assertFalse("failed restore fences runtime hold", vendor.holdBrightness())
            stargate.refuseScreenSaverSetConfig = false
            stargate.refuseAutoOffSetConfig = true
            assertEquals("unrestored", rpc.restoreBrightness())
            stargate.refuseAutoOffSetConfig = false

            assertEquals("restored", rpc.restoreBrightness())
            assertEquals(true, stargate.autoBrightness)
            assertEquals(true, stargate.autoDimEnable)
            assertEquals(true, stargate.screenSaverEnable)
            assertEquals(true, stargate.autoOffEnable)
            assertFalse("completed restore fences runtime hold", vendor.holdBrightness())
        }

        // 2. Present but already off, or absent, on locked firmware: untouched in RPC and custody.
        for (present in listOf(true, false)) {
            FakeStargateRpc(
                initialSysfs = 100,
                initialSetting = 100,
                initialAuto = false,
                initialAutoDim = null,
                initialAutoOff = if (present) false else null,
                initialScreenSaver = if (present) false else null,
            ).use { stargate ->
                val storage = fakePreferences()
                val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
                val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody(), isLockedFirmware = { true })
                assertTrue(rpc.holdBrightness())
                assertEquals(null, config.vendorBrightnessCustody().readScreenSaver())
                assertEquals(null, config.vendorBrightnessCustody().readAutoOff())
                assertTrue(
                    "must not write screen_saver when absent or already off (present=$present)",
                    stargate.setConfigPayloads.none { it.has("screen_saver") },
                )
                assertTrue(
                    "must not write brightness.auto_off when absent or already off (present=$present)",
                    stargate.setConfigPayloads.none { it.optJSONObject("brightness")?.has("auto_off") == true },
                )
            }
        }

        // 3. Unlocked firmware (2.8.5) leaves screen_saver and auto_off untouched; live update to 2.8.7 disables & restores them.
        FakeStargateRpc(
            initialSysfs = 100,
            initialSetting = 100,
            initialAuto = false,
            initialAutoDim = true,
            initialAutoOff = true,
            initialScreenSaver = true,
        ).use { stargate ->
            var locked = false
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val vendor = stargate.vendorScreen(config, isLockedFirmware = { locked })
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = vendor,
            )

            assertTrue(vendor.holdBrightness())
            assertEquals("2.8.5 must leave screen_saver untouched", true, stargate.screenSaverEnable)
            assertEquals("2.8.5 must leave brightness.auto_off untouched", true, stargate.autoOffEnable)
            assertEquals(null, config.vendorBrightnessCustody().readScreenSaver())
            assertEquals(null, config.vendorBrightnessCustody().readAutoOff())
            assertEquals("2.8.5 periodic hold sees nothing active", false, vendor.vendorDimmerActive())

            // Live 2.8.5 -> 2.8.7 update while running: periodic hold switches them off and saves originals.
            locked = true
            sc.holdAgainstVendor()
            assertEquals(false, stargate.screenSaverEnable)
            assertEquals(false, stargate.autoOffEnable)
            assertEquals("active:true", config.vendorBrightnessCustody().readScreenSaver())
            assertEquals("active:true", config.vendorBrightnessCustody().readAutoOff())

            // Removal restores every saved value.
            val rpc = LocalRpcVendorScreen(stargate.port, Config(storage.instance).vendorBrightnessCustody())
            assertEquals("restored", rpc.restoreBrightness())
            assertEquals(true, stargate.autoDimEnable)
            assertEquals(true, stargate.screenSaverEnable)
            assertEquals(true, stargate.autoOffEnable)
        }

        // 4. Both custody keys are withheld from same-panel and cross-panel backup restores.
        val rows = listOf(
            io.panelassistant.android.persistence.ConfigVault.StateRow("config", "device_local_vendor_screen_saver_custody", "string", "active:true", 1L),
            io.panelassistant.android.persistence.ConfigVault.StateRow("config", "device_local_vendor_auto_off_custody", "string", "active:true", 1L),
        )
        for (samePanel in listOf(true, false)) {
            assertTrue(io.panelassistant.android.persistence.StateBackupPolicy.restorableRows(rows, samePanel).isEmpty())
        }
    }

    /**
     * Once captured on locked firmware, later holds must select only currently present and enabled
     * keys: if screensaver returns while auto_off disappeared (or vice versa), do not write the
     * unavailable setting.
     */
    @Test fun lockedFirmwareHoldOnlyWritesCurrentlyPresentEnabledKeysWhenSettingDisappears() {
        FakeStargateRpc(
            initialSysfs = 100,
            initialSetting = 100,
            initialAuto = false,
            initialAutoDim = true,
            initialAutoOff = true,
            initialScreenSaver = true,
        ).use { stargate ->
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody(), isLockedFirmware = { true })

            assertTrue(rpc.holdBrightness())
            assertEquals(false, stargate.screenSaverEnable)
            assertEquals(false, stargate.autoOffEnable)

            // Screensaver returns on, while auto_off has disappeared from Ui.GetConfig.
            stargate.screenSaverEnable = true
            stargate.autoOffEnable = null
            stargate.setConfigPayloads.clear()
            assertTrue("hold must succeed without writing vanished auto_off", rpc.holdBrightness())
            assertEquals(false, stargate.screenSaverEnable)
            assertEquals("vanished auto_off must stay absent", null, stargate.autoOffEnable)
            assertEquals(1, stargate.setConfigPayloads.size)
            val payload1 = stargate.setConfigPayloads.single()
            assertEquals(false, payload1.optJSONObject("screen_saver")?.optBoolean("enable"))
            assertFalse("must not send absent brightness.auto_off", payload1.getJSONObject("brightness").has("auto_off"))

            // Reverse: auto_off returns on while screen_saver disappeared.
            stargate.autoOffEnable = true
            stargate.screenSaverEnable = null
            stargate.setConfigPayloads.clear()
            assertTrue("hold must succeed without writing vanished screen_saver", rpc.holdBrightness())
            assertEquals(false, stargate.autoOffEnable)
            assertEquals("vanished screen_saver must stay absent", null, stargate.screenSaverEnable)
            val payload2 = stargate.setConfigPayloads.single()
            assertEquals(false, payload2.getJSONObject("brightness").optJSONObject("auto_off")?.optBoolean("enable"))
            assertFalse("must not send absent screen_saver", payload2.has("screen_saver"))

            // When both are present and already off, neither key is resent.
            stargate.screenSaverEnable = false
            stargate.autoOffEnable = false
            stargate.setConfigPayloads.clear()
            assertTrue(rpc.holdBrightness())
            val payload3 = stargate.setConfigPayloads.single()
            assertFalse("must not resend already-off screen_saver", payload3.has("screen_saver"))
            assertFalse("must not resend already-off brightness.auto_off", payload3.getJSONObject("brightness").has("auto_off"))
        }
    }

    /** A Shelly password refusal (HTTP 401) must fail holdBrightness cleanly without stopping the dashboard from opening. */
    @Test fun shellyPassword401RefusalDoesNotStopDashboardFromOpeningOnLockedFirmware() {
        FakeStargateRpc(
            initialSysfs = 100,
            initialSetting = 100,
            initialAuto = true,
            initialAutoOff = true,
            initialScreenSaver = true,
        ).use { stargate ->
            stargate.requireAuth = true
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody(), isLockedFirmware = { true })
            var onUpRan = 0
            var dashboardOpened = 0
            var holdResult: Boolean? = null
            val service = io.panelassistant.android.device.VendorService(
                io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE,
                "${io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE}.activities.MainActivity",
                stargate.port,
            )
            val starter = VendorServiceStarter(
                service = service,
                seams = object : VendorServiceStarter.Seams {
                    override fun listening(port: Int) = true
                    override fun canDrawOverlays() = true
                    override fun interactive() = true
                    override fun addCover() = true
                    override fun removeCover() {}
                    override fun startVendor(service: io.panelassistant.android.device.VendorService) { error("must not start Stargate") }
                    override fun bringDashboardBack() { dashboardOpened++ }
                    override fun dashboardInFront() = true
                    override fun now() = 0L
                    override fun sleep(ms: Long) {}
                    override fun stopping() = false
                },
                executor = { it.run() },
                onUp = {
                    onUpRan++
                    holdResult = rpc.holdBrightness()
                },
                allowLaunch = { candidate -> io.panelassistant.android.effectiveVendorServiceForStartup(candidate, "2.8.7-ae4f77ca9") != null },
                openDashboardOnLockedHome = { candidate ->
                    io.panelassistant.android.shouldOpenDashboardAboveLockedVendorHome(
                        candidate,
                        "2.8.7-ae4f77ca9",
                        io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE,
                        homeHandedBack = false,
                    )
                },
            )

            starter.request(atServiceStart = true)
            assertEquals(1, onUpRan)
            assertEquals("HTTP 401 password refusal must return false from holdBrightness", false, holdResult)
            assertEquals("HTTP 401 refusal must not stop dashboard from opening", 1, dashboardOpened)
            assertEquals("must not record screen_saver custody on 401", null, config.vendorBrightnessCustody().readScreenSaver())
            assertEquals("must not record auto_off custody on 401", null, config.vendorBrightnessCustody().readAutoOff())
            assertEquals(true, stargate.screenSaverEnable)
            assertEquals(true, stargate.autoOffEnable)
        }
    }

    /**
     * An existing installation upgrading to this build has `brightness` custody = "unknown" (never guessed),
     * but `auto_dim` was never touched by earlier versions so its owner value is still captured and restored.
     */
    @Test fun upgradedPanelWithUnknownBrightnessStillCapturesAndRestoresAutoDim() {
        FakeStargateRpc(initialSysfs = 100, initialSetting = 100, initialAuto = false, initialAutoDim = true).use { stargate ->
            val storage = fakePreferences(mapOf("panel_id" to "existing"))
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody())

            assertTrue(rpc.holdBrightness())
            assertEquals(false, stargate.autoDimEnable)
            assertEquals("unknown", rpc.restoreBrightness())
            assertEquals("original auto_dim=true restored even when brightness was unknown", true, stargate.autoDimEnable)
            assertFalse("removal fences subsequent holdBrightness", rpc.holdBrightness())
        }
    }

    /** If Stargate refuses to restore `auto_dim` on removal, removal fails with unrestored and keeps the fence. */
    @Test fun failedAutoDimRestoreRefusesRemovalAndPreservesOriginalForRetry() {
        FakeStargateRpc(initialSysfs = 100, initialSetting = 100, initialAuto = false, initialAutoDim = true).use { stargate ->
            val storage = fakePreferences()
            val config = Config(storage.instance).also { it.initializeVendorBrightnessCustody() }
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody())

            assertTrue(rpc.holdBrightness())
            assertEquals(false, stargate.autoDimEnable)

            stargate.refuseAutoDimSetConfig = true
            assertEquals("unrestored", rpc.restoreBrightness())
            assertFalse("failed restore fences runtime hold", rpc.holdBrightness())

            stargate.refuseAutoDimSetConfig = false
            assertEquals("restored", rpc.restoreBrightness())
            assertEquals(true, stargate.autoDimEnable)
        }
    }

    @Test fun autoDimCustodyKeyIsWithheldFromBackupRestore() {
        val rows = listOf(io.panelassistant.android.persistence.ConfigVault.StateRow(
            "config", "device_local_vendor_auto_dim_custody", "string", "active:true", 1L,
        ))
        for (samePanel in listOf(true, false)) {
            assertTrue(io.panelassistant.android.persistence.StateBackupPolicy.restorableRows(rows, samePanel).isEmpty())
        }
    }

    /**
     * Unreadable sysfs + `Ui.Screen.Set(on=true)` ACK/no-op + refused `Ui.SetConfig` relight:
     * the app cannot prove the backlight lit and must refuse to publish ON.
     */
    @Test fun unreadableSysfsRefusesToPublishOnWhenUiSetConfigRelightFails() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128).use { stargate ->
            stargate.overlayVisible = false
            stargate.sysfsReadable = false
            stargate.androidDrivesSysfs = false
            stargate.refuseSetConfig = true
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = null)),
                ensureOn = sc::ensureOn,
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteObservedLevel,
                publish = { published = it },
            )
            assertFalse("must not publish ON when sysfs is unreadable and Ui.SetConfig relight failed", delivered)
            assertEquals(null, published)
        }
    }

    /**
     * After a process replacement, durable OFF has `appliedOffRoute == null` (only `displacedOnLevel`
     * survives). While Stargate is reachable and refuses `Ui.Screen.Set(on=true)`, neither `ensureOn`
     * nor `restoreLevelOverVendor` may run an Android-only wake behind the active overlay.
     */
    @Test fun postReplacementInheritedOffNeverRunsAndroidOnlyWakeWhileStargateReachable() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128).use { stargate ->
            stargate.overlayVisible = true
            stargate.refuseScreenSetOn = true
            val config = newConfig()
            val power = FakeScreenPower()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {},
                displacedTimeout = InMemoryDisplacedScreenTimeout(displacedOnLevel = 128),
                vendor = stargate.vendorScreen(config),
            )
            stargate.androidSettingWrites.clear()
            val pulsesBefore = power.pulses

            sc.restoreLevelOverVendor()
            assertTrue("restoreLevelOverVendor must not write Android setting while overlay refuses", stargate.androidSettingWrites.isEmpty())
            assertEquals(pulsesBefore, power.pulses)

            assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
            assertTrue("ensureOn must not write Android setting while overlay refuses", stargate.androidSettingWrites.isEmpty())
            assertEquals(pulsesBefore, power.pulses)
        }
    }

    /**
     * Lock-ordering safety: `ScreenController.wake()` (holding `ScreenController`'s monitor and calling
     * `vendor.relight`) and `vendor.holdBrightness { sc.restoreLevelOverVendor() }` (holding `CUSTODY_LOCK`
     * then acquiring `ScreenController`'s monitor) must never deadlock when running concurrently.
     */
    @Test fun concurrentWakeRelightAndVendorHoldDoNotDeadlock() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128, initialAuto = false, initialAutoDim = true).use { stargate ->
            val config = newConfig()
            val vendor = stargate.vendorScreen(config)
            assertTrue(vendor.holdBrightness())
            stargate.overlayVisible = false
            stargate.androidDrivesSysfs = false

            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = vendor,
            )
            val holdEnteredRpc = java.util.concurrent.CountDownLatch(1)
            val wakeEnteredRelight = java.util.concurrent.CountDownLatch(1)
            stargate.onSetConfig = { json ->
                val hasLevel = json.optJSONObject("brightness")?.has("level") == true
                if (!hasLevel) {
                    holdEnteredRpc.countDown()
                    check(wakeEnteredRelight.await(5, java.util.concurrent.TimeUnit.SECONDS))
                } else {
                    wakeEnteredRelight.countDown()
                }
            }
            val pool = Executors.newFixedThreadPool(2)
            try {
                val holdFuture = pool.submit<Boolean> { vendor.holdBrightness { sc.restoreLevelOverVendor() } }
                assertTrue(holdEnteredRpc.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val wakeFuture = pool.submit<Boolean> { sc.wake() }
                assertTrue("wake must complete without deadlocking on CUSTODY_LOCK", wakeFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue("holdBrightness must complete without deadlocking on ScreenController monitor", holdFuture.get(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                wakeEnteredRelight.countDown()
                pool.shutdownNow()
            }
        }
    }

    /** Periodic `holdAgainstVendor()` checks both auto-brightness and auto-dim with a single `Ui.GetConfig` RPC. */
    @Test fun periodicHoldUsesOneUiGetConfigReadWhenIdle() {
        FakeStargateRpc(initialSysfs = 128, initialSetting = 128, initialAuto = false, initialAutoDim = false).use { stargate ->
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            stargate.rpcCalls.clear()
            sc.holdAgainstVendor()
            assertEquals(listOf("Ui.GetConfig"), stargate.rpcCalls)
        }
    }

    /**
     * Explicit brightness on wake: waking a dark panel with an explicit HA level passes that target
     * level directly into `ensureOn(command.brightness)` so `Ui.SetConfig` relights straight to HA's
     * requested level instead of the stale `savedLevel`.
     */
    @Test fun explicitBrightnessOnDarkWakeRelightsDirectlyToRequestedLevel() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 100).use { stargate ->
            stargate.overlayVisible = false
            stargate.androidDrivesSysfs = false
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            sc.noteLevel(100)
            val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                cmd,
                ensureOn = { sc.ensureOn(cmd.brightness) },
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertTrue(delivered)
            assertEquals(204, published)
            assertEquals("Ui.SetConfig relit directly to 80% (204), not stale 39% (100)", 80, stargate.configuredLevelPct)
            assertEquals(204, stargate.sysfs)
        }
    }

    /** `relight` only writes `brightness.level` and never `auto` or `auto_dim`, so it cannot race `restoreBrightness`. */
    @Test fun relightNeverWritesAutoOrAutoDimPreferences() {
        FakeStargateRpc(initialSysfs = 0, initialSetting = 128, initialAuto = true, initialAutoDim = true).use { stargate ->
            val config = newConfig()
            val rpc = LocalRpcVendorScreen(stargate.port, config.vendorBrightnessCustody())
            assertTrue(rpc.holdBrightness())
            stargate.setConfigPayloads.clear()
            assertTrue(rpc.relight(128))
            assertEquals(1, stargate.setConfigPayloads.size)
            val payload = stargate.setConfigPayloads.single()
            assertFalse("relight must never send top-level auto_dim", payload.has("auto_dim"))
            assertFalse("relight must never send brightness.auto_dim", payload.getJSONObject("brightness").has("auto_dim"))
            assertFalse("relight must never send brightness.auto", payload.getJSONObject("brightness").has("auto"))
            assertEquals(50, payload.getJSONObject("brightness").getInt("level"))
        }
    }

    /**
     * When Stargate's overlay was up and `Ui.Screen.Set(on=true)` dismisses it to Stargate's older
     * level (e.g. 153) while Android setting writes are ineffective, the app still writes HA's
     * requested level (204) via `Ui.SetConfig` so physical sysfs matches what HA publishes.
     */
    @Test fun overlayDismissalWithIneffectiveAndroidWritesStillSetsRequestedLevelViaUiSetConfig() {
        FakeStargateRpc(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.androidDrivesSysfs = false
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue(stargate.overlayVisible)
            assertEquals(0, stargate.sysfs)

            val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                cmd,
                ensureOn = { sc.ensureOn(cmd.brightness) },
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertTrue(delivered)
            assertEquals(204, published)
            assertFalse(stargate.overlayVisible)
            assertEquals("physical sysfs must match HA's requested level 204, not Stargate's old 153", 204, stargate.sysfs)
            assertEquals(80, stargate.configuredLevelPct)
        }
    }

    /**
     * When Stargate dismisses its overlay to its old level (153), Android writes are ineffective,
     * and Stargate refuses `Ui.SetConfig` for the requested level (204), the wake must fail so
     * Home Assistant never publishes 204 while the panel stays at 153.
     */
    @Test fun overlayDismissalWithRefusedLevelRpcNeverPublishesWrongBrightness() {
        FakeStargateRpc(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.androidDrivesSysfs = false
            stargate.refuseSetConfig = true
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue(stargate.overlayVisible)
            assertEquals(0, stargate.sysfs)

            val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                cmd,
                ensureOn = { sc.ensureOn(cmd.brightness) },
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertFalse("must not publish 204 while physical sysfs stayed at 153", delivered)
            assertEquals(null, published)
            assertEquals(153, stargate.sysfs)
            assertEquals("commanded setting matches actual physical node so later reconciliation reports 153", 153, stargate.androidSetting)
            assertTrue("later reconciliation adopts physical lit at 153", sc.reconcilePhysicalWake())
            assertEquals(153, stargate.androidSetting)
        }
    }

    /** Lost wake reply on an unreachable vendor still refuses to publish 204 while physical sysfs stays at 153. */
    @Test fun lostWakeReplyWithIneffectiveAndroidWritesNeverPublishesWrongBrightness() {
        val backlight = object : Backlight {
            var setting = 153
            override fun getBrightness(): Int = 153
            override fun getCommanded(): Int = setting
            override fun setBrightness(level: Int) { setting = level.coerceIn(1, 255) }
            override fun setBrightnessRaw(level: Int) { setting = level.coerceIn(0, 255) }
        }
        val unreachable = object : VendorScreen {
            var node = 153
            override fun set(on: Boolean): Boolean {
                if (!on) { node = 0; return true }
                // Lost wake reply: panel relit to old 153, reply dropped.
                node = 153
                return false
            }
            override fun level(): Int = node
            override fun holdBrightness(): Boolean = false
            override fun reachable(): Boolean = false
        }
        val sc = ScreenController(
            backlight, FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
            ScreenOff.VENDOR_RPC, nap = {}, vendor = unreachable,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(0, unreachable.node)
        val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
        var published: Int? = null
        val delivered = ScreenCommandPolicy.executeOn(
            cmd,
            ensureOn = { sc.ensureOn(cmd.brightness) },
            setBrightness = { true },
            commandedLevel = { backlight.setting },
            noteLevel = sc::noteLevel,
            publish = { published = it },
        )
        assertFalse("lost wake reply must not publish 204 when physical node is 153", delivered)
        assertEquals(null, published)
        assertEquals("commanded setting restored to physical 153", 153, backlight.setting)
    }

    /**
     * When an explicit wake (204) fails with the backlight still at 0 (overlay flag false, no-op ACK,
     * refused Ui.SetConfig, ineffective Android writes), the previous commanded setting (153) is
     * restored so a later external relight at 153 reconciles and publishes 153, never rejected 204.
     */
    @Test fun failedZeroNodeExplicitWakeRestoresPreviousSettingForLaterReconciliation() {
        FakeStargateRpc(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.androidDrivesSysfs = false
            stargate.refuseSetConfig = true
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            // Overlay flag lost while node stays 0 -> Ui.Screen.Set(on=true) is a no-op and Ui.SetConfig is refused.
            stargate.overlayVisible = false
            assertEquals(0, stargate.sysfs)

            val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                cmd,
                ensureOn = { sc.ensureOn(cmd.brightness) },
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertFalse("must fail wake at node 0", delivered)
            assertEquals(null, published)
            assertEquals(0, stargate.sysfs)
            assertEquals("previous setting 153 restored on failed zero-node wake", 153, stargate.androidSetting)

            // Later external relight at 153 reconciles and reads 153, not rejected 204.
            stargate.sysfs = 153
            assertTrue(sc.reconcilePhysicalWake())
            assertEquals(153, stargate.androidSetting)
        }
    }

    /**
     * When Stargate's minute tick previously zeroed Settings.System.screen_brightness (0), a failed
     * explicit wake (204) at node 0 rolls back to savedLevel (153) so later reconciliation never
     * publishes the rejected 204.
     */
    @Test fun failedZeroNodeWakeAfterMinuteTickZeroedSettingRollsBackToSavedLevel() {
        FakeStargateRpc(initialSysfs = 153, initialSetting = 153).use { stargate ->
            stargate.androidDrivesSysfs = false
            stargate.refuseSetConfig = true
            val config = newConfig()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            // Simulate Stargate ACTION_TIME_TICK zeroing Settings.System, then overlay flag lost at node 0.
            stargate.androidSetting = 0
            stargate.overlayVisible = false
            assertEquals(0, stargate.sysfs)

            val cmd = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = 204))
            var published: Int? = null
            val delivered = ScreenCommandPolicy.executeOn(
                cmd,
                ensureOn = { sc.ensureOn(cmd.brightness) },
                setBrightness = { true },
                commandedLevel = { stargate.androidSetting },
                noteLevel = sc::noteLevel,
                publish = { published = it },
            )
            assertFalse("must fail wake at node 0", delivered)
            assertEquals(null, published)
            assertEquals("rolls back to savedLevel 153 even after tick zeroed setting", 153, stargate.androidSetting)

            stargate.sysfs = 153
            assertTrue(sc.reconcilePhysicalWake())
            assertEquals(153, stargate.androidSetting)
        }
    }

    /**
     * Shelly with authentication/password enabled answers HTTP 401 on loopback while the backlight
     * still reads lit: nothing was blanked, so `sleepByVendor` must take the Android-sleep fallback
     * (never leaving a lit panel stuck with a frozen dashboard and armed touch overlay).
     */
    @Test fun shellyPassword401OnLitPanelFallsBackToAndroidSleep() {
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            stargate.requireAuth = true
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakingPower = object : io.panelassistant.android.platform.ScreenPower by power {
                override fun pulseWake() { power.pulseWake(); power.interactive = true }
            }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), wakingPower, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals(ScreenOff.SCREEN_TIMEOUT, sc.routeSelection().selected)
            assertFalse("Android sleeps via fallback", power.interactive)
            assertFalse("wake overlay is disarmed once handed to Android sleep", wakeTap.armed)
            assertTrue("no undo Ui.Screen.Set(on=true) needed after explicit refusal", stargate.rpcCalls.none { it.contains("on=true") })
            assertTrue(sc.wake())
            assertTrue("panel wakes cleanly", power.interactive)
            assertFalse(sc.isIntendedOff())
        }
    }

    /**
     * Explicit JSON RPC error body on `Ui.Screen.Set(on=false)` while the backlight reads lit
     * likewise proves Stargate refused without raising its overlay, so Android sleep takes over.
     */
    @Test fun rpcErrorBodyRefusalOnLitPanelFallsBackToAndroidSleep() {
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            stargate.refuseScreenSetOff = true
            stargate.refuseScreenSetOn = true
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals(ScreenOff.SCREEN_TIMEOUT, sc.routeSelection().selected)
            assertFalse("Android sleeps via fallback", power.interactive)
            assertFalse("wake overlay is disarmed", wakeTap.armed)
        }
    }

    /**
     * Explicit HTTP 401 when the backlight is already dark or unreadable must NOT hand off to
     * Android sleep while Stargate is reachable and cannot confirm dismissal.
     */
    @Test fun shellyPassword401WhileDarkOrUnreadableDoesNotHandOffToAndroidSleep() {
        for (readable in listOf(true, false)) {
            FakeStargateRpc(initialSysfs = if (readable) 0 else 150, initialSetting = 150).use { stargate ->
                stargate.sysfsReadable = readable
                stargate.requireAuth = true
                val config = newConfig()
                val power = FakeScreenPower().apply { canWrite = true }
                val wakeTap = FakeWakeTap()
                val sc = ScreenController(
                    stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                    ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
                )
                sc.sleep()
                assertEquals(ScreenOff.VENDOR_RPC, sc.routeSelection().selected)
                assertEquals(ScreenController.REASON_VENDOR_UNRESOLVED, sc.routeSelection().reason)
                assertTrue("touch wake stays armed (readable=$readable)", wakeTap.armed)
                assertEquals("no Android sleep handoff (readable=$readable)", 0, power.timeoutWrites)
            }
        }
    }

    /**
     * True lost HTTP reply (connection closed with no response while Stargate stays reachable) may
     * have raised the overlay even if sysfs still reads lit (e.g. fading out): keep the 2a8470cb6
     * unresolved guard and never hand off to Android sleep or write Android settings.
     */
    @Test fun trueLostReplyOnLitPanelKeepsUnresolvedGuardWithoutAndroidSleep() {
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            stargate.dropScreenSetReply = true
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            stargate.androidSettingWrites.clear()
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertEquals(ScreenOff.VENDOR_RPC, sc.routeSelection().selected)
            assertEquals(ScreenController.REASON_VENDOR_UNRESOLVED, sc.routeSelection().reason)
            assertTrue("touch wake stays armed", wakeTap.armed)
            assertTrue("visible dashboard stays running while lit", BuiltinDashboard.screenAwakeNow)
            assertTrue("no Android-only setting write", stargate.androidSettingWrites.isEmpty())
            assertEquals("no Android sleep handoff", 0, power.timeoutWrites)

            // Once Stargate answers again while the panel is still lit (even at Stargate's own level),
            // periodic hold resolves the unresolved off, restores the app's level, and disarms the tap.
            stargate.sysfs = 128
            stargate.dropScreenSetReply = false
            sc.holdAgainstVendor()
            assertFalse("unresolved lit off cleared once vendor answers", sc.isIntendedOff())
            assertFalse("wake overlay disarmed once resolved", wakeTap.armed)
            assertFalse("vendor overlay dismissed", stargate.overlayVisible)
            assertEquals("app's level restored over vendor's own", 150, stargate.sysfs)
        }
    }

    /**
     * When external-lit reconciliation dismisses Stargate's overlay on a panel Stargate lit at its
     * own level (128 vs app setting 150), it puts the app's commanded level back before reporting ON.
     */
    @Test fun reconcileObservedLitRestoresCommandedLevelOverVendorsOwn() {
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            val config = newConfig()
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), FakeScreenPower(), FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals(0, stargate.sysfs)
            stargate.sysfs = 128
            assertTrue(sc.reconcileObservedLit(sc.currentOffGeneration()))
            assertFalse(sc.isIntendedOff())
            assertFalse(wakeTap.armed)
            assertEquals("commanded 150 restored over vendor's 128", 150, stargate.sysfs)
        }
    }

    /**
     * When a previous vendor off may still have Stargate's screen-off overlay up (either after a
     * lost OFF reply while lit, or after a confirmed off whose sysfs was lit externally behind the
     * overlay), a repeat OFF that receives HTTP 401 must NOT bypass undo or hand off to Android
     * sleep: doing so would disarm the wake overlay while Stargate's minute tick can still blank it.
     */
    @Test fun repeatOff401WithPriorVendorOverlayKeepsUnresolvedGuardWithoutAndroidSleep() {
        // Case 1: first OFF loses its reply while Stargate raised its overlay and sysfs still reads lit.
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            stargate.dropScreenSetReply = true
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertTrue("first off raised Stargate's overlay", stargate.overlayVisible)
            assertTrue(sc.isIntendedOff())

            // Repeat OFF receives HTTP 401 while still lit: must stay on undo/unresolved path.
            stargate.dropScreenSetReply = false
            stargate.requireAuth = true
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertEquals(ScreenOff.VENDOR_RPC, sc.routeSelection().selected)
            assertEquals(ScreenController.REASON_VENDOR_UNRESOLVED, sc.routeSelection().reason)
            assertTrue("touch wake stays armed while prior overlay may be up", wakeTap.armed)
            assertEquals("no Android sleep handoff behind prior overlay", 0, power.timeoutWrites)
            assertTrue("Android stays interactive", power.interactive)
        }

        // Case 2: confirmed vendor OFF whose sysfs was lit externally behind Stargate's overlay, then 401 repeat OFF.
        FakeStargateRpc(initialSysfs = 150, initialSetting = 150).use { stargate ->
            val config = newConfig()
            val power = FakeScreenPower().apply { canWrite = true }
            val wakeTap = FakeWakeTap()
            val sc = ScreenController(
                stargate.backlight(), power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
                ScreenOff.VENDOR_RPC, nap = {}, vendor = stargate.vendorScreen(config),
            )
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue(stargate.overlayVisible)
            stargate.sysfs = 128
            stargate.requireAuth = true

            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertEquals(ScreenOff.VENDOR_RPC, sc.routeSelection().selected)
            assertEquals(ScreenController.REASON_VENDOR_UNRESOLVED, sc.routeSelection().reason)
            assertTrue("touch wake stays armed while prior overlay is up", wakeTap.armed)
            assertEquals("no Android sleep handoff", 0, power.timeoutWrites)
        }
    }
}
