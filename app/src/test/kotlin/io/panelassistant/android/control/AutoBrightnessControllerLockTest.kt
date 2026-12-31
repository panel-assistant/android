package io.panelassistant.android.control

import io.panelassistant.android.testsupport.scratchDirectory

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import io.panelassistant.android.Config
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller monitor is never held across the seven-day baseline fit or the helper backlight write,
 * and a result computed from state that has since been superseded is discarded rather than applied.
 * Every blocking point is a latch the test owns, so nothing here depends on timing except the bound
 * on how long a call that must not wait is allowed to take.
 */
class AutoBrightnessControllerLockTest {
    private val closeables = mutableListOf<() -> Unit>()

    @After fun tearDown() = closeables.asReversed().forEach { it() }

    @Test(timeout = 30_000)
    fun `setHaSourceAvailable returns while a tick is blocked inside the helper write`() {
        val h = harness()
        h.controller.submitPanelLux(LUX)
        assertTrue("the tick reaches the helper backlight write", h.helper.entered.await(5, TimeUnit.SECONDS))

        returnsPromptly("setHaSourceAvailable(true)") { h.controller.setHaSourceAvailable(true) }
        returnsPromptly("setHaSourceAvailable(false)") { h.controller.setHaSourceAvailable(false) }
        assertEquals("still inside the helper write", 1, h.helper.writes.size)
    }

    @Test(timeout = 30_000)
    fun `setHaSourceAvailable never waits for the controller monitor`() {
        val h = harness()
        synchronized(h.controller) {
            returnsPromptly("setHaSourceAvailable(true)") { h.controller.setHaSourceAvailable(true) }
            returnsPromptly("setHaSourceAvailable(false)") { h.controller.setHaSourceAvailable(false) }
        }
    }

    @Test(timeout = 30_000)
    fun `Home Assistant availability hands its evaluation to the controller thread`() {
        val ticked = CountDownLatch(1)
        val h = harness(haEntity = "sensor.room_lux", wallClockMs = { ticked.countDown(); System.currentTimeMillis() })
        h.helper.release.countDown()
        h.controller.submitHaLux(LUX)
        assertTrue("a tick reads the unavailable source", ticked.await(5, TimeUnit.SECONDS))
        h.controller.status() // the monitor round trip: that tick has finished with the source unavailable
        assertEquals("an unavailable source is not evaluated", 0, h.helper.writes.size)

        h.controller.setHaSourceAvailable(true)

        assertTrue("availability starts an evaluation", h.helper.awaitWrites(1))
    }

    @Test(timeout = 30_000)
    fun `a write superseded while inside the helper write is not recorded and current state is re-asserted`() {
        val h = harness()
        h.controller.submitPanelLux(LUX)
        assertTrue(h.helper.entered.await(5, TimeUnit.SECONDS))
        val automatic = h.helper.writes.single()
        val manual = if (automatic > 128) 20 else 240

        returnsPromptly("noteExternalBrightness") {
            assertTrue(h.controller.noteExternalBrightness(manual, BrightnessPreferenceOrigin.PANEL_CONTROLS))
        }
        h.helper.release.countDown()

        assertTrue("current state is re-asserted after the superseded write", h.helper.awaitWrites(2))
        val reasserted = h.helper.writes[1]
        assertTrue("re-asserted $reasserted tracks the manual level $manual", abs(reasserted - manual) < 4)
        assertEquals("the superseded $automatic is not recorded as applied", reasserted, h.controller.status().appliedTarget)
    }

    @Test(timeout = 30_000)
    fun `a result superseded by a manual level before its write is never written`() {
        val (h, gate) = blockedBeforeWrite()
        returnsPromptly("noteExternalBrightness") {
            assertTrue(h.controller.noteExternalBrightness(240, BrightnessPreferenceOrigin.PANEL_CONTROLS))
        }
        gate.release()

        assertTrue(gate.awaitDone(1))
        assertEquals("the superseded automatic target never reaches the helper", emptyList<Int>(), h.helper.writes.toList())
        assertEquals(240, h.controller.status().appliedTarget)
    }

