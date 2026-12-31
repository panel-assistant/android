package io.panelassistant.android.camera

import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.hardware.NoOpLedController
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: a snapshot reaches Android's camera only once the camera-in-use light is on screen and the foreground
 * notice is granted, and a refusal names the one that failed.
 *
 * The real owner and the real [CameraIndicator]. Only what Android decides is a stand-in: whether the light's window
 * attaches and whether the notice is granted. The owner is stopped as soon as it asks for the camera service, so the
 * answer is the same with or without an emulator camera.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class CameraSessionOwnerAdmissionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** What happened, in order. */
    private val events = CopyOnWriteArrayList<String>()
    @Volatile private var lightAttaches = true
    @Volatile private var noticeGranted = true

    /** Stops the owner once: a second stop would quit the thread that may still have to close the camera. */
    private val stopping = lazy { owner.stop() }

    private val context = object : ContextWrapper(instrumentation.targetContext) {
        override fun getSystemService(name: String): Any? {
            val real = super.getSystemService(name)
            return when (name) {
                Context.WINDOW_SERVICE -> windows(real as WindowManager)
                Context.CAMERA_SERVICE -> {
                    events += CAMERA
                    stopping.value
                    real
                }
                else -> real
            }
        }
    }

    private val owner: CameraSessionOwner = CameraSessionOwner(
        context = context,
        hasCamera = { true },
        enabled = { true },
        defaultResolution = { CameraResolution.P480 },
        defaultFps = { 15 },
        defaultKbps = { 1_000 },
        permissionGranted = { true },
        indicator = CameraIndicator(
            context,
            LedEffectController(NoOpLedController()),
            restoreLed = {},
            screenOff = { false },
            overlayHeld = { true },
        ),
        foreground = object : CameraForegroundGate {
            override fun promote(owner: Long, timeoutMs: Long): Boolean {
                events += NOTICE
                return noticeGranted
            }
            override fun demote(owner: Long) = Unit
            override fun demoteAll() = Unit
        },
    )

    /** The real window manager, except that the light's window is recorded or refused rather than drawn. */
    private fun windows(real: WindowManager): WindowManager = Proxy.newProxyInstance(
        WindowManager::class.java.classLoader,
        arrayOf(WindowManager::class.java),
    ) { _, method, args ->
        when (method.name) {
            "addView" -> {
                if (!lightAttaches) throw WindowManager.BadTokenException("window refused")
                events += LIGHT
                null
            }
            "removeView" -> null
            else -> method.invoke(real, *(args ?: emptyArray()))
        }
    } as WindowManager

    @After fun stop() {
        stopping.value.get(10, TimeUnit.SECONDS)
        instrumentation.waitForIdleSync()
    }

    @Test fun aLightThatCannotBeShownKeepsTheCameraClosedAndIsNamed() {
        lightAttaches = false
        val answer = owner.snapshot(null)
        assertEquals("nothing is opened without the light", emptyList<String>(), events.toList())
        assertEquals(SnapshotResult.Refused(CameraRefusal.INDICATION), answer)
    }

    @Test fun aRefusedNoticeKeepsTheCameraClosedAndIsNamed() {
        noticeGranted = false
        val answer = owner.snapshot(null)
        assertEquals("the camera is not opened without the notice", listOf(LIGHT, NOTICE), events.toList())
        assertEquals(SnapshotResult.Refused(CameraRefusal.FOREGROUND), answer)
    }

    @Test fun theCameraIsReachedOnlyAfterTheLightAndTheNotice() {
        owner.snapshot(null)
        assertEquals("the camera comes last", listOf(LIGHT, NOTICE, CAMERA), events.toList())
    }

    private companion object {
        const val LIGHT = "light"
        const val NOTICE = "notice"
        const val CAMERA = "camera"
    }
}
