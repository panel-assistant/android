package io.panelassistant.android.platform

import io.panelassistant.android.control.BuiltinDashboard
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for PixelCopy in-app dashboard snapshot eligibility, exact-once bitmap lifecycle
 * across all exit paths (success, error, timeout, late completion, main-thread refusal, request
 * failure), and [BuiltinDashboard] activity-owner handoff.
 */
class DashboardSnapshotCaptureTest {
    private class FakeBitmap {
        val recycles = AtomicInteger()
        fun recycle() { recycles.incrementAndGet() }
    }

    @Test fun pixelCopyEligibilitySeparatesStableOfferFromForegroundCapture() {
        assertFalse(pixelCopyWindowOffered(25, builtinDashboardConfigured = true))
        assertFalse(pixelCopyWindowOffered(28, builtinDashboardConfigured = false))
        assertTrue(pixelCopyWindowOffered(26, builtinDashboardConfigured = true))
        assertTrue(pixelCopyWindowOffered(28, builtinDashboardConfigured = true))
        assertTrue(pixelCopyWindowOffered(29, builtinDashboardConfigured = true))

        assertFalse(pixelCopyWindowSupported(25, foreground = true, registered = true))
        assertTrue(pixelCopyWindowSupported(26, foreground = true, registered = true))
        assertTrue(pixelCopyWindowSupported(28, foreground = true, registered = true))
        assertTrue(pixelCopyWindowSupported(29, foreground = true, registered = true))
        assertTrue(pixelCopyWindowSupported(30, foreground = true, registered = true))
        assertFalse(pixelCopyWindowSupported(28, foreground = false, registered = true))
        assertFalse(pixelCopyWindowSupported(28, foreground = true, registered = false))
    }

    @Test fun displayCoordinateAlignmentRefusesOffsetCroppedMultiWindowAndScaledWindows() {
        assertTrue(windowMatchesDisplayCoordinates(0, 0, 1280, 800, 1280, 800))
        assertFalse("top-left x offset would shift injected taps", windowMatchesDisplayCoordinates(12, 0, 1280, 800, 1280, 800))
        assertFalse("top-left y offset would shift injected taps", windowMatchesDisplayCoordinates(0, 48, 1280, 800, 1280, 800))
        assertFalse("cropped height mismatches display dimensions", windowMatchesDisplayCoordinates(0, 0, 1280, 752, 1280, 800))
        assertFalse("cropped width mismatches display dimensions", windowMatchesDisplayCoordinates(0, 0, 1200, 800, 1280, 800))
        assertFalse("multi-window mode is refused", windowMatchesDisplayCoordinates(0, 0, 1280, 800, 1280, 800, multiWindow = true))
        assertFalse("scaled x window is refused", windowMatchesDisplayCoordinates(0, 0, 1280, 800, 1280, 800, scaleX = 0.9f))
        assertFalse("scaled y window is refused", windowMatchesDisplayCoordinates(0, 0, 1280, 800, 1280, 800, scaleY = 1.1f))
        assertFalse("zero size is refused", windowMatchesDisplayCoordinates(0, 0, 0, 800, 0, 800))
    }

