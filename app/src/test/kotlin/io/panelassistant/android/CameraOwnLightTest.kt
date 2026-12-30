package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.TestCamera
import android.net.DashboardPageOrigin
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import io.panelassistant.android.DashboardRendererRig.Companion.SIGNED_IN
import io.panelassistant.android.audio.MicrophoneAdmission
import io.panelassistant.android.audio.PageCaptureYield
import io.panelassistant.android.camera.CameraFault
import io.panelassistant.android.camera.CameraForegroundGate
import io.panelassistant.android.camera.CameraIndication
import io.panelassistant.android.camera.CameraIndicator
import io.panelassistant.android.camera.CameraIndicatorPulse
import io.panelassistant.android.camera.CameraRefusal
import io.panelassistant.android.camera.CameraResolution
import io.panelassistant.android.camera.CameraSessionOwner
import io.panelassistant.android.camera.CameraSessionState
import io.panelassistant.android.camera.CameraState
import io.panelassistant.android.camera.PageCameraAdmission
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DataDeviceProfile
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileIssueSeverity
import io.panelassistant.android.device.profile.ProfileMetadata
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfileOrigin
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.ResolvedProfile
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.hardware.NoOpLedController
import io.panelassistant.android.media.TalkBackSpeaker
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.testsupport.scratchDirectory
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for `hardware.camera_own_light`: a matching shipped profile that declares a measured
 * hardware camera-in-use light (Meta Portal 10" 2nd gen) replaces the on-screen red overlay without
 * widening screen-off behaviour or trusting imported or hand-picked mismatched profiles.
 */
class CameraOwnLightTest {

    // ---- must fail on base and pass after --------------------------------------------------------

    @Test fun shippedPortal10Gen2UsesOwnLightForSessionAndPageWithoutOverlayOrLed() = onVirtualTime {
        val resolved = resolveAuto(PORTAL_10_GEN2_FACTS)
        assertEquals("meta-portal-10-gen2", resolved.profile.id)
        assertTrue("matching shipped Portal 10\" (2nd gen) profile must honour camera_own_light", resolved.profile.hardware.cameraOwnLight)

        val env = IndicatorHarness(resolved.profile, ledWorks = false, overlayAllowed = false)
        val owner = env.newOwner()
        try {
            // Opening a camera session succeeds with no overlay permission, no window, no LED hold and no pulse.
            val lease = env.openLiveSession(owner)
            assertNotNull("Portal 10\" (2nd gen) must open without overlay permission", lease)
            assertEquals(CameraState.LIVE, owner.presentation().state)
            assertEquals(CameraIndication.LED, owner.presentation().indication)
            assertEquals("no overlay window may be added", 0, env.windowAdds.get())
            assertEquals("overlay permission must not be queried", 0, env.overlayChecks.get())
            assertEquals("root appops must not be queried", 0, env.rootCalls.get())
            assertEquals("status LED must never be written", 0, env.ledRgbCalls.get())
            assertEquals("pulse clock must not run", 0, env.pulseClockCalls.get())

            // Advancing while live keeps reporting LED without pulsing or touching the LED controller.
            SystemClock.advanceSensorTest(2_000)
            assertEquals(CameraIndication.LED, owner.presentation().indication)
            assertEquals(0, env.windowAdds.get())
            assertEquals(0, env.ledRgbCalls.get())
            assertEquals(0, env.pulseClockCalls.get())

            // Closing holds LED for the post-close hold, then drops to NONE.
            lease!!.close()
            SystemClock.advanceSensorTest(0)
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS - 1)
            assertEquals("still LED inside post-close hold", CameraIndication.LED, owner.presentation().indication)
            SystemClock.advanceSensorTest(1)
            assertEquals("NONE after post-close hold", CameraIndication.NONE, owner.presentation().indication)
            assertEquals(0, env.windowAdds.get())
            assertEquals(0, env.windowRemoves.get())
            assertEquals(0, env.ledRestores.get())

            // A late finish from an earlier session cannot clear a newer session reopened inside the hold.
            assertTrue(env.indicator.show())
            assertEquals(CameraIndication.LED, env.indicator.route())
            env.indicator.hide()
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS / 2)
            assertTrue(env.indicator.show())
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS)
            assertEquals("older hide must not clear newer session", CameraIndication.LED, env.indicator.route())
            env.indicator.hide()
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS)
            assertEquals(CameraIndication.NONE, env.indicator.route())

            // A dashboard page's camera turn also adds no window, takes no LED, needs no overlay permission,
            // reports LED while held, and reports NONE after close and hold.
            withPageHarness(owner) { askVideo, _ ->
                val request = askVideo()
                SystemClock.advanceSensorTest(1_000)
                assertEquals(listOf("grant [${PermissionRequest.RESOURCE_VIDEO_CAPTURE}]"), request.answers)
                assertEquals(CameraIndication.LED, owner.presentation().indication)
                assertEquals(0, env.windowAdds.get())
                assertEquals(0, env.overlayChecks.get())
                assertEquals(0, env.ledRgbCalls.get())

                env.cameras.setInUse(true)
                SystemClock.advanceSensorTest(1_000)
                assertEquals(CameraIndication.LED, owner.presentation().indication)

                env.cameras.setInUse(false)
                SystemClock.advanceSensorTest(10_000)
                assertEquals(CameraIndication.NONE, owner.presentation().indication)
                assertEquals(0, env.windowAdds.get())
                assertEquals(0, env.windowRemoves.get())
                assertEquals(0, env.ledRgbCalls.get())
                assertEquals(0, env.ledRestores.get())
            }
        } finally {
            owner.stop()
        }
    }

    @Test fun exactlyOneShippedProfileSetsCameraOwnLight() {
        val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == "hardware.camera_own_light" }
        assertNotNull("hardware.camera_own_light must be declared in ProfileHardware", descriptor)
        assertEquals("boolean", descriptor!!.type)
        assertFalse("hardware.camera_own_light must default false and be optional", descriptor.required)
        assertTrue(
            "description must explain hardware light and shipped+matching trust rule: ${descriptor.description}",
            descriptor.description.contains("camera", ignoreCase = true) &&
                descriptor.description.contains("shipped", ignoreCase = true) &&
                descriptor.description.contains("match", ignoreCase = true),
        )

        val declaringIds = BundledProfileFixtures.bundled
            .filter { it.document.hardware.cameraOwnLight }
            .map { it.document.id }
        assertEquals(
            "exactly one shipped profile, meta-portal-10-gen2, may set hardware.camera_own_light",
            listOf("meta-portal-10-gen2"),
            declaringIds,
        )
        assertEquals(
            listOf("meta-portal-10-gen2"),
            BundledProfileFixtures.bundled
                .filter { ProfileYaml.serialize(it.document).contains("camera_own_light: true") }
                .map { it.document.id },
        )

        val portalGen2 = BundledProfileFixtures.bundledById.getValue("meta-portal-10-gen2").document
        assertEquals("1.1.0-rc2", portalGen2.requires.minCoreVersion)
        assertTrue(
            "old limitation about indicator not drawn over the lens must be removed",
            portalGen2.metadata.limitations.none { "not drawn over it" in it || "camera-on indicator" in it },
        )

        // All other profiles omit the field when serialized.
        BundledProfileFixtures.bundled
            .filterNot { it.document.id == "meta-portal-10-gen2" }
            .forEach { loaded ->
                assertFalse(
                    "${loaded.document.id} must omit camera_own_light when false",
                    ProfileYaml.serialize(loaded.document).contains("camera_own_light"),
                )
            }
    }

    @Test fun cameraOwnLightSurvivesProfileWriteAndReadAndOmitsFalse() {
        val baseYaml = ProfileYaml.serialize(BundledProfileFixtures.bundledById.getValue("tpa10").document)
        val withTrueYaml = baseYaml.replace("  camera: true", "  camera: true\n  camera_own_light: true")

        val parsedTrue = ProfileYaml.parse(withTrueYaml)
        assertEquals("camera_own_light: true must parse cleanly", emptyList<Any>(), parsedTrue.issues)
        val docTrue = requireNotNull(parsedTrue.document)
        assertTrue(docTrue.hardware.cameraOwnLight)
        // Validator adds no error or warning for an imported profile carrying camera_own_light: true.
        val issues = ProfileValidator.validate(docTrue, BuildConfig.VERSION_NAME, bundled = false)
        assertTrue("validator must add no issue for camera_own_light: $issues", issues.none { it.path.contains("camera_own_light") })

        val rewrittenTrue = ProfileYaml.serialize(docTrue)
        assertTrue("true value must be written out", rewrittenTrue.contains("  camera_own_light: true"))
        val reparsedTrue = ProfileYaml.parse(rewrittenTrue)
        assertEquals(emptyList<Any>(), reparsedTrue.issues)
        assertEquals(docTrue, reparsedTrue.document)
        assertTrue(requireNotNull(reparsedTrue.document).hardware.cameraOwnLight)

        // Explicit false parses cleanly and is omitted on write.
        val withFalseYaml = baseYaml.replace("  camera: true", "  camera: true\n  camera_own_light: false")
        val parsedFalse = ProfileYaml.parse(withFalseYaml)
        assertEquals("camera_own_light: false must parse cleanly", emptyList<Any>(), parsedFalse.issues)
        val docFalse = requireNotNull(parsedFalse.document)
        assertFalse(docFalse.hardware.cameraOwnLight)
        val rewrittenFalse = ProfileYaml.serialize(docFalse)
        assertFalse("false default must be omitted on write", rewrittenFalse.contains("camera_own_light"))
        assertEquals(BundledProfileFixtures.bundledById.getValue("tpa10").document, docFalse)
    }

    // ---- safety tests (must pass after) ----------------------------------------------------------

    @Test fun shippedPortalProfilePinnedOnAnotherPanelDrawsRedLightAndRefusesWithoutOverlay() = onVirtualTime {
        val resolved = withRegistry(TPA10_FACTS) { registry ->
            val portalRef = registry.list().single { it.ref.id == "meta-portal-10-gen2" }.ref
            val selected = registry.select(ProfileSelection.Pinned(portalRef), registry.status().catalogRevision)
            assertTrue("selecting shipped Portal profile on another panel must not be refused: $selected", selected is ProfileMutation.Success)
            registry.resolveForStartup()
        }
        assertEquals("meta-portal-10-gen2", resolved.profile.id)
        assertEquals(ProfileOrigin.BUNDLED, resolved.summary.origin)
        assertFalse("shipped profile does not match TPA10 facts", resolved.summary.matchesThisDevice)
        assertTrue("raw document carries camera_own_light", (resolved.profile as DataDeviceProfile).document.hardware.cameraOwnLight)
        assertFalse("mismatched shipped profile must not honour camera_own_light", resolved.profile.hardware.cameraOwnLight)
        assertTrue("no validation or activation error may be added: ${resolved.issues}", resolved.issues.none { it.severity == ProfileIssueSeverity.ERROR })

        assertDrawsRedLightAndRefusesWithoutOverlay(resolved.profile)
    }

    @Test fun importedCopyOfPortalProfileOnPortalDrawsRedLightAndRefusesWithoutOverlay() = onVirtualTime {
        val raw = BundledProfileFixtures.bundledById.getValue("meta-portal-10-gen2").rawYaml + "\n# imported copy\n"
        val resolved = withRegistry(PORTAL_10_GEN2_FACTS) { registry ->
            val preview = registry.preview(raw)
            assertTrue("imported copy must be compatible with no error: ${preview.issues}", preview.compatible)
            assertTrue("preview must add no issue for camera_own_light: ${preview.issues}", preview.issues.none { it.path.contains("camera_own_light") })
            val imported = registry.importProfile(raw, requireNotNull(preview.previewToken))
            assertTrue("import must succeed: $imported", imported is ProfileMutation.Success)
            val ref = requireNotNull(preview.summary).ref
            val selected = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)
            assertTrue("pinning imported copy must succeed: $selected", selected is ProfileMutation.Success)
            registry.resolveForStartup()
        }
        assertEquals("meta-portal-10-gen2", resolved.profile.id)
        assertEquals(ProfileOrigin.IMPORTED, resolved.summary.origin)
        assertTrue("imported copy matches Portal facts", resolved.summary.matchesThisDevice)
        assertTrue("imported document carries camera_own_light", (resolved.profile as DataDeviceProfile).document.hardware.cameraOwnLight)
        assertFalse("imported profile must not honour camera_own_light", resolved.profile.hardware.cameraOwnLight)

        assertDrawsRedLightAndRefusesWithoutOverlay(resolved.profile)
    }

    // ---- guards (must pass before and after) -----------------------------------------------------

    @Test fun darkScreenOnPortalRefusesNewSessionAndClosesRunningOne() = onVirtualTime {
        val resolved = resolveAuto(PORTAL_10_GEN2_FACTS)
        assertEquals("meta-portal-10-gen2", resolved.profile.id)
        assertTrue("matching shipped Portal 10\" (2nd gen) profile must honour camera_own_light", resolved.profile.hardware.cameraOwnLight)

        // Dark screen refuses a new session and denies a dashboard page request.
        val env = IndicatorHarness(resolved.profile, ledWorks = false, overlayAllowed = true, startDark = true)
        val owner = env.newOwner()
        try {
            val refusedLease = env.openLiveSession(owner)
            assertNull("dark screen on Portal must refuse a new session", refusedLease)
            assertEquals(CameraFault.INDICATION, owner.presentation().fault)
            assertEquals(0, env.cameras.opens.get())

            withPageHarness(owner) { askVideo, _ ->
                val request = askVideo()
                SystemClock.advanceSensorTest(5_000)
                assertEquals(listOf("deny"), request.answers)
            }

            // Lit screen opens a session, then screen going dark closes the running camera.
            env.dark = false
            env.now += 31_000 // clear retry hold from the refused open above
            val liveLease = env.openLiveSession(owner)
            assertNotNull("lit screen on Portal must open session", liveLease)
            assertEquals(1, env.cameras.opens.get())
            val openedCamera = env.cameras.opened.single()
            assertFalse(openedCamera.closed)

            env.dark = true
            SystemClock.advanceSensorTest(5_000)
            assertTrue("running camera must close once screen goes dark", openedCamera.closed)
            assertEquals(CameraFault.INDICATION, owner.presentation().fault)
            assertEquals("must not reopen while screen stays dark", 1, env.cameras.opens.get())

            liveLease!!.close()
            SystemClock.advanceSensorTest(5_000)

            // A running dashboard page camera turn is also ended when the screen turns dark.
            env.dark = false
            withPageHarness(owner) { askVideo, page ->
                val request = askVideo()
                SystemClock.advanceSensorTest(1_000)
                assertEquals(listOf("grant [${PermissionRequest.RESOURCE_VIDEO_CAPTURE}]"), request.answers)
                env.cameras.setInUse(true)
                SystemClock.advanceSensorTest(1_000)
                page.calls.clear()

                env.dark = true
                SystemClock.advanceSensorTest(5_000)
                assertEquals("running page camera turn must be reloaded when screen goes dark", 1, page.calls.count { it == "reload" || it.startsWith("loadUrl ") })

                env.cameras.setInUse(false)
                SystemClock.advanceSensorTest(10_000)
            }
        } finally {
            owner.stop()
        }
    }

    @Test fun panelWithoutFieldRefusesWithoutOverlayMovesToLedInDarkAndKeepsPulse() = onVirtualTime {
        val resolved = resolveAuto(TPA10_FACTS)
        assertEquals("tpa10", resolved.profile.id)

        // Without overlay permission, the camera is refused.
        val refusedEnv = IndicatorHarness(resolved.profile, ledWorks = true, overlayAllowed = false)
        val refusedOwner = refusedEnv.newOwner()
        try {
            assertNull(refusedEnv.openLiveSession(refusedOwner))
            assertEquals(CameraFault.INDICATION, refusedOwner.presentation().fault)
            assertEquals(0, refusedEnv.cameras.opens.get())
            assertEquals(0, refusedEnv.windowAdds.get())
        } finally {
            refusedOwner.stop()
        }

        // With overlay permission: draws overlay, runs pulse on the prominent schedule, and moves to LED in the dark.
        val env = IndicatorHarness(resolved.profile, ledWorks = true, overlayAllowed = true)
        val owner = env.newOwner()
        try {
            val lease = env.openLiveSession(owner)
            assertNotNull(lease)
            assertEquals(1, env.windowAdds.get())
            assertEquals(CameraIndication.OVERLAY, owner.presentation().indication)

            val clockBefore = env.pulseClockCalls.get()
            SystemClock.advanceSensorTest(CameraIndicatorPulse.STEP_MS)
            val clockAfterOneStep = env.pulseClockCalls.get()
            assertTrue("pulse must tick at STEP_MS (${CameraIndicatorPulse.STEP_MS}ms)", clockAfterOneStep > clockBefore)
            SystemClock.advanceSensorTest(CameraIndicatorPulse.STEP_MS)
            assertTrue("pulse must continue at 1 Hz while prominent", env.pulseClockCalls.get() > clockAfterOneStep)

            // Dark screen hands over to the status LED and keeps the session open.
            env.dark = true
            SystemClock.advanceSensorTest(2_000)
            assertEquals(CameraIndication.LED, owner.presentation().indication)
            assertTrue("status LED must have been lit", env.ledRgbCalls.get() > 0)
            assertFalse("session stays open while LED indicates", env.cameras.opened.single().closed)

            // Screen returning restores LED and goes back to overlay.
            env.dark = false
            SystemClock.advanceSensorTest(2_000)
            assertEquals(CameraIndication.OVERLAY, owner.presentation().indication)
            assertTrue("status LED must be restored on return to lit screen", env.ledRestores.get() > 0)

            lease!!.close()
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS + 1_000)
            assertEquals(CameraIndication.NONE, owner.presentation().indication)
            assertEquals(1, env.windowRemoves.get())
        } finally {
            owner.stop()
        }
    }

    @Test fun otherFourPortalProfilesDrawRedLight() = onVirtualTime {
        val otherPortals = listOf(
            "meta-portal" to DeviceFacts("portal+", "cipher", ""),
            "meta-portal-go" to DeviceFacts("Portal Go", "terry", ""),
            "meta-portal-10-gen1" to DeviceFacts("portal", "aloha", "", hardware = "ohana"),
            "meta-portal-plus-gen1" to DeviceFacts("portal+", "aloha", "", hardware = "aloha"),
        )
        for ((expectedId, facts) in otherPortals) {
            val resolved = resolveAuto(facts)
            assertEquals("expected $expectedId for $facts", expectedId, resolved.profile.id)
            assertDrawsRedLightAndRefusesWithoutOverlay(resolved.profile, label = expectedId)
        }
    }

    // ---- shared assertions and fixtures ----------------------------------------------------------

    private fun assertDrawsRedLightAndRefusesWithoutOverlay(profile: DeviceProfile, label: String = profile.id) {
        // Without overlay permission: session and dashboard page are both refused.
        val deniedEnv = IndicatorHarness(profile, ledWorks = false, overlayAllowed = false)
        val deniedOwner = deniedEnv.newOwner()
        try {
            assertNull("$label must refuse session without overlay permission", deniedEnv.openLiveSession(deniedOwner))
            assertEquals("$label refusal fault", CameraFault.INDICATION, deniedOwner.presentation().fault)
            assertEquals("$label must not open camera without overlay", 0, deniedEnv.cameras.opens.get())
            assertEquals("$label must add no window on refusal", 0, deniedEnv.windowAdds.get())

            withPageHarness(deniedOwner) { askVideo, _ ->
                val request = askVideo()
                SystemClock.advanceSensorTest(5_000)
                assertEquals("$label must deny page camera without overlay", listOf("deny"), request.answers)
            }
        } finally {
            deniedOwner.stop()
        }

        // With overlay permission: draws the red overlay window and reports OVERLAY.
        val litEnv = IndicatorHarness(profile, ledWorks = false, overlayAllowed = true)
        val litOwner = litEnv.newOwner()
        try {
            val lease = litEnv.openLiveSession(litOwner)
            assertNotNull("$label must open with overlay permission", lease)
            assertEquals("$label must draw overlay window", 1, litEnv.windowAdds.get())
            assertEquals("$label must report OVERLAY", CameraIndication.OVERLAY, litOwner.presentation().indication)
            lease!!.close()
            SystemClock.advanceSensorTest(CameraIndicator.HOLD_AFTER_CLOSE_MS + 1_000)
            assertEquals(CameraIndication.NONE, litOwner.presentation().indication)
            assertEquals(1, litEnv.windowRemoves.get())
        } finally {
            litOwner.stop()
        }
    }

    /**
     * Builds the real [CameraIndicator] through [ServiceCamera.build] so the production wiring from
     * `profile()` into [CameraIndicator] is exercised directly, then attaches test observers for
     * windows, LED, root, clock, screen state and overlay permission.
     */
    private class IndicatorHarness(
        profile: DeviceProfile,
        private val ledWorks: Boolean,
        var overlayAllowed: Boolean,
        startDark: Boolean = false,
    ) {
        val windowAdds = AtomicInteger()
        val windowRemoves = AtomicInteger()
        val overlayChecks = AtomicInteger()
        val rootCalls = AtomicInteger()
        val ledRgbCalls = AtomicInteger()
        val ledRestores = AtomicInteger()
        val pulseClockCalls = AtomicInteger()
        val cameras = AnsweringCameraManager()
        @Volatile var dark = startDark
        @Volatile var now = 10_000L

        private val windows = Proxy.newProxyInstance(
            CameraOwnLightTest::class.java.classLoader,
            arrayOf(WindowManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "addView" -> windowAdds.incrementAndGet()
                "removeView", "removeViewImmediate" -> windowRemoves.incrementAndGet()
            }
            null
        } as WindowManager

        val context: Context = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = when (name) {
                Context.WINDOW_SERVICE -> windows
                Context.CAMERA_SERVICE -> cameras
                else -> null
            }
            override fun getPackageName() = "io.panelassistant.android"
            @Suppress("DEPRECATION")
            override fun getResources(): Resources = object : Resources(null, null, null) {
                override fun getDisplayMetrics() = DisplayMetrics()
            }
        }

        private val led = object : LedController by NoOpLedController() {
            override fun setRgb(r: Int, g: Int, b: Int): Boolean {
                ledRgbCalls.incrementAndGet()
                return ledWorks
            }
            override fun off() = ledWorks
        }

        private val root = object : RootShell {
            override fun available() = false
            override fun run(cmd: String): Boolean { rootCalls.incrementAndGet(); return false }
            override fun runOutput(cmd: String): String? { rootCalls.incrementAndGet(); return null }
            override fun runBytes(cmd: String): ByteArray? { rootCalls.incrementAndGet(); return null }
        }

        val indicator: CameraIndicator = run {
            val prefs = fakePreferences(mutableMapOf("camera_enabled" to false)).instance
            val config = Config(prefs)
            val controls = allocate(ServiceSystemControls::class.java).also {
                setField(it, "ledEffect", LedEffectController(led))
            }
            val voiceAudio = allocate(ServiceVoiceAudio::class.java).also {
                setField(it, "talkBack", allocate(TalkBackSpeaker::class.java))
            }
            val display = allocate(ServiceDisplay::class.java)
            val serviceCamera = ServiceCamera(
                service = context,
                teardownBoundary = ServiceTeardownBoundary(),
                config = { config },
                profile = { profile },
                runtime = { error("runtime unused") },
                displayPower = { display },
                controls = { controls },
                voiceAudio = { voiceAudio },
            )
            serviceCamera.build()
            val built = getField<CameraIndicator>(serviceCamera.session, "indicator")
            // Wire deterministic test controls into the indicator constructed by ServiceCamera.build().
            setField(built, "restoreLed", { ledRestores.incrementAndGet(); Unit })
            setField(built, "screenOff", { dark })
            setField(built, "clock", { pulseClockCalls.incrementAndGet(); SystemClock.elapsedRealtime() })
            setField(built, "root", root)
            setField(built, "overlayHeld", { overlayChecks.incrementAndGet(); overlayAllowed })
            built
        }

        fun newOwner(): CameraSessionOwner = CameraSessionOwner(
            context = context,
            hasCamera = { true },
            enabled = { true },
            defaultResolution = { CameraResolution.P480 },
            defaultFps = { 15 },
            defaultKbps = { 1_000 },
            permissionGranted = { true },
            indicator = indicator,
            foreground = object : CameraForegroundGate {
                override fun promote(owner: Long, timeoutMs: Long) = true
                override fun demote(owner: Long) = Unit
                override fun demoteAll() = Unit
            },
            localAddress = { null },
            nowMs = { now },
        )

        fun openLiveSession(owner: CameraSessionOwner): CameraSessionOwner.Lease? {
            val state = getField<CameraSessionState>(owner, "state")
            val lock = getField<Any>(owner, "lock")
            val future = CompletableFuture<CameraSessionOwner.Lease?>()
            val caller = Thread(SystemClock.onThisTimeline { future.complete(owner.acquire(null)) }).apply { start() }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!future.isDone) {
                val waiting = synchronized(lock) { getField<List<*>>(state, "openWaiters").isNotEmpty() }
                if (waiting) {
                    SystemClock.advanceSensorTest(0)
                    break
                }
                assertTrue("timed out waiting for acquire to queue open", System.nanoTime() < deadline)
                Thread.sleep(1)
            }
            val lease = future.get(5, TimeUnit.SECONDS)
            caller.join(5_000)
            return lease
        }
    }

    private class AnsweringCameraManager : CameraManager({}) {
        val opened = mutableListOf<TestCamera>()
        override fun openCamera(id: String, callback: CameraDevice.StateCallback, handler: Handler) {
            super.openCamera(id, callback, handler)
            val camera = TestCamera {}
            opened += camera
            callback.onOpened(camera)
        }
    }

    private class PageRequest(private vararg val asked: String) : PermissionRequest() {
        val answers = mutableListOf<String>()
        override fun getOrigin(): Uri = DashboardPageOrigin("$HOME_ASSISTANT/")
        override fun getResources(): Array<String> = arrayOf(*asked)
        override fun grant(resources: Array<String>) { answers += "grant ${resources.toList()}" }
        override fun deny() { answers += "deny" }
    }

    private fun withPageHarness(owner: CameraSessionOwner, block: (askVideo: () -> PageRequest, page: RecordingWebView) -> Unit) {
        val rig = DashboardRendererRig(SIGNED_IN + ("ha_url" to HOME_ASSISTANT))
        val page = RecordingWebView("$HOME_ASSISTANT/lovelace/0")
        val client = DashboardActivity::class.java.getDeclaredMethod("dashboardChromeClient", java.lang.Long.TYPE)
            .apply { isAccessible = true }.invoke(rig.activity, rig.generation) as WebChromeClient
        MicrophoneAdmission.reset()
        MicrophoneAdmission.yieldToPagesWith(object : PageCaptureYield {
            override fun yieldToPage() = true
            override fun resumeAfterPage() = Unit
        })
        MicrophoneAdmission.allowWebViewCaptureWhen { true }
        PageCameraAdmission.source = owner
        rig.givePageCapture()
        rig.show(page)
        rig.phase = RendererPhase.CONNECTED
        try {
            block({ PageRequest(PermissionRequest.RESOURCE_VIDEO_CAPTURE).also(client::onPermissionRequest) }, page)
        } finally {
            PageCameraAdmission.source = null
            MicrophoneAdmission.reset()
            rig.close()
        }
    }

    private fun resolveAuto(facts: DeviceFacts): ResolvedProfile = withRegistry(facts) { it.resolveForStartup() }

    private fun <T> withRegistry(facts: DeviceFacts, block: (RuntimeProfileRegistry) -> T): T {
        val filesDir = scratchDirectory("camera-own-light").toFile()
        return try {
            block(
                RuntimeProfileRegistry(
                    filesDir = filesDir,
                    preferences = MemoryPreferences(),
                    bundledLoader = BundledProfileFixtures::rawByName,
                    facts = facts,
                    coreVersion = BuildConfig.VERSION_NAME,
                    clock = { 1_000L },
                ),
            )
        } finally {
            filesDir.deleteRecursively()
        }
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

    private fun onVirtualTime(block: () -> Unit) {
        SystemClock.beginSensorTest()
        try { block() } finally { SystemClock.endSensorTest() }
    }

    private companion object {
        const val HOME_ASSISTANT = "https://ha.example"
        val PORTAL_10_GEN2_FACTS = DeviceFacts("portal", "omni", "")
        val TPA10_FACTS = DeviceFacts("TPA10", "tpa10", "rk30sdk")

        @Suppress("UNCHECKED_CAST")
        fun <T> allocate(type: Class<T>): T {
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            return unsafe.allocateInstance(type) as T
        }

        @Suppress("UNCHECKED_CAST")
        fun <T> getField(target: Any, name: String): T =
            target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as T

        fun setField(target: Any, name: String, value: Any?) {
            target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
        }
    }
}