    @Test(timeout = 30_000)
    fun `first low brightness after dark restart on low-floor panel replaces older choice while visible nudges stay ignored`() {
        val nowWall = AtomicLong(1_700_000_000_000L)
        val nowElapsed = AtomicLong(60_000L)
        var liveSetting = 0
        val setting = object : BrightnessSetting {
            override fun read(): Int = liveSetting
            override fun write(value: Int): Boolean { liveSetting = value; return true }
        }
        val sourceId = harness(haEntity = "sensor.room_lux", minVisible = 1).controller.status().sourceId
        val store = MemoryPreferenceStore().apply {
            save(
                ManualBrightnessPreferenceRecord(
                    requestedLevel = 200,
                    autoTargetAtStart = 128,
                    origin = BrightnessPreferenceOrigin.PANEL_CONTROLS,
                    startedWallMs = nowWall.get() - 20_000L,
                    startedElapsedMs = nowElapsed.get() - 20_000L,
                    bootCount = 1,
                    modelContextKey = "site:unknown",
                    ambientSourceKey = sourceId,
                ),
            )
        }
        val h = harness(
            haEntity = "sensor.room_lux",
            wallClockMs = nowWall::get,
            store = store,
            clock = nowElapsed::get,
            setting = setting,
            minVisible = 1,
        )
        assertEquals(200, h.controller.status().manualPreference.requestedLevel)
        assertTrue(
            "first HA brightness 2 from dark 0 on a minVisible=1 panel must replace older 200",
            h.controller.noteExternalBrightness(2, BrightnessPreferenceOrigin.HOME_ASSISTANT),
        )
        val afterFirst = h.controller.status().manualPreference
        assertTrue(afterFirst.active)
        assertEquals(2, afterFirst.requestedLevel)

        // Once lit at 2 and past the refine window, a +1 visible nudge must stay ignored.
        liveSetting = 2
        nowWall.addAndGet(15_000L)
        nowElapsed.addAndGet(15_000L)
        assertFalse(
            "visible +1 nudge from 2 to 3 must stay inside deadband",
            h.controller.noteExternalBrightness(3, BrightnessPreferenceOrigin.HOME_ASSISTANT),
        )
        assertEquals(2, h.controller.status().manualPreference.requestedLevel)

        // Restarting already lit at 2 (not dark): a +1 visible nudge from 2 to 3 must stay ignored.
        val litHarness = harness(
            haEntity = "sensor.room_lux",
            wallClockMs = nowWall::get,
            store = MemoryPreferenceStore(),
            clock = nowElapsed::get,
            setting = setting,
            minVisible = 1,
        )
        assertFalse(
            "visible +1 nudge after lit restart must stay inside deadband",
            litHarness.controller.noteExternalBrightness(3, BrightnessPreferenceOrigin.HOME_ASSISTANT),
        )
        assertFalse(litHarness.controller.status().manualPreference.active)
    }

    @Test(timeout = 30_000)
    fun `a result superseded by resuming full auto before its write is never written`() {
        val (h, gate) = blockedBeforeWrite()
        returnsPromptly("resumeFullAuto") { h.controller.resumeFullAuto() }
        gate.release()

        assertTrue("the resumed evaluation reaches the actuator", gate.awaitDone(2))
        assertEquals("only the resumed evaluation writes", 1, h.helper.writes.size)
    }

    @Test(timeout = 30_000)
    fun `a result superseded by a history reset before its write is never written`() {
        val (h, gate) = blockedBeforeWrite()
        returnsPromptly("resetHistory") { h.controller.resetHistory() }
        gate.release()

        assertTrue("the reset evaluation reaches the actuator", gate.awaitDone(2))
        assertEquals("only the reset evaluation writes", 1, h.helper.writes.size)
    }

    @Test(timeout = 30_000)
    fun `a result superseded by close before its write is never written`() {
        val (h, gate) = blockedBeforeWrite()
        returnsPromptly("closeAndJoin") { h.controller.closeAndJoin(timeoutMs = 100L) }
        gate.release()

        assertTrue(gate.awaitDone(1))
        assertEquals("a closed controller writes nothing", emptyList<Int>(), h.helper.writes.toList())
    }

