package io.panelassistant.android.camera

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.audio.MicLease
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicState
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant (the source half of app shared-state 22): the camera's AAC source tells its owner exactly once when it
 * stops by itself, and never when the owner closes it, so the RTSP server can replace a silent source. Runs the real
 * [AndroidCameraAudioSource] over the platform AAC encoder; only the shared microphone is a stand-in, fed from this
 * thread as the capture thread would. A revoked admission is the self-stop driven here (an encoder error takes the
 * same retire path, but the platform encoder cannot be made to fail on demand).
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class CameraAudioSourceRetirementInstrumentedTest {
    private class Microphone : MicrophoneSource {
        var consumer: PcmConsumer? = null
        val closes = AtomicInteger()
        /** Runs inside lease(), before it returns: a capture thread whose first frame beats the acquisition. */
        var duringLease: (() -> Unit)? = null
        override val state: StateFlow<MicState> = MutableStateFlow(MicState.Closed)
        override fun lease(purpose: MicPurpose, priority: Int, consumer: PcmConsumer, queueFrames: Int): MicLease {
            this.consumer = consumer
            duringLease?.invoke()
            return object : MicLease {
                override val purpose = purpose
                override val priority = priority
                override val active = true
                override fun pause() {}
                override fun resume() {}
                override fun close() { closes.incrementAndGet() }
            }
        }

        private var sample = 0
        fun frame() {
            val samples = ShortArray(160) { ((sample++ % 40) * 400 - 8000).toShort() }
            requireNotNull(consumer).onFrame(PcmFrame(samples, timestampNs = System.nanoTime()))
        }
    }

    private class Rig {
        val microphone = Microphone()
        @Volatile var admitted = true
        val foreground = CopyOnWriteArrayList<Boolean>()
        val units = AtomicInteger()
        val retired = AtomicInteger()
        val source = AndroidCameraAudioSource(
            source = { microphone },
            admitted = { admitted },
            foreground = { active -> foreground += active; true },
            log = { _, _ -> },
        )

        fun start(): AutoCloseable {
            assertTrue("the emulator must offer an AAC encoder", source.available())
            return assertNotNullAndGet(source.start({ _, _ -> units.incrementAndGet() }, { retired.incrementAndGet() }))
        }

        /** Feed capture until the encoder has produced audio; AAC needs several 10 ms frames per unit. */
        fun untilAudio() {
            repeat(500) {
                if (units.get() > 0) return
                microphone.frame()
                Thread.sleep(2)
            }
            assertTrue("the encoder must produce audio", units.get() > 0)
        }

        private fun assertNotNullAndGet(lease: AutoCloseable?): AutoCloseable {
            assertNotNull("the source must start", lease)
            return lease!!
        }
    }

    @Test fun aRevokedAdmissionAfterAudioTellsTheOwnerOnceAndDeliversNothingMore() {
        val rig = Rig()
        val lease = rig.start()
        rig.untilAudio()
        rig.admitted = false
        rig.microphone.frame()
        assertEquals("the owner hears of the stop once", 1, rig.retired.get())
        val delivered = rig.units.get()
        repeat(50) { rig.microphone.frame() }
        assertEquals("nothing is delivered after the stop", delivered, rig.units.get())
        assertEquals("the microphone lease is released", 1, rig.microphone.closes.get())
        assertEquals("the foreground claim is released", listOf(true, false), rig.foreground.toList())
        lease.close()
        assertEquals("the owner's later close is not a second stop", 1, rig.retired.get())
    }

    @Test fun aRevokedAdmissionBeforeAnyAudioTellsTheOwnerOnce() {
        val rig = Rig()
        rig.start()
        rig.admitted = false
        rig.microphone.frame()
        rig.microphone.frame()
        assertEquals(1, rig.retired.get())
        assertEquals(0, rig.units.get())
    }

    @Test fun aStopDuringAcquisitionTellsTheOwnerOnceAndReleasesEverything() {
        val rig = Rig()
        rig.microphone.duringLease = {
            rig.admitted = false
            rig.microphone.frame()
        }
        val lease = rig.start()
        assertEquals("the owner hears of the stop once", 1, rig.retired.get())
        assertEquals("the handed-back microphone lease is closed", 1, rig.microphone.closes.get())
        assertEquals("the foreground claim is released", listOf(true, false), rig.foreground.toList())
        lease.close()
        assertEquals("the owner's later close is not a second stop", 1, rig.retired.get())
        assertEquals(0, rig.units.get())
    }

    @Test fun controlTheOwnersCloseIsNotReportedAsAStop() {
        val rig = Rig()
        val lease = rig.start()
        rig.untilAudio()
        lease.close()
        repeat(20) { rig.microphone.frame() }
        assertEquals(0, rig.retired.get())
        assertEquals("the microphone lease is released", 1, rig.microphone.closes.get())
    }
}