    @Test fun successfulCopyReturnsPngAndRecyclesBitmapExactlyOnce() {
        val bitmap = FakeBitmap()
        val expected = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d)
        val png = runWindowSnapshotCopy(
            timeoutMs = 500,
            maxBytes = 1024,
            isMainThread = { false },
            postMain = { it.run(); true },
            startOnMain = { onFinished ->
                onFinished(bitmap, true)
                true
            },
            encodePng = { expected },
            recycle = FakeBitmap::recycle,
        )
        assertArrayEquals(expected, png)
        assertEquals(1, bitmap.recycles.get())
    }

    @Test fun mainThreadAndInvalidInputsRefuseWithoutPosting() {
        var posted = 0
        assertNull(
            runWindowSnapshotCopy<FakeBitmap>(
                timeoutMs = 500,
                maxBytes = 1024,
                isMainThread = { true },
                postMain = { posted++; it.run(); true },
                startOnMain = { true },
                encodePng = { byteArrayOf(1) },
                recycle = FakeBitmap::recycle,
            ),
        )
        assertNull(
            runWindowSnapshotCopy<FakeBitmap>(
                timeoutMs = 0,
                maxBytes = 1024,
                isMainThread = { false },
                postMain = { posted++; it.run(); true },
                startOnMain = { true },
                encodePng = { byteArrayOf(1) },
                recycle = FakeBitmap::recycle,
            ),
        )
        assertEquals(0, posted)
    }

    @Test fun failedCopyRecyclesBitmapOnceAndReturnsNull() {
        val bitmap = FakeBitmap()
        var encoded = 0
        val png = runWindowSnapshotCopy(
            timeoutMs = 500,
            maxBytes = 1024,
            isMainThread = { false },
            postMain = { it.run(); true },
            startOnMain = { onFinished ->
                onFinished(bitmap, false)
                true
            },
            encodePng = { encoded++; byteArrayOf(1) },
            recycle = FakeBitmap::recycle,
        )
        assertNull(png)
        assertEquals(0, encoded)
        assertEquals(1, bitmap.recycles.get())
    }

    @Test fun timedOutCopyNeverRecyclesInFlightBitmapUntilLateCallbackFinishes() {
        val bitmap = FakeBitmap()
        val deferred = AtomicReference<((FakeBitmap, Boolean) -> Unit)?>()
        val started = CountDownLatch(1)
        val png = runWindowSnapshotCopy(
            timeoutMs = 40,
            maxBytes = 1024,
            isMainThread = { false },
            postMain = { task ->
                Thread { task.run() }.start()
                true
            },
            startOnMain = { onFinished ->
                deferred.set(onFinished)
                started.countDown()
                true
            },
            encodePng = { byteArrayOf(1, 2, 3) },
            recycle = FakeBitmap::recycle,
        )
        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertNull(png)
        assertEquals("in-flight bitmap must not be recycled while RenderThread still owns it", 0, bitmap.recycles.get())

        // When RenderThread finishes late, the callback owns cleanup and recycles exactly once.
        requireNotNull(deferred.get()).invoke(bitmap, true)
        assertEquals(1, bitmap.recycles.get())
    }

    @Test fun rejectedPostOrStartFailureOrOversizedPngReturnsNullWithoutLeakingBitmap() {
        assertNull(
            runWindowSnapshotCopy<FakeBitmap>(
                timeoutMs = 500,
                maxBytes = 1024,
                isMainThread = { false },
                postMain = { false },
                startOnMain = { true },
                encodePng = { byteArrayOf(1) },
                recycle = FakeBitmap::recycle,
            ),
        )
        assertNull(
            runWindowSnapshotCopy<FakeBitmap>(
                timeoutMs = 500,
                maxBytes = 1024,
                isMainThread = { false },
                postMain = { it.run(); true },
                startOnMain = { false },
                encodePng = { byteArrayOf(1) },
                recycle = FakeBitmap::recycle,
            ),
        )
        val oversized = FakeBitmap()
        assertNull(
            runWindowSnapshotCopy(
                timeoutMs = 500,
                maxBytes = 3,
                isMainThread = { false },
                postMain = { it.run(); true },
                startOnMain = { onFinished ->
                    onFinished(oversized, true)
                    true
                },
                encodePng = { byteArrayOf(1, 2, 3, 4) },
                recycle = FakeBitmap::recycle,
            ),
        )
        assertEquals(1, oversized.recycles.get())
    }

    @Test fun builtinDashboardOwnerLifecycleGatesSnapshotAvailabilityAndSurvivesOverlappingDestroy() {
        val owner1 = BuiltinDashboard.acquireActivityOwner()
        try {
            val png1 = byteArrayOf(1, 2, 3)
            BuiltinDashboard.setSnapshotCapture(owner1) { png1 }
            assertTrue(BuiltinDashboard.hasSnapshotCapture())
            assertNull("backgrounded activity must not serve a snapshot", BuiltinDashboard.captureSnapshot(500))

            BuiltinDashboard.setActivityForeground(owner1, true)
            assertArrayEquals(png1, BuiltinDashboard.captureSnapshot(500))

            BuiltinDashboard.setActivityForeground(owner1, false)
            assertNull(BuiltinDashboard.captureSnapshot(500))

            val owner2 = BuiltinDashboard.acquireActivityOwner()
            val png2 = byteArrayOf(4, 5, 6)
            BuiltinDashboard.setSnapshotCapture(owner2) { png2 }
            BuiltinDashboard.setActivityForeground(owner2, true)
            // Late destroy of owner1 must never clear owner2's snapshot capture.
            BuiltinDashboard.releaseActivityOwner(owner1)
            assertTrue(BuiltinDashboard.hasSnapshotCapture())
            assertArrayEquals(png2, BuiltinDashboard.captureSnapshot(500))

            BuiltinDashboard.releaseActivityOwner(owner2)
            assertFalse(BuiltinDashboard.hasSnapshotCapture())
            assertNull(BuiltinDashboard.captureSnapshot(500))
        } finally {
            BuiltinDashboard.releaseActivityOwner(owner1)
        }
    }

    @Test fun builtinDashboardSnapshotOffersWhileBackgroundedAndCapturesOnceResumed() {
        val owner = BuiltinDashboard.acquireActivityOwner()
        var builtin = true
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 28)
        val snapshot = BuiltinDashboardSnapshot(
            builtinDashboardConfigured = { builtin },
            sdkInt = { 28 },
        )
        try {
            BuiltinDashboard.setSnapshotCapture(owner) { png }
            BuiltinDashboard.setActivityForeground(owner, false)
            assertTrue("stable support is advertised while dashboard is backgrounded", snapshot.canOffer())
            assertFalse("capture remains gated on foreground", snapshot.canCapture())
            assertNull(snapshot.capturePng(500))

            BuiltinDashboard.setActivityForeground(owner, true)
            assertTrue(snapshot.canOffer())
            assertTrue(snapshot.canCapture())
            assertArrayEquals(png, snapshot.capturePng(500))

            builtin = false
            assertFalse("external dashboard must not advertise PixelCopy support", snapshot.canOffer())
        } finally {
            BuiltinDashboard.releaseActivityOwner(owner)
        }
    }
}