    @Test(timeout = 30_000)
    fun `an evaluation superseded during its baseline fit is discarded and repeated`() {
        val fit = BlockingFit()
        val gateCalls = AtomicInteger()
        val h = harness(baselineCache = fit.cache, actuationGate = { action -> gateCalls.incrementAndGet(); action(); true })
        h.helper.release.countDown()
        h.controller.submitPanelLux(LUX)
        assertTrue("the first fit runs", fit.entered.await(5, TimeUnit.SECONDS))

        returnsPromptly("resetHistory") { h.controller.resetHistory() }
        fit.release.countDown()

        assertTrue("the repeated evaluation writes", h.helper.awaitWrites(1))
        assertEquals("the superseded evaluation never reached the actuator", 1, gateCalls.get())
        assertEquals(2, fit.count.get())
        assertEquals(1, h.helper.writes.size)
    }

    @Test(timeout = 30_000)
    fun `an evaluation superseded by a manual level during its fit is repeated`() {
        val fit = BlockingFit()
        val h = harness(baselineCache = fit.cache)
        h.helper.release.countDown()
        h.controller.submitPanelLux(LUX)
        assertTrue("the first fit runs", fit.entered.await(5, TimeUnit.SECONDS))

        returnsPromptly("noteExternalBrightness") {
            // Nothing is applied yet, so name the prior level or the capture sees no change to record.
            assertTrue(h.controller.noteExternalBrightness(240, BrightnessPreferenceOrigin.PANEL_CONTROLS, priorAppliedLevel = 100))
        }
        fit.release.countDown()

        assertNotNull("the discarded evaluation is repeated", awaitValue { h.controller.status().automaticTarget })
        assertEquals(2, fit.count.get())
    }

    @Test(timeout = 30_000)
    fun `consecutive evaluations reuse one baseline fit`() {
        val fits = AtomicInteger()
        val cache = AdaptiveBaselineCache { now, rows, zone, location, fallback ->
            fits.incrementAndGet()
            AdaptiveAmbientModel.estimate(now, rows, zone, location, fallback)
        }
        val h = harness(baselineCache = cache)
        h.helper.release.countDown()
        h.controller.submitPanelLux(LUX)
        assertTrue(h.helper.awaitWrites(1))

        h.controller.resumeFullAuto()

        assertTrue("the forced evaluation writes", h.helper.awaitWrites(2))
        assertEquals("the second evaluation reused the stored fit", 1, fits.get())
    }

    @Test(timeout = 30_000)
    fun `close does not interrupt a tick inside the helper write`() {
        val h = harness()
        h.controller.submitPanelLux(LUX)
        assertTrue(h.helper.entered.await(5, TimeUnit.SECONDS))

        assertFalse("the in-flight write outlives the close bound", h.controller.closeAndJoin(timeoutMs = 200L))
        h.helper.release.countDown()

        assertTrue(h.helper.exited.await(5, TimeUnit.SECONDS))
        assertFalse("a helper write is never interrupted by teardown", h.helper.interrupted.get())
    }

    @Test(timeout = 30_000)
    fun `close closes ambient history even while a write outlasts the close bound`() {
        val historyExecutor = Executors.newSingleThreadScheduledExecutor()
        val h = harness(historyExecutor = historyExecutor)
        h.controller.submitPanelLux(LUX)
        assertTrue(h.helper.entered.await(5, TimeUnit.SECONDS))

        h.controller.closeAndJoin(timeoutMs = 200L)

        assertTrue("history is flushed and closed although the helper write is still blocked", historyExecutor.isShutdown)
        assertEquals("the write is still inside the helper", 1L, h.helper.exited.count)
    }

