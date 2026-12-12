package io.panelassistant.android.camera

import android.Manifest
import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.hardware.NoOpLedController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: the exposure bias a live capture session serves is the saved one. A save while a session is live
 * re-issues its repeating request with the new bias at once; a session opening or opened later builds with it.
 *
 * The real owner over the emulator's camera. The save reaches the owner through [CameraSessionOwner.onExposureChanged],
 * the call the service's configuration lane makes for `camera_exposure` (its routing is pinned by
 * `PaneldServiceStartupTest.anExposureSaveRefreshesTheLiveCameraRequestAndNothingElse`). The picture is judged by the
 * mean brightness of the session's own snapshots, which is what an owner sees, not by any field of the owner.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class ExposureAcrossLiveSessionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Volatile private var ev = -2f

    /** Reads still to fail, as a stored value of the wrong type makes the real setting throw. */
    @Volatile private var failingReads = 0

    private fun owner() = CameraSessionOwner(
        context = context,
        hasCamera = { true },
        enabled = { true },
        defaultResolution = { CameraResolution.P480 },
        defaultFps = { 15 },
        defaultKbps = { 1_000 },
        exposureEv = {
            if (failingReads > 0) {
                failingReads--
                throw ClassCastException("stored camera_exposure is not a Float")
            }
            ev
        },
        permissionGranted = { true },
        indicator = CameraIndicator(context, LedEffectController(NoOpLedController()), restoreLed = {}, screenOff = { false }),
        // The real camera-typed foreground standing: Android refuses a camera open from the background without it.
        foreground = AndroidCameraForegroundGate(context),
    )

    private fun brightness(owner: CameraSessionOwner): Double {
        SystemClock.sleep(SETTLE_MS)
        val jpeg = owner.snapshot(null) as? SnapshotResult.Jpeg ?: error("snapshot refused: ${owner.snapshot(null)}")
        val bitmap = BitmapFactory.decodeByteArray(jpeg.bytes, 0, jpeg.bytes.size, BitmapFactory.Options().apply { inSampleSize = 8 })
        var sum = 0L
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            sum += ((p shr 16 and 0xff) * 299 + (p shr 8 and 0xff) * 587 + (p and 0xff) * 114) / 1000
        }
        return sum.toDouble() / (bitmap.width * bitmap.height)
    }

    @Test fun aSavedExposureReachesTheLiveSessionAndEverySessionAfterIt() = withCamera { exposureFollowsTheSave() }

    @Test fun aFailedExposureReadIsContainedAndTheNextReadApplies() = withCamera { failedReadsAreContained() }

    @Test fun aStaleFailedRefreshOfAnEndedSessionLeavesTheNextSessionsRequestAlone() = withCamera { staleFailureIsScoped() }

    private fun withCamera(body: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        } else {
            shell("pm grant ${context.packageName} ${Manifest.permission.CAMERA}")
        }
        // The camera-in-use light is a precondition of every open; on a panel without an LED it is the overlay.
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        try {
            body()
        } finally {
            shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW default")
        }
    }

    private fun shell(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
        ).use { it.readBytes() }
    }

    private fun assumeCompensation() {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ranges = manager.cameraIdList.map { manager.getCameraCharacteristics(it).get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) }
        Log.i(TAG, "exposure compensation ranges: $ranges")
        assumeTrue("the emulator camera advertises exposure compensation: $ranges", ranges.any { it != null && it.lower < 0 && it.upper > 0 })
    }

    private fun exposureFollowsTheSave() {
        assumeCompensation()
        val owner = owner()
        try {
            ev = -2f
            val lease = owner.acquire(null) ?: error("no session lease: ${owner.presentation()}")
            val dark = try {
                val dark = brightness(owner)
                // The save, through the call the configuration lane makes, with the lease still holding the session.
                ev = 2f
                owner.onExposureChanged()
                val bright = brightness(owner)
                Log.i(TAG, "live session: ev -2 -> $dark, ev +2 -> $bright")
                assertTrue("live session: the saved bias must reach the open session's picture (ev -2 $dark, ev +2 $bright)", bright > dark + MARGIN)

                // Unchanged: a refresh with the same bias keeps the picture.
                owner.onExposureChanged()
                val again = brightness(owner)
                assertTrue("unchanged bias keeps the picture ($bright, $again)", again > dark + MARGIN)
                dark
            } finally {
                lease.close()
            }

            // Saved with no session open: the next session builds with it (control the base also passes).
            ev = -2f
            owner.onExposureChanged()
            val reopened = owner.acquire(null) ?: error("no session lease after reopen: ${owner.presentation()}")
            try {
                val reopenedDark = brightness(owner)
                Log.i(TAG, "reopened at ev -2 -> $reopenedDark (first session $dark)")
                assertTrue("a reopened session builds with the saved bias ($reopenedDark vs live +2)", reopenedDark < dark + MARGIN)
            } finally {
                reopened.close()
            }
        } finally {
            owner.stop().get()
        }
    }

    /**
     * A read that throws while a session is configured fails that open like any configure fault, and the
     * owner's own reopen builds with the next good read; one that throws on a live refresh leaves the
     * session serving its last request and the next save applies. Either escaping the camera thread would
     * end the process.
     */
    private fun failedReadsAreContained() {
        assumeCompensation()
        val owner = owner()
        try {
            ev = -2f
            failingReads = 1
            val lease = acquireWithin(owner, REOPEN_WITHIN_MS) ?: error("no session after a failed read: ${owner.presentation()}")
            try {
                assertTrue("the failed read was consumed by the open", failingReads == 0)
                val dark = brightness(owner)
                // A failed read issues nothing, so an unchanged setting after it issues nothing either.
                val issued = owner.requestsIssued
                failingReads = 1
                owner.onExposureChanged()
                SystemClock.sleep(HANDLER_MS)
                owner.onExposureChanged()
                SystemClock.sleep(HANDLER_MS)
                assertTrue("an unchanged read after a failed one re-issues nothing", failingReads == 0 && owner.requestsIssued == issued)
                failingReads = 1
                ev = 2f
                owner.onExposureChanged()
                val held = brightness(owner)
                Log.i(TAG, "failed refresh read: ev -2 $dark, held $held")
                assertTrue("a failed refresh read keeps the session's request ($dark, $held)", held < dark + MARGIN && failingReads == 0)
                owner.onExposureChanged()
                val retried = brightness(owner)
                Log.i(TAG, "retried refresh: ev +2 $retried")
                assertTrue("the next good read applies the saved bias ($dark, $retried)", retried > dark + MARGIN)
            } finally {
                lease.close()
            }
        } finally {
            failingReads = 0
            owner.stop().get()
        }
    }

    /**
     * A refresh posted for a session that has since ended can still run on the camera thread. Its failed read must touch
     * only its own session: the next session keeps its request, so an unchanged setting is not issued again.
     */
    private fun staleFailureIsScoped() {
        assumeCompensation()
        val owner = owner()
        try {
            ev = -2f
            val first = owner.acquire(null) ?: error("no session lease: ${owner.presentation()}")
            val ended = attemptId(owner)
            first.close()
            val lease = acquireWithin(owner, REOPEN_WITHIN_MS) ?: error("no second session: ${owner.presentation()}")
            try {
                brightness(owner)
                assertTrue("a new session replaced the first", attemptId(owner) != ended)
                val issued = owner.requestsIssued
                failingReads = 1
                CameraSessionOwner::class.java.getDeclaredMethod("refreshProcessing", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(owner, ended)
                SystemClock.sleep(HANDLER_MS)
                assertTrue("the stale refresh ran its read", failingReads == 0)
                owner.onExposureChanged()
                SystemClock.sleep(HANDLER_MS)
                assertEquals("an unchanged setting is not issued again after a stale failure", issued, owner.requestsIssued)
            } finally {
                lease.close()
            }
        } finally {
            failingReads = 0
            owner.stop().get()
        }
    }

    private fun attemptId(owner: CameraSessionOwner): Long {
        val attempt = CameraSessionOwner::class.java.getDeclaredField("current").apply { isAccessible = true }.get(owner)
            ?: error("no current session")
        return attempt.javaClass.getDeclaredField("id").apply { isAccessible = true }.getLong(attempt)
    }

    private fun acquireWithin(owner: CameraSessionOwner, ms: Long): CameraSessionOwner.Lease? {
        val until = SystemClock.elapsedRealtime() + ms
        while (true) {
            owner.acquire(null)?.let { return it }
            if (SystemClock.elapsedRealtime() > until) return null
            SystemClock.sleep(500)
        }
    }

    private companion object {
        const val REOPEN_WITHIN_MS = 20_000L
        const val HANDLER_MS = 1_000L
        const val TAG = "ExposureAcrossLiveSession"
        const val SETTLE_MS = 3_000L
        const val MARGIN = 8.0
    }
}