    @Test(timeout = 30_000)
    fun `a system change still reading the backlight when the controller closes is dropped quietly`() {
        val h = harness()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lane = Executors.newSingleThreadExecutor()
        val failures = CopyOnWriteArrayList<Throwable>()
        val observer = BrightnessSettingObserver(
            handler = null,
            initialLevel = 100,
            readSetting = { 240 },
            levelFromSetting = { it },
            consumeOwnedWrite = { false },
            observedDark = { reading.countDown(); release.await(5, TimeUnit.SECONDS); false },
            noteExternal = { level, prior ->
                h.controller.noteExternalBrightness(level, BrightnessPreferenceOrigin.ANDROID_SYSTEM, prior)
            },
            background = { task -> lane.execute { runCatching(task).onFailure { failures += it } } },
        )
        observer.onChange(false)
        assertTrue(reading.await(5, TimeUnit.SECONDS))

        h.controller.closeAndJoin(timeoutMs = 5_000L)
        release.countDown()
        lane.shutdown()

        assertTrue(lane.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals("a late system change after close", emptyList<Throwable>(), failures.toList())
    }

    @Test(timeout = 30_000)
    fun `a restart keeps an unexpired preference when the source and site are unchanged`() {
        val store = MemoryPreferenceStore()
        captureThenRestart(store, haEntity = "sensor.room_lux")
        val restarted = harness(haEntity = "sensor.room_lux", store = store)

        // Production order: the controller is read before Home Assistant's site metadata arrives.
        assertTrue("judged before the site is known", restarted.controller.status().manualPreference.active)
        restarted.controller.updateSite(SITE_LAT, SITE_LON, SITE_ZONE)

        assertTrue(restarted.controller.status().manualPreference.active)
        assertNotNull("the stored preference survives", store.load())
    }

    @Test(timeout = 30_000)
    fun `a restart clears the preference when the site has moved`() {
        val store = MemoryPreferenceStore()
        captureThenRestart(store)
        val restarted = harness(store = store)

        restarted.controller.updateSite(SITE_LAT + 1.0, SITE_LON, SITE_ZONE)

        assertFalse(restarted.controller.status().manualPreference.active)
        assertEquals(null, store.load())
    }

    @Test(timeout = 30_000)
    fun `a restart clears the preference when the ambient source has changed`() {
        val store = MemoryPreferenceStore()
        captureThenRestart(store, haEntity = "sensor.room_lux")
        val restarted = harness(haEntity = "sensor.other_lux", store = store)

        assertFalse(restarted.controller.status().manualPreference.active)
        assertEquals(null, store.load())
    }

    @Test(timeout = 30_000)
    fun `a restart clears the preference once it has expired`() {
        val store = MemoryPreferenceStore()
        val offset = AtomicLong()
        val clock = { System.nanoTime() / 1_000_000L + offset.get() }
        captureThenRestart(store, clock = clock)
        offset.set(ManualBrightnessAuthority.DURATION_MS)
        val restarted = harness(store = store, clock = clock)

        restarted.controller.updateSite(SITE_LAT, SITE_LON, SITE_ZONE)

        assertFalse(restarted.controller.status().manualPreference.active)
        assertEquals(null, store.load())
    }

    /** A running controller learns its site, takes a manual level, and stops, persisting it. */
    private fun captureThenRestart(
        store: MemoryPreferenceStore,
        haEntity: String = "",
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
    ) {
        val first = harness(haEntity = haEntity, store = store, clock = clock)
        first.controller.updateSite(SITE_LAT, SITE_LON, SITE_ZONE)
        assertTrue(first.controller.noteExternalBrightness(240, BrightnessPreferenceOrigin.PANEL_CONTROLS, priorAppliedLevel = 100))
        first.helper.release.countDown()
        first.controller.closeAndJoin(timeoutMs = 5_000L)
        assertNotNull("the preference was persisted at stop", store.load())
    }

    /**
     * Android may deliver the `SCREEN_BRIGHTNESS` observer on the main looper before the thread that wrote
     * the setting has returned from the write. A write this app made must never be attributed to Android,
     * whichever unattended trigger made it and whenever the observer runs, or an automatic step becomes a
     * manual preference that holds automatic brightness back. A change nobody here made still must be.
     */
    @Test(timeout = 30_000)
    fun `an app brightness write is never taken for an Android change whenever the observer runs`() {
        val rows = listOf(
            Row("automatic tick, observer during the write", Delivery.DURING) { h, _ ->
                h.helper.release.countDown()
                h.controller.submitPanelLux(LUX)
                assertTrue("the tick wrote", h.helper.awaitWrites(1))
            },
            Row("automatic tick, observer after the write", Delivery.AFTER) { h, _ ->
                h.helper.release.countDown()
                h.controller.submitPanelLux(LUX)
                assertTrue("the tick wrote", h.helper.awaitWrites(1))
            },
            Row("a direct level command (the writer Home Assistant and the navbar use), observer during the write", Delivery.DURING) { h, _ ->
                h.helper.release.countDown()
                h.brightness.setBrightness(200)
            },
            Row("re-assert step, observer during each write", Delivery.DURING) { h, _ ->
                h.helper.release.countDown()
                assertTrue(h.brightness.reassertCommandedIf { true })
            },
            Row("Android changes the setting", Delivery.AFTER, androidLevels = listOf(ANDROID_LEVEL)) { _, _ -> },
            Row("Android sets a level an app write just failed to store", Delivery.AFTER, androidLevels = listOf(ANDROID_LEVEL)) { h, setting ->
                h.helper.release.countDown()
                setting.refuseNext = true
                h.brightness.setBrightness(ANDROID_LEVEL)
            },
            Row("Android sets a level an app write just threw on", Delivery.AFTER, androidLevels = listOf(ANDROID_LEVEL)) { h, setting ->
                h.helper.release.countDown()
                setting.throwNext = true
                runCatching { h.brightness.setBrightness(ANDROID_LEVEL) }
            },
            Row(
                "an earlier write's late observer arrives while a repeat of its level is refused, then Android leaves and returns",
                Delivery.NONE,
                androidLevels = listOf(OTHER_ANDROID_LEVEL, ANDROID_LEVEL),
            ) { h, setting ->
                h.helper.release.countDown()
                h.brightness.setBrightness(ANDROID_LEVEL)
                setting.refuseNext = true
                setting.onRefuse = { h.deliver() }
                h.brightness.setBrightness(ANDROID_LEVEL)
                assertEquals("the repeat reached the setting and was refused", 1, setting.refusals)
            },
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            val setting = ObservedSetting(INITIAL_SETTING)
            val h = harness(setting = setting)
            val lane = Executors.newSingleThreadExecutor()
            closeables += { lane.shutdownNow() }
            val attributed = CopyOnWriteArrayList<Int>()
            val captured = CopyOnWriteArrayList<Boolean>()
            val observer = BrightnessSettingObserver(
                handler = null,
                initialLevel = INITIAL_SETTING,
                readSetting = setting::read,
                levelFromSetting = h.brightness::levelFromSetting,
                consumeOwnedWrite = { h.brightness.consumeOwnedSettingChange(it) },
                observedDark = { false },
                noteExternal = { level, prior ->
                    attributed += level
                    captured += h.controller.noteExternalBrightness(level, BrightnessPreferenceOrigin.ANDROID_SYSTEM, prior)
                },
                background = { task -> lane.execute(task) },
            )
            val main = Executors.newSingleThreadExecutor { Thread(it, "main") }
            closeables += { main.shutdownNow() }
            h.deliver = { main.submit { observer.onChange(false) }.get(5, TimeUnit.SECONDS) }
            if (row.delivery == Delivery.DURING) {
                // Android has the value and the main looper delivers before the writer returns from the write.
                setting.afterStore = { main.submit { observer.onChange(false) }.get(5, TimeUnit.SECONDS) }
            }
            row.trigger(h, setting)
            setting.afterStore = {}
            val appStores = setting.stores.toList()
            if (row.delivery == Delivery.AFTER) repeat(appStores.size) { main.submit { observer.onChange(false) }.get(5, TimeUnit.SECONDS) }
            for (level in row.androidLevels) {
                setting.value = level
                main.submit { observer.onChange(false) }.get(5, TimeUnit.SECONDS)
            }
            lane.submit {}.get(5, TimeUnit.SECONDS)

            val wrong = if (row.androidLevels.isNotEmpty()) {
                "attributed $attributed, captured $captured".takeUnless {
                    attributed == row.androidLevels && captured == row.androidLevels.map { true }
                }
            } else {
                "stored $appStores, attributed to Android $attributed".takeUnless {
                    appStores.isNotEmpty() && attributed.isEmpty()
                }
            }
            if (wrong != null) failures += "${row.name}: $wrong"
        }
        assertEquals(emptyList<String>(), failures)
    }

    /** NONE: the row delivers its own observer callbacks. */
    private enum class Delivery { DURING, AFTER, NONE }

    private class Row(
        val name: String,
        val delivery: Delivery,
        val androidLevels: List<Int> = emptyList(),
        val trigger: (Harness, ObservedSetting) -> Unit,
    )

    /** `SCREEN_BRIGHTNESS`: [afterStore] runs once Android holds a stored value, before the write returns. */
    private class ObservedSetting(initial: Int) : BrightnessSetting {
        @Volatile var value: Int? = initial
        @Volatile var afterStore: () -> Unit = {}
        @Volatile var refuseNext = false
        @Volatile var throwNext = false
        /** Runs inside a refused write, before it returns. */
        @Volatile var onRefuse: () -> Unit = {}
        @Volatile var refusals = 0
        val stores = CopyOnWriteArrayList<Int>()

        override fun write(value: Int): Boolean {
            if (refuseNext) {
                refuseNext = false
                refusals += 1
                onRefuse()
                return false
            }
            if (throwNext) {
                throwNext = false
                throw IllegalStateException("settings provider unavailable")
            }
            this.value = value
            stores += value
            afterStore()
            return true
        }

        override fun read(): Int? = value
    }

    private class Harness(
        val controller: AutoBrightnessController,
        val helper: BlockingHelper,
        val brightness: BrightnessController,
    ) {
        /** Delivers one observer callback on the main lane; set by the row loop. */
        var deliver: () -> Unit = {}
    }

    /** Blocks the first actuation before its action runs; counts completed actuations. */
    private class HeldGate {
        val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val calls = AtomicInteger()
        private val done = Semaphore(0)

        fun actuate(action: () -> Unit): Boolean {
            if (calls.getAndIncrement() == 0) {
                entered.countDown()
                released.await(10, TimeUnit.SECONDS)
            }
            action()
            done.release()
            return true
        }

        fun release() = released.countDown()
        fun awaitDone(count: Int) = done.tryAcquire(count, 5, TimeUnit.SECONDS)
    }

    /** A baseline fit whose first run blocks until [release]. */
    private class BlockingFit {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val cache = AdaptiveBaselineCache { now, rows, zone, location, fallback ->
            if (count.getAndIncrement() == 0) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            AdaptiveAmbientModel.estimate(now, rows, zone, location, fallback)
        }
    }

    /** A root helper over a 0..255 node; each BLSET blocks until [release], recording its level. */
    private class BlockingHelper : Daemon {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val writes = CopyOnWriteArrayList<Int>()
        private val written = Object()

        override fun available() = true
        override fun send(cmd: String): String? {
            if (cmd == "BLREAD") return "0 255"
            val level = cmd.removePrefix("BLSET ").takeIf { it != cmd }?.toIntOrNull() ?: return null
            writes += level
            synchronized(written) { written.notifyAll() }
            entered.countDown()
            try {
                release.await(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted.set(true)
            } finally {
                exited.countDown()
            }
            return "OK"
        }
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
            send(cmd)?.let(DaemonLongResult::Reply) ?: DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null

        fun awaitWrites(count: Int): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            synchronized(written) {
                while (writes.size < count) {
                    val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (left <= 0) return false
                    written.wait(left)
                }
            }
            return true
        }
    }

    /** A tick that has decided on a write and is held at the actuator, before the write runs. */
    private fun blockedBeforeWrite(): Pair<Harness, HeldGate> {
        val gate = HeldGate()
        val h = harness(actuationGate = gate::actuate)
        h.helper.release.countDown()
        h.controller.submitPanelLux(LUX)
        assertTrue("the tick decided on a write", gate.entered.await(5, TimeUnit.SECONDS))
        return h to gate
    }

    private fun harness(
        actuationGate: ((() -> Unit) -> Boolean) = { action -> action(); true },
        baselineCache: AdaptiveBaselineCache = AdaptiveBaselineCache(),
        haEntity: String = "",
        wallClockMs: () -> Long = System::currentTimeMillis,
        historyExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
        store: MemoryPreferenceStore = MemoryPreferenceStore(),
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
        setting: BrightnessSetting? = null,
        minVisible: Int = BrightnessController.MIN_VISIBLE,
    ): Harness {
        val files = scratchDirectory("auto-brightness-lock").toFile().also { it.deleteOnExit() }
        val prefs = proxyPreferences()
        val context = FakeContext(files, prefs)
        val config = newConfig(prefs, context.contentResolver).apply {
            setAutoBrightness(true)
            if (haEntity.isNotEmpty()) setAutoBrightnessHaEntity(haEntity)
        }
        val helper = BlockingHelper()
        val brightness = setting?.let {
            BrightnessController(context, helper, BacklightScale.IDENTITY, it, minVisible = minVisible)
        } ?: BrightnessController(context, helper, minVisible = minVisible)
        val controller = AutoBrightnessController(
            context = context,
            brightness = brightness,
            config = config,
            actuationGate = actuationGate,
            wallClockMs = wallClockMs,
            elapsedRealtimeMs = clock,
            history = AmbientHistoryRuntime(context, executor = historyExecutor),
            preference = ManualBrightnessAuthority(
                store,
                wallClockMs = wallClockMs,
                elapsedRealtimeMs = clock,
                bootCount = { 1 },
                visibleFloor = brightness.minVisibleLevel,
            ),
            baselineCache = baselineCache,
            canWriteBrightness = { true },
        )
        closeables += {
            helper.release.countDown()
            controller.closeAndJoin(timeoutMs = 5_000L)
        }
        return Harness(controller, helper, brightness)
    }

    private fun returnsPromptly(label: String, call: () -> Unit) {
        val failure = arrayOfNulls<Throwable>(1)
        val caller = Thread { runCatching(call).onFailure { failure[0] = it } }.apply { isDaemon = true; start() }
        caller.join(PROMPT_MS)
        assertFalse("$label waited behind the in-flight tick", caller.isAlive)
        failure[0]?.let { throw it }
    }

    private fun <T : Any> awaitValue(read: () -> T?): T? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            read()?.let { return it }
            Thread.sleep(10)
        }
        return null
    }

    private class MemoryPreferenceStore : ManualBrightnessPreferenceStore {
        @Volatile private var value: ManualBrightnessPreferenceRecord? = null
        override fun load() = value
        override fun save(record: ManualBrightnessPreferenceRecord) { value = record }
        override fun clear() { value = null }
    }

    private class FakeContext(private val files: File, private val prefs: SharedPreferences) : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = resolver
        override fun getNoBackupFilesDir(): File = files
        override fun getFilesDir(): File = files
        override fun getDatabasePath(name: String): File = File(files, name)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
    }

    private companion object {
        const val LUX = 50.0
        const val INITIAL_SETTING = 128
        const val ANDROID_LEVEL = 60
        const val OTHER_ANDROID_LEVEL = 180
        const val PROMPT_MS = 2_000L
        const val SITE_LAT = 51.5
        const val SITE_LON = -0.1
        const val SITE_ZONE = "Europe/London"

        fun newConfig(prefs: SharedPreferences, resolver: ContentResolver): Config {
            val constructor = Config::class.java.declaredConstructors.single {
                it.parameterTypes.contentEquals(
                    arrayOf(
                        SharedPreferences::class.java,
                        ContentResolver::class.java,
                        SharedPreferences::class.java,
                        SharedPreferences::class.java,
                        Resources::class.java,
                    ),
                )
            }
            constructor.isAccessible = true
            return constructor.newInstance(prefs, resolver, prefs, prefs, null) as Config
        }

        fun proxyPreferences(): SharedPreferences {
            val values = ConcurrentHashMap<String, Any>()
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAll" -> values.toMap()
                    "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" ->
                        values[args!![0] as String] ?: args[1]
                    "contains" -> values.containsKey(args!![0] as String)
                    "edit" -> editor(values)
                    else -> null
                }
            } as SharedPreferences
        }

        private fun editor(values: MutableMap<String, Any>): SharedPreferences.Editor =
            Proxy.newProxyInstance(
                SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                        val value = args!![1]
                        if (value == null) values.remove(args[0] as String) else values[args[0] as String] = value
                        proxy
                    }
                    "remove" -> { values.remove(args!![0] as String); proxy }
                    "clear" -> { values.clear(); proxy }
                    "commit" -> true
                    else -> null
                }
            } as SharedPreferences.Editor
    }
}
