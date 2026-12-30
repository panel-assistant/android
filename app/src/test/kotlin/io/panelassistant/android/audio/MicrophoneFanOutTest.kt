package io.panelassistant.android.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the shared microphone core, with the hardware replaced by a device the test clocks.
 *
 * Every wait ends in an assertion rather than an exception, deliberately: a test that dies with a
 * timeout exception proves nothing to a mutation battery, which credits a kill only for an assertion
 * failure in the method it named.
 */
class MicrophoneFanOutTest {

    private val sources = mutableListOf<MicrophoneFanOut>()
    private val gates = mutableListOf<CountDownLatch>()

    @After
    fun releaseEverything() {
        // Free any wedged consumer first, or the shutdowns below would each burn their whole budget.
        gates.forEach { it.countDown() }
        sources.forEach { runCatching { it.shutdown(2_000L) } }
    }

    // ---- (a) a slow consumer costs only its own lease --------------------------------------------

    @Test
    fun slowConsumerLosesOldestFramesWhileSiblingKeepsCadence() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val gate = gate()
        val slow = GatedConsumer(gate)
        val fast = RecordingConsumer()
        // The slow lease is taken first, so it is also enqueued first on every frame: once the fast
        // sibling has frame N, the slow lease has certainly been offered it too.
        val slowLease = fan.lease(MicPurpose.ASSIST, consumer = slow, queueFrames = SLOW_QUEUE)
        val fastLease = fan.lease(MicPurpose.WAKE_WORD, consumer = fast, queueFrames = 4 * FRAMES)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        device.offerFrames(FRAMES)

        awaitTrue("the fast lease receives every frame while its sibling is blocked") {
            fast.frames.get() == FRAMES
        }
        assertEquals("capture read every offered frame without waiting on the blocked consumer", FRAMES, device.framesRead)
        assertEquals("the blocked consumer has delivered nothing yet", 0, slow.frames.get())

        gate.countDown()

        awaitTrue("every frame is either delivered to the slow lease or reported as dropped") {
            slow.frames.get() + slow.dropped.get() == FRAMES
        }
        assertTrue("the slow lease is told about its gap", slow.dropped.get() > 0)
        assertTrue(
            "the slow lease keeps no more than its queue depth plus the frame it was holding, was ${slow.frames.get()}",
            slow.frames.get() <= SLOW_QUEUE + 1,
        )
        assertEquals("the fast lease loses nothing", 0, fast.dropped.get())

        slowLease.close()
        fastLease.close()
    }

    // ---- (b) a throwing consumer is isolated -----------------------------------------------------

    @Test
    fun throwingConsumerIsIsolatedFromCaptureAndSiblings() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val thrower = ThrowingConsumer()
        val healthy = RecordingConsumer()
        val throwingLease = fan.lease(MicPurpose.ASSIST, consumer = thrower, queueFrames = 4 * FRAMES)
        val healthyLease = fan.lease(MicPurpose.WAKE_WORD, consumer = healthy, queueFrames = 4 * FRAMES)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        device.offerFrames(FRAMES)

        awaitTrue("the healthy sibling receives every frame") { healthy.frames.get() == FRAMES }
        awaitTrue("the throwing consumer keeps being offered frames") { thrower.attempts.get() == FRAMES }
        assertEquals("capture is unaffected by a consumer that throws", FRAMES, device.framesRead)
        val state = fan.state.value
        assertTrue("capture stays open through the failures, was $state", state is MicState.Open)

        throwingLease.close()
        healthyLease.close()
    }

    // ---- (c) the device follows the leases -------------------------------------------------------

    @Test
    fun firstLeaseOpensTheDeviceAndTheLastReleaseClosesIt() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        assertEquals("an unleased source is closed", MicState.Closed, fan.state.value)

        val first = fan.lease(MicPurpose.WAKE_WORD, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        val second = fan.lease(MicPurpose.ASSIST, consumer = RecordingConsumer(), queueFrames = 8)
        assertEquals("a second lease shares the already-open device", 1, device.openCount.get())
        assertEquals("both holders are listed", 2, holders(fan).size)

        first.close()
        assertEquals("the device stays open while a lease is still held", 0, device.closeCount.get())
        assertEquals("one holder remains", 1, holders(fan).size)

        second.close()
        assertEquals("releasing the last lease closes the device", 1, device.closeCount.get())
        assertEquals("no holders remain", MicState.Closed, fan.state.value)
    }

    @Test
    fun aLeaseTakenWhileCaptureIsExitingGetsItsOwnCapture() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val first = fan.lease(MicPurpose.ASSIST, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        // The device already calls back into the test between "capture has stopped" and "capture has
        // finished", which is the whole width of the race. Taking the lease from there reproduces it
        // exactly, on one thread, with no timing to get lucky about.
        val late = RecordingConsumer()
        val second = AtomicReference<MicLease?>()
        device.onClose = {
            device.onClose = null
            second.set(fan.lease(MicPurpose.WAKE_WORD, consumer = late, queueFrames = 8))
        }

        first.close()

        awaitTrue("the lease taken during the exit gets a capture of its own") { device.openCount.get() == 2 }
        device.offerFrames(2)
        awaitTrue("and receives frames") { late.frames.get() == 2 }
        assertTrue("the late holder is listed as capturing", holders(fan).single().active)

        second.get()?.close()
    }

    // ---- (d) pause and resume --------------------------------------------------------------------

    @Test
    fun pauseStopsDeliveryAndResumeRestartsWithoutReopeningTheDevice() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val consumer = RecordingConsumer()
        val lease = fan.lease(MicPurpose.ASSIST, consumer = consumer, queueFrames = 64)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        device.offerFrames(5)
        awaitTrue("frames arrive while the lease is active") { consumer.frames.get() == 5 }

        lease.pause()
        device.offerFrames(5, from = 5)
        // One read per frame here, so an eleventh read begins only once frame 9 has been fanned out: waiting on
        // the samples alone let a descheduled capture thread fan frame 9 out after the resume below.
        awaitTrue("capture keeps reading while the lease is paused") { device.reads.get() > 10 }
        assertEquals("a paused lease is delivered nothing", 5, consumer.frames.get())
        assertEquals("a pause is not a dropped-frame gap", 0, consumer.dropped.get())
        assertFalse("a paused holder is not active", holders(fan).single().active)

        // Frame 10's read is already waiting when the lease resumes, so it is refused whole.
        awaitTrue("capture waits for frame 10") { device.waitingForAudio }
        lease.resume()
        device.offerFrames(6, from = 10)
        awaitTrue("delivery restarts on resume") { consumer.frames.get() == 10 }
        assertEquals("resume does not reopen the device", 1, device.openCount.get())
        assertEquals("resume does not release the device", 0, device.closeCount.get())
        assertTrue("a resumed holder is active again", holders(fan).single().active)

        lease.close()
    }

    /**
     * A wake-word scorer keeps streaming state from before a pause; the first frame after the pause has to
     * come with word that it is stale, or the scorer fires again on the phrase that started the turn. A frame
     * whose capture began before the resume is refused whole: part of it was heard before.
     */
    @Test
    fun resumeTellsTheConsumerOnceBeforeItsFirstFrameCapturedWhollyAfterIt() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val events = CopyOnWriteArrayList<String>()
        val consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) { events += "frame ${frame.samples[0] / 1_000}" }
            override fun onDropped(count: Int) { events += "dropped $count" }
            override fun onReset() { events += "reset" }
            override fun onResumed() { events += "resumed" }
        }
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = consumer, queueFrames = 64)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }
        device.offerFrames(2)
        awaitTrue("frames arrive while the lease is active") { events.size == 2 }

        lease.pause()
        device.offerFrames(2, from = 2)
        // Frame 4 is half read when the lease resumes: the read is blocked waiting for the rest.
        device.offerFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME / 2) { i -> (4_000 + i).toShort() })
        awaitTrue("capture is part way through frame 4") { device.samples == 4 * MicrophoneSource.SAMPLES_PER_FRAME + MicrophoneSource.SAMPLES_PER_FRAME / 2 }
        lease.resume()
        device.offerFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME / 2) { i -> (4_080 + i).toShort() })
        device.offerFrames(2, from = 5)
        awaitTrue("delivery restarts on resume") { events.lastOrNull() == "frame 6" }

        assertEquals(listOf("frame 0", "frame 1", "resumed", "frame 5", "frame 6"), events.toList())
        lease.close()
    }

    /**
     * A frame the delivery thread has already taken when the lease pauses is audio from before the pause. A
     * turn that ends while it is still on its way must not have it delivered after the resume.
     */
    @Test
    fun aFrameTakenForDeliveryBeforeAPauseIsNotDeliveredAfterIt() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val events = CopyOnWriteArrayList<String>()
        val firstFrameHeld = gate()
        val dropHeld = gate()
        val inDrop = CountDownLatch(1)
        val consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) {
                events += "frame ${frame.samples[0] / 1_000}"
                if (events.size == 1) firstFrameHeld.await(5, TimeUnit.SECONDS)
            }
            override fun onDropped(count: Int) {
                events += "dropped"
                inDrop.countDown()
                dropHeld.await(5, TimeUnit.SECONDS)
            }
            override fun onResumed() { events += "resumed" }
        }
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = consumer, queueFrames = 2)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }
        device.offerFrames(1)
        awaitTrue("the consumer holds frame 0") { events.toList() == listOf("frame 0") }
        // Four more arrive for a queue of two, so the oldest two are dropped.
        device.offerFrames(4, from = 1)
        awaitTrue("capture queued frame 4 and waits for frame 5") { device.framesRead == 5 && device.waitingForAudio }
        firstFrameHeld.countDown()
        // The next frame is taken with its drop report, and the consumer holds the report.
        assertTrue("the next frame is on its way", inDrop.await(5, TimeUnit.SECONDS))
        // A whole turn starts and ends while that frame is still on its way.
        lease.pause()
        lease.resume()
        dropHeld.countDown()
        device.offerFrames(2, from = 5)
        awaitTrue("delivery restarts after the turn") { events.lastOrNull() == "frame 6" }

        // Frame 3 was on its way with the drop report; frame 5's read was waiting at the resume.
        assertEquals(listOf("frame 0", "dropped", "resumed", "frame 6"), events.toList())
        lease.close()
    }

    /**
     * A converting device can hold samples from a recorder read made before the resume, and hand them over as
     * the start of the next frame. That frame began before the resume, however late its first read call.
     */
    @Test
    fun aFrameStartingWithSamplesAConvertingDeviceHeldFromBeforeTheResumeIsRefused() =
        heldSamplesAcrossAResume { converting -> { converting } }

    /** The same through a requested capture route, which wraps the converting device the panel opens. */
    @Test
    fun aRequestedRouteRefusesAFrameStartingWithSamplesHeldFromBeforeTheResume() =
        heldSamplesAcrossAResume { converting ->
            FallbackCaptureDevices(CaptureRoute(sampleRateHz = 48_000), build = { converting })
        }

    /** The same once a requested route that would not start has fallen back to the canonical one. */
    @Test
    fun aFallenBackRouteRefusesAFrameStartingWithSamplesHeldFromBeforeTheResume() =
        heldSamplesAcrossAResume { converting ->
            val refusing = object : PcmCaptureDevice {
                override fun open() = false
                override fun read(into: ShortArray, offsetSamples: Int, maxSamples: Int) = 0
                override fun stop() = Unit
                override fun close() = Unit
            }
            FallbackCaptureDevices(CaptureRoute(sampleRateHz = 48_000), build = { route -> if (route == CaptureRoute()) converting else refusing })
        }

    /**
     * Converting a recorder that is not 16 kHz mono carries audio across reads in more than held output: the
     * resampler's history and half a channel pair. Loud audio heard while paused, then silence after the resume:
     * every frame admitted after the resume must be silent in full, and only a few frames may be refused for it.
     */
    @Test
    fun theResamplerHistoryFromBeforeTheResumeReachesNoAdmittedFrameAt48kHz() = freshAfterResume(48_000, channels = 1)

    @Test
    fun theResamplerHistoryFromBeforeTheResumeReachesNoAdmittedFrameAt44kHz() = freshAfterResume(44_100, channels = 1)

    /** A stereo read ending half-way through a pair keeps that half for the next read. */
    @Test
    fun halfAStereoPairFromBeforeTheResumeReachesNoAdmittedFrame() =
        // 159 pairs and a half, then one pair and a half: the frame ends with half a pair kept.
        freshAfterResume(MicrophoneSource.SAMPLE_RATE_HZ, channels = 2, pausedReads = listOf(319, 2))

    @Test
    fun aRequestedRouteKeepsTheResamplerHistoryFromBeforeTheResumeOutOfAdmittedFrames() =
        freshAfterResume(48_000, channels = 1) { recorder ->
            FallbackCaptureDevices(CaptureRoute(sampleRateHz = 48_000), build = { ConvertingCaptureDevice(recorder as FormattedCaptureDevice, CaptureDownmix.AVERAGE, 0) })
        }

    /**
     * The recorder's own ring can hold audio captured before the resume, unread, when the capture thread fell
     * behind; the next reads hand it back. On the canonical route the recorder's device is used as it is.
     */
    @Test
    fun theRecorderRingFromBeforeTheResumeReachesNoAdmittedFrame() =
        freshAfterResume(MicrophoneSource.SAMPLE_RATE_HZ, channels = 1, ringFrames = 1_280, backlog = 2) { recorder -> { recorder } }

    /** Converted: the ring and the resampler's history together. */
    @Test
    fun theRecorderRingAndTheResamplerHistoryReachNoAdmittedFrameAt48kHz() =
        freshAfterResume(48_000, channels = 1, ringFrames = 3_840, backlog = 2)

    /** As the panel builds it: a requested route whose devices convert what the recorder's device reads. */
    @Test
    fun aRequestedRouteKeepsTheRecorderRingFromBeforeTheResumeOutOfAdmittedFrames() =
        freshAfterResume(48_000, channels = 1, ringFrames = 3_840, backlog = 2) { recorder ->
            FallbackCaptureDevices(CaptureRoute(sampleRateHz = 48_000), build = { ConvertingCaptureDevice(recorder as FormattedCaptureDevice, CaptureDownmix.AVERAGE, 0) })
        }

    /**
     * The recorder starts recording as it opens, so a lease resumed while it opens finds audio in the ring from
     * before the resume: the first frame must not hand it over.
     */
    @Test
    fun aResumeWhileTheRecorderOpensKeepsWhatItRecordedFromBeforeOutOfAdmittedFrames() =
        resumeWhileTheRecorderOpens(ringFramesBuilt = 1_280, ringFramesRecording = 1_280)

    /** The platform may give the ring more room as recording starts: the larger ring is what may hold old audio. */
    @Test
    fun aRingThatGrowsAsRecordingStartsKeepsWhatItRecordedFromBeforeOutOfAdmittedFrames() =
        resumeWhileTheRecorderOpens(ringFramesBuilt = 1_280, ringFramesRecording = 2_560)

    /** A capture thread may ask a recorder released under it: the answer is a size, not an exception. */
    @Test
    fun aReleasedRecorderStillReportsTheRingItWasBuiltWith() {
        @Suppress("DEPRECATION")
        val record = object : android.media.AudioRecord(0, MicrophoneSource.SAMPLE_RATE_HZ, 16, 2, 4_096) {
            @Volatile var released = false
            override fun getBufferSizeInFrames(): Int =
                if (released) throw IllegalStateException("Unable to retrieve AudioRecord pointer for frameCount()") else 1_280
            override fun release() { released = true }
        }
        val format = RecorderFormat(source = 0, sampleRateHz = MicrophoneSource.SAMPLE_RATE_HZ, channels = 1)
        val recorder = AudioRecordRecorder(record, format, ArmedEchoCanceller.OFF)
        recorder.release()
        assertEquals(1_280, recorder.ringFrames)
    }

    /**
     * Drives the real binding onto `AudioRecord` ([AudioRecordRecorder]) and the real recorder device: the lease
     * pauses, the recorder starts and loud audio fills its ring, the lease resumes, then the start returns and
     * silence follows.
     */
    private fun resumeWhileTheRecorderOpens(ringFramesBuilt: Int, ringFramesRecording: Int) {
        val ring = java.util.concurrent.LinkedBlockingDeque<ShortArray>()
        val starting = CountDownLatch(1)
        val started = CountDownLatch(1).also { gates.add(it) }
        @Suppress("DEPRECATION")
        val record = object : android.media.AudioRecord(0, MicrophoneSource.SAMPLE_RATE_HZ, 16, 2, 4_096) {
            @Volatile var ringFrames = ringFramesBuilt
            @Volatile var recording = false
            override fun getBufferSizeInFrames(): Int = ringFrames
            override fun getRecordingState(): Int = if (recording) RECORDSTATE_RECORDING else RECORDSTATE_STOPPED
            override fun startRecording() {
                ringFrames = ringFramesRecording
                recording = true
                starting.countDown()
                started.await(5, TimeUnit.SECONDS)
            }
            override fun read(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int): Int {
                val chunk = ring.take()
                if (chunk.isEmpty()) return 0
                chunk.copyInto(audioData, offsetInShorts, 0, chunk.size)
                return chunk.size
            }
            override fun stop() { ring.offer(ShortArray(0)) }
            override fun release() = Unit
        }
        val format = RecorderFormat(source = 0, sampleRateHz = MicrophoneSource.SAMPLE_RATE_HZ, channels = 1)
        val fan = fanOutOf({ AudioRecordCaptureDevice({ AudioRecordRecorder(record, format, ArmedEchoCanceller.OFF) }) })
        val peaks = LinkedBlockingQueue<Any>()
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) { peaks.put(frame.samples.maxOf { kotlin.math.abs(it.toInt()) }) }
            override fun onResumed() { peaks.put("resumed") }
        }, queueFrames = 64)
        lease.pause()
        assertTrue("the recorder is opening", starting.await(5, TimeUnit.SECONDS))
        // Recording has begun: the turn's audio reaches the ring before the lease resumes.
        val ringFramesOut = ringFramesRecording / MicrophoneSource.SAMPLES_PER_FRAME
        repeat(ringFramesOut) { ring.put(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { 16_000 }) }
        lease.resume()
        started.countDown()
        repeat(8 + ringFramesOut) { ring.put(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME)) }

        assertEquals("resumed", peaks.poll(5, TimeUnit.SECONDS))
        assertEquals("the first frame after the resume holds nothing recorded before it", 0, peaks.poll(5, TimeUnit.SECONDS))
        lease.close()
    }

    /**
     * Drives the real recorder device ([AudioRecordCaptureDevice]) over a scripted recorder whose queue is its ring.
     * [devices] composes the fan-out's devices from that recorder device; by default it converts what it reads.
     */
    private fun freshAfterResume(
        rateHz: Int,
        channels: Int,
        pausedReads: List<Int>? = null,
        ringFrames: Int = 0,
        backlog: Int = 0,
        devices: (PcmCaptureDevice) -> () -> PcmCaptureDevice = { recorder ->
            val converting = ConvertingCaptureDevice(recorder as FormattedCaptureDevice, CaptureDownmix.AVERAGE, warmupReads = 0)
            ({ converting })
        },
    ) {
        val readSize = rateHz / 100 * channels
        val reads = java.util.concurrent.LinkedBlockingDeque<ShortArray>()
        val waiting = java.util.concurrent.atomic.AtomicBoolean(false)
        val taken = AtomicInteger()
        val recorder = object : PcmRecorder {
            override val format = RecorderFormat(source = 0, sampleRateHz = rateHz, channels = channels)
            override val ringFrames = ringFrames
            override fun startRecording() = true
            override fun release() = Unit
            override fun read(into: ShortArray, offsetSamples: Int, maxSamples: Int): Int {
                waiting.set(true)
                val chunk = try { reads.take() } finally { waiting.set(false) }
                taken.incrementAndGet()
                if (chunk.isEmpty()) return 0
                val count = minOf(chunk.size, maxSamples)
                // What the recorder could not hand over is the start of its next read.
                if (count < chunk.size) reads.putFirst(chunk.copyOfRange(count, chunk.size))
                chunk.copyInto(into, offsetSamples, 0, count)
                return count
            }
            override fun stop() { reads.offer(ShortArray(0)) }
        }
        val device = AudioRecordCaptureDevice({ recorder })
        // While the turn runs the capture thread is stopped as it begins a frame, so the resume falls between two
        // frames: what the device carries then opens the first frame after the resume.
        val holdAtFrameStart = java.util.concurrent.atomic.AtomicBoolean(false)
        val heldAtFrameStart = java.util.concurrent.atomic.AtomicBoolean(false)
        val releaseFrameStart = CountDownLatch(1).also { gates.add(it) }
        val framesBegun = AtomicInteger()
        val framesDelivered = AtomicInteger()
        val fan = MicrophoneFanOut(
            deviceFactory = devices(device),
            nanoTime = {
                framesBegun.incrementAndGet()
                if (holdAtFrameStart.get()) {
                    heldAtFrameStart.set(true)
                    try { releaseFrameStart.await(5, TimeUnit.SECONDS) } finally { heldAtFrameStart.set(false) }
                }
                0L
            },
            threadNamePrefix = "test-mic",
            rebuildScheduler = { _, _ -> AutoCloseable {} },
        )
        sources.add(fan)
        val events = LinkedBlockingQueue<Any>()
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) {
                events.put(frame.samples.maxOf { kotlin.math.abs(it.toInt()) })
                framesDelivered.incrementAndGet()
            }
            override fun onResumed() { events.put("resumed") }
        }, queueFrames = 64)
        fun loud(size: Int = readSize) = ShortArray(size) { 16_000 }
        repeat(2) { reads.put(loud()) }
        assertNotNull("a frame arrives before the turn", events.poll(5, TimeUnit.SECONDS))
        awaitTrue("capture waits for more audio before the turn") { taken.get() == 2 && reads.isEmpty() && waiting.get() }
        // A frame already handed to the consumer finishes after a pause, so one still on its way here could be
        // recorded after the events are cleared. Capture has begun one more frame than it has completed.
        awaitTrue("the consumer has every frame from before the turn") { framesDelivered.get() == framesBegun.get() - 1 }

        lease.pause()
        holdAtFrameStart.set(true)
        // Loud reads during the turn, one at a time, until a frame ends with all of them read.
        val duringTurn = ArrayDeque((pausedReads ?: emptyList()) + List(4) { readSize })
        while (!heldAtFrameStart.get()) {
            assertTrue("a frame ends during the turn", duringTurn.isNotEmpty())
            val before = taken.get()
            reads.put(loud(duringTurn.removeFirst()))
            awaitTrue("capture has read what was said") { taken.get() > before && reads.isEmpty() && (waiting.get() || heldAtFrameStart.get()) }
        }
        // Said during the turn while capture was behind: still in the recorder's ring, unread, at the resume.
        repeat(backlog) { reads.put(loud()) }
        events.clear()
        lease.resume()
        holdAtFrameStart.set(false)
        releaseFrameStart.countDown()
        // The ring's worth of frames may be refused besides those the converter carries.
        val ringFramesOut = (ringFrames.toLong() * MicrophoneSource.SAMPLE_RATE_HZ / rateHz / MicrophoneSource.SAMPLES_PER_FRAME).toInt()
        val silentReads = 8 + ringFramesOut
        repeat(silentReads) { reads.put(ShortArray(readSize)) }
        repeat(3) { reads.put(loud()) }

        assertEquals("resumed", events.poll(5, TimeUnit.SECONDS))
        assertEquals("the first frame after the resume holds nothing heard before it", 0, events.poll(5, TimeUnit.SECONDS))
        var silentFrames = 1
        var peak = events.poll(5, TimeUnit.SECONDS)
        while (peak == 0) {
            silentFrames += 1
            peak = events.poll(5, TimeUnit.SECONDS)
        }
        assertNotNull("the listener hears the room again after the silence", peak)
        // Refused: the frame being read at the resume, and the frames the device's carried audio reaches.
        assertTrue("only a few frames refused after the resume: $silentFrames of $silentReads admitted", silentFrames >= silentReads - 3 - ringFramesOut)
        reads.put(ShortArray(0))
        lease.close()
    }

    private fun heldSamplesAcrossAResume(devices: (PcmCaptureDevice) -> () -> PcmCaptureDevice) {
        val chunks = LinkedBlockingQueue<ShortArray>()
        val recorder = object : FormattedCaptureDevice {
            override val format = RecorderFormat(source = 0, sampleRateHz = MicrophoneSource.SAMPLE_RATE_HZ, channels = 1)
            override fun open() = true
            override fun read(into: ShortArray, offsetSamples: Int, maxSamples: Int): Int {
                val chunk = chunks.take()
                if (chunk.isEmpty()) return 0
                chunk.copyInto(into, offsetSamples)
                return chunk.size
            }
            override fun stop() { chunks.offer(ShortArray(0)) }
            override fun close() = Unit
        }
        val device = ConvertingCaptureDevice(recorder, CaptureDownmix.AVERAGE, warmupReads = 0)
        // Each frame starts by taking a stamp, so the test decides when the capture thread begins the next one.
        val stamps = LinkedBlockingQueue<Long>()
        val waitingForStamp = java.util.concurrent.atomic.AtomicBoolean(false)
        val fan = MicrophoneFanOut(
            deviceFactory = devices(device),
            nanoTime = {
                waitingForStamp.set(true)
                try { stamps.take() } finally { waitingForStamp.set(false) }
            },
            threadNamePrefix = "test-mic",
            rebuildScheduler = { _, _ -> AutoCloseable {} },
        )
        sources.add(fan)
        val events = CopyOnWriteArrayList<String>()
        val consumer = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) { events += "frame ${frame.samples.first()}..${frame.samples.last()}" }
            override fun onDropped(count: Int) { events += "dropped $count" }
            override fun onReset() { events += "reset" }
            override fun onResumed() { events += "resumed" }
        }
        val half = MicrophoneSource.SAMPLES_PER_FRAME / 2
        fun chunk(size: Int, value: Int) = ShortArray(size) { value.toShort() }
        val lease = fan.lease(MicPurpose.WAKE_WORD, consumer = consumer, queueFrames = 64)
        stamps.put(0L)
        chunks.put(chunk(MicrophoneSource.SAMPLES_PER_FRAME, 1))
        awaitTrue("the first frame arrives") { events.toList() == listOf("frame 1..1") }

        lease.pause()
        // Half a frame, then a whole one: the frame completes and half of the second read stays in the device.
        stamps.put(0L)
        chunks.put(chunk(half, 2))
        chunks.put(chunk(MicrophoneSource.SAMPLES_PER_FRAME, 3))
        awaitTrue("the capture thread waits to begin the next frame") { chunks.isEmpty() && waitingForStamp.get() }
        assertEquals(half, device.carriedSamples)
        lease.resume()
        // The next frame opens with the held half, heard before the resume, and ends with new audio.
        stamps.put(0L)
        chunks.put(chunk(half, 4))
        stamps.put(0L)
        chunks.put(chunk(MicrophoneSource.SAMPLES_PER_FRAME, 5))
        awaitTrue("delivery restarts after the resume") { events.lastOrNull() == "frame 5..5" }

        assertEquals(listOf("frame 1..1", "resumed", "frame 5..5"), events.toList())
        stamps.put(0L)
        lease.close()
    }

    // ---- (e) holder ordering ---------------------------------------------------------------------

    @Test
    fun holdersAreOrderedByPriorityThenAcquisitionOrder() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val wake = fan.lease(MicPurpose.WAKE_WORD, consumer = RecordingConsumer(), queueFrames = 8)
        val intercom = fan.lease(MicPurpose.INTERCOM, consumer = RecordingConsumer(), queueFrames = 8)
        // Equal priorities on purpose: the tie is broken by which lease was taken first.
        val calibration = fan.lease(MicPurpose.CALIBRATION, priority = 50, consumer = RecordingConsumer(), queueFrames = 8)
        val assist = fan.lease(MicPurpose.ASSIST, priority = 50, consumer = RecordingConsumer(), queueFrames = 8)

        assertEquals(
            "holders are highest priority first, ties in acquisition order",
            listOf(
                MicPurpose.INTERCOM to 70,
                MicPurpose.CALIBRATION to 50,
                MicPurpose.ASSIST to 50,
                MicPurpose.WAKE_WORD to 10,
            ),
            holders(fan).map { it.purpose to it.priority },
        )

        wake.close()
        intercom.close()
        calibration.close()
        assist.close()
    }

    // ---- (f) a failed open, and recovery ---------------------------------------------------------

    @Test
    fun failedOpenLatchesErrorWithHoldersAndRetriesOnlyAfterTheBackoff() {
        val device = FakeCaptureDevice()
        val clock = AtomicLong(1_000L)
        val fan = fanOut(device, clock)
        device.openResult = false

        val lease = fan.lease(MicPurpose.ASSIST, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("a failed open latches an error") { fan.state.value is MicState.Error }

        val failed = fan.state.value as? MicState.Error
        assertNotNull("the failure is reported as Error, was ${fan.state.value}", failed)
        assertEquals("the holder survives a failed open", listOf(MicPurpose.ASSIST), failed!!.holders.map { it.purpose })
        assertFalse("a holder of a device that will not open is not active", failed.holders.single().active)
        assertTrue("the reason names the failure, was '${failed.reason}'", failed.reason.contains("could not be opened"))

        device.openResult = true
        lease.pause()
        lease.resume()
        assertTrue(
            "a resume inside the backoff window does not retry the device, state was ${fan.state.value}",
            fan.state.value is MicState.Error,
        )

        clock.addAndGet(MIC_OPEN_BACKOFF_BASE_MS)
        lease.pause()
        lease.resume()
        // Wait on the device, not on the state: clearing the error publishes Open the instant the
        // retry is admitted, which is before the capture thread it started has opened anything.
        awaitTrue("a resume after the backoff window reopens the device") { device.openCount.get() == 2 }
        awaitTrue("and the holder is capturing again") { holders(fan).single().active }
        assertEquals("recovery opened the device exactly once more", 2, device.openCount.get())
        assertTrue("the source reports itself open, state was ${fan.state.value}", fan.state.value is MicState.Open)

        lease.close()
    }

    @Test
    fun aDeadRecorderMidCaptureLatchesErrorAndReleasesTheDevice() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val consumer = RecordingConsumer()
        val lease = fan.lease(MicPurpose.ASSIST, consumer = consumer, queueFrames = 32)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }
        device.offerFrames(1)
        awaitTrue("capture is running") { consumer.frames.get() == 1 }

        device.failNextReadWith = MIC_READ_DEAD_OBJECT
        device.offerFrames(1, from = 1) // unblock a read that is already parked, so the next one fails

        awaitTrue("a failed read latches an error") { fan.state.value is MicState.Error }
        awaitTrue("a failed capture releases the device") { device.closeCount.get() == 1 }
        val state = fan.state.value
        assertTrue("the holder survives a failed read, was $state", state is MicState.Error && state.holders.size == 1)

        lease.close()
    }

    // ---- (g) teardown ----------------------------------------------------------------------------

    @Test
    fun shutdownJoinsEveryThreadAndReportsCompletion() {
        val device = FakeCaptureDevice()
        // A release that takes real time is what makes "shutdown waited" distinguishable from luck.
        device.closeDelayMs = 150L
        val fan = fanOut(device)
        val consumer = RecordingConsumer()
        fan.lease(MicPurpose.ASSIST, consumer = consumer, queueFrames = 32)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }
        device.offerFrames(3)
        awaitTrue("frames are flowing before teardown") { consumer.frames.get() == 3 }

        assertTrue("teardown of healthy consumers completes", fan.shutdown(4_000L))
        assertEquals("shutdown waited for the capture thread to release the device", 1, device.closeCount.get())
        assertEquals("no holders survive shutdown", MicState.Closed, fan.state.value)
    }

    @Test
    fun shutdownReportsIncompleteTeardownWhenAConsumerIsWedged() {
        val device = FakeCaptureDevice()
        val fan = fanOut(device)
        val gate = gate()
        val wedged = GatedConsumer(gate)
        fan.lease(MicPurpose.ASSIST, consumer = wedged, queueFrames = 8)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }
        device.offerFrames(1)
        awaitTrue("the consumer is inside onFrame") { wedged.attempts.get() == 1 }

        assertFalse("a wedged consumer's delivery thread cannot be joined", fan.shutdown(200L))

        gate.countDown()
    }

    @Test
    fun shutdownWaitsForAnAdmittedCaptureAndRefusesItTheHardware() {
        val device = FakeCaptureDevice()
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = gate()
        // The factory parks the capture thread between being admitted and running its body, which is
        // the window shutdown used to be able to step through: a capture that had been recorded but
        // had not yet reached the hardware.
        val fan = MicrophoneFanOut(
            deviceFactory = { device },
            threadNamePrefix = "test-mic",
            threadFactory = { body, name ->
                if (name == "test-mic") {
                    Thread({
                        reached.countDown()
                        release.await(10L, TimeUnit.SECONDS)
                        body.run()
                    }, name)
                } else {
                    Thread(body, name)
                }
            },
        )
        sources.add(fan)

        fan.lease(MicPurpose.ASSIST, consumer = RecordingConsumer(), queueFrames = 8)
        assertTrue("the capture is admitted and parked short of the hardware", reached.await(5L, TimeUnit.SECONDS))
        assertEquals("nothing has been opened yet", 0, device.openCount.get())

        val teardown = AtomicReference<Boolean?>(null)
        val entered = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        Thread({
            entered.countDown()
            teardown.set(fan.shutdown(5_000L))
            done.countDown()
        }, "test-shutdown").start()
        assertTrue("the teardown thread is running", entered.await(5L, TimeUnit.SECONDS))

        assertFalse(
            "shutdown must not conclude while a capture it admitted is still on its way to the microphone",
            done.await(300L, TimeUnit.MILLISECONDS),
        )

        release.countDown()

        assertTrue("shutdown finishes once the admitted capture has gone", done.await(10L, TimeUnit.SECONDS))
        assertEquals("teardown is reported complete", true, teardown.get())
        assertEquals("a capture admitted before shutdown never opens the microphone", 0, device.openCount.get())
        // The refused generation still closes its own device, so that device is revoked for good and
        // cannot be opened by anything that reaches it later.
        assertEquals("and its device is closed rather than left able to open one", 1, device.closeCount.get())
        assertEquals("no holders survive shutdown", MicState.Closed, fan.state.value)
    }

    @Test
    fun eachCaptureGenerationGetsItsOwnDevice() {
        val built = CopyOnWriteArrayList<FakeCaptureDevice>()
        val fan = fanOutOf({ FakeCaptureDevice().also { built.add(it) } })

        val first = fan.lease(MicPurpose.ASSIST, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("the first generation opens its own device") { built.size == 1 && built[0].openCount.get() == 1 }
        first.close()
        awaitTrue("and closes it on the way out") { built[0].closeCount.get() == 1 }

        val second = fan.lease(MicPurpose.WAKE_WORD, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("the next generation builds a fresh one") { built.size == 2 && built[1].openCount.get() == 1 }
        assertEquals("a closed device is never reopened", 1, built[0].openCount.get())

        second.close()
        awaitTrue("which is closed in its turn") { built[1].closeCount.get() == 1 }
    }

    // ---- frame assembly --------------------------------------------------------------------------

    @Test
    fun shortDeviceReadsAreAccumulatedIntoWholeFrames() {
        val device = FakeCaptureDevice(maxChunkSamples = 60)
        val fan = fanOut(device)
        val consumer = RecordingConsumer()
        val lease = fan.lease(MicPurpose.ASSIST, consumer = consumer, queueFrames = 8)
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        val expected = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { it.toShort() }
        device.offerFrame(expected.copyOf())

        awaitTrue("three short reads assemble into one frame") { consumer.frames.get() == 1 }
        val received = consumer.lastFrame.get()
        assertNotNull("a frame was delivered", received)
        assertEquals("the frame is exactly one 10 ms period", MicrophoneSource.SAMPLES_PER_FRAME, received!!.size)
        assertArrayEquals("short reads are written at the right offsets, in order", expected, received)

        lease.close()
    }

    // ---- retry policy ----------------------------------------------------------------------------

    @Test
    fun openBackoffDoublesToACeiling() {
        assertEquals("no failures means no wait", 0L, micOpenBackoffMs(0))
        assertEquals("a negative count means no wait", 0L, micOpenBackoffMs(-1))
        assertEquals(250L, micOpenBackoffMs(1))
        assertEquals(500L, micOpenBackoffMs(2))
        assertEquals(1_000L, micOpenBackoffMs(3))
        assertEquals(2_000L, micOpenBackoffMs(4))
        assertEquals(4_000L, micOpenBackoffMs(5))
        assertEquals("the sixth doubling is capped", 5_000L, micOpenBackoffMs(6))
        assertEquals("the cap holds however long the fault lasts", 5_000L, micOpenBackoffMs(50))
    }

    @Test
    fun openRetryIsAdmittedOnlyOnceTheWindowElapses() {
        assertFalse("a retry before the window is refused", micOpenRetryAllowed(999L, 1_000L))
        assertTrue("a retry exactly on the window is admitted", micOpenRetryAllowed(1_000L, 1_000L))
        assertTrue("a retry after the window is admitted", micOpenRetryAllowed(1_001L, 1_000L))
    }

    // ---- harness ---------------------------------------------------------------------------------

    private fun fanOut(device: PcmCaptureDevice, clock: AtomicLong = AtomicLong(0L)): MicrophoneFanOut =
        fanOutOf({ device }, clock)

    // ---- what a conversation hears ---------------------------------------------------------------

    @Test
    fun onlyTheLeasesAConversationListensToGetTheCleanedSound() {
        val device = FakeCaptureDevice()
        val stage = NegatingStage()
        val fan = fanOutOf({ device }, stageFactory = { stage })
        val consumers = MicPurpose.entries.associateWith { RecordingConsumer() }
        val leases = consumers.map { (purpose, consumer) -> fan.lease(purpose, consumer = consumer, queueFrames = 8) }
        awaitTrue("the first lease opens the device") { device.openCount.get() == 1 }

        device.offerFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { (it + 1).toShort() })

        awaitTrue("every lease receives the frame") { consumers.values.all { it.frames.get() == 1 } }
        val hearsCleaned = consumers.filterValues { it.lastFrame.get()!![0] == (-1).toShort() }.keys
        assertEquals(setOf(MicPurpose.INTERCOM, MicPurpose.STREAM), hearsCleaned)
        leases.forEach { it.close() }
        awaitTrue("the stage ends with the capture that built it") { stage.closes.get() == 1 }
    }

    @Test
    fun aFailingStageIsDroppedAndTheConversationGoesOnAsCaptured() {
        val device = FakeCaptureDevice()
        val stage = NegatingStage(failOnFrame = 2)
        val fan = fanOutOf({ device }, stageFactory = { stage })
        val consumer = RecordingConsumer()
        val lease = fan.lease(MicPurpose.INTERCOM, consumer = consumer, queueFrames = 8)
        awaitTrue("the lease opens the device") { device.openCount.get() == 1 }

        device.offerFrames(3, from = 1)

        awaitTrue("no frame is lost to the failure") { consumer.frames.get() == 3 }
        assertArrayEquals(
            "frames after the failure arrive as captured",
            ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i -> (3 * 1_000 + i).toShort() },
            consumer.lastFrame.get(),
        )
        lease.close()
        assertEquals("the failed stage is closed once", 1, stage.closes.get())
    }

    @Test
    fun aConversationThatEndsWhileTheWakeWordListensLeavesNothingToTheNextOne() {
        val device = FakeCaptureDevice()
        val caller = EchoReference()
        val opened = CopyOnWriteArrayList<IdleCanceller>()
        val fan = fanOutOf(
            { device },
            stageFactory = { ConversationStage(caller, log = {}, open = { IdleCanceller().also(opened::add) }) },
        )
        val wakeWord = RecordingConsumer()
        fan.lease(MicPurpose.WAKE_WORD, consumer = wakeWord, queueFrames = 8)
        val firstCall = caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)
        val firstListener = fan.lease(MicPurpose.STREAM, consumer = RecordingConsumer(), queueFrames = 8)
        awaitTrue("the microphone listens") { device.waitingForAudio }
        device.offerFrames(1, from = 1)
        awaitTrue("the first call is heard") { wakeWord.frames.get() == 1 }
        assertEquals(1, opened.size)

        firstListener.close()
        device.offerFrames(1, from = 2)
        awaitTrue("the wake word listens on") { wakeWord.frames.get() == 2 }
        assertEquals("the canceller is freed though its track is still open", 1, opened[0].closes.get())

        firstCall.close()
        caller.open(MicrophoneSource.SAMPLE_RATE_HZ, 1)
        fan.lease(MicPurpose.STREAM, consumer = RecordingConsumer(), queueFrames = 8)
        device.offerFrames(1, from = 3)
        awaitTrue("the second call is heard") { wakeWord.frames.get() == 3 }
        assertEquals("the second call has a canceller of its own", 2, opened.size)
        assertEquals("freed once only", 1, opened[0].closes.get())
    }

    @Test
    fun aStageThatCannotStartLeavesTheConversationAsCaptured() {
        val device = FakeCaptureDevice()
        val fan = fanOutOf({ device }, stageFactory = { throw IllegalStateException("no stage") })
        val consumer = RecordingConsumer()
        val lease = fan.lease(MicPurpose.INTERCOM, consumer = consumer, queueFrames = 8)
        awaitTrue("the lease opens the device") { device.openCount.get() == 1 }

        device.offerFrames(1, from = 1)

        awaitTrue("the frame arrives") { consumer.frames.get() == 1 }
        lease.close()
        awaitTrue("the device is let go") { device.closeCount.get() == 1 }
    }

    private fun fanOutOf(
        deviceFactory: () -> PcmCaptureDevice,
        clock: AtomicLong = AtomicLong(0L),
        stageFactory: () -> CaptureStage? = { null },
    ): MicrophoneFanOut {
        val fan = MicrophoneFanOut(
            deviceFactory = deviceFactory,
            backoffClockMs = { clock.get() },
            nanoTime = { clock.get() * 1_000_000L },
            threadNamePrefix = "test-mic",
            // Rebuilds are proven in MicrophoneFanOutRecoveryTest; here a timer would only add timing.
            rebuildScheduler = { _, _ -> AutoCloseable {} },
            stageFactory = stageFactory,
        )
        sources.add(fan)
        return fan
    }

    private fun gate(): CountDownLatch = CountDownLatch(1).also { gates.add(it) }

    private fun holders(fan: MicrophoneFanOut): List<MicHolder> = when (val snapshot = fan.state.value) {
        is MicState.Open -> snapshot.holders
        is MicState.Error -> snapshot.holders
        MicState.Closed -> emptyList()
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && !condition()) Thread.sleep(1L)
        assertTrue("$what — not satisfied within ${timeoutMs}ms", condition())
    }

    private companion object {
        const val FRAMES = 50
        const val SLOW_QUEUE = 4
    }
}

private val STOP_READING = Any()

/**
 * A capture device the test feeds by hand. `read` blocks until the test offers audio, so the test
 * owns capture cadence exactly and nothing needs a sleep to be deterministic.
 */
private class FakeCaptureDevice(
    /** Cap on one read, so a test can force the core to assemble a frame from several short reads. */
    private val maxChunkSamples: Int = MicrophoneSource.SAMPLES_PER_FRAME,
) : PcmCaptureDevice {

    @Volatile var openResult = true
    /** The code the next read returns instead of audio; null reads normally. */
    @Volatile var failNextReadWith: Int? = null
    @Volatile var closeDelayMs = 0L

    /** Runs inside `close`, i.e. while the capture thread is between stopping and finishing. */
    @Volatile var onClose: (() -> Unit)? = null

    val openCount = AtomicInteger()
    val closeCount = AtomicInteger()

    /** Calls to [read], counted as each begins. */
    val reads = AtomicInteger()
    private val samplesRead = AtomicInteger()

    val framesRead: Int get() = samplesRead.get() / MicrophoneSource.SAMPLES_PER_FRAME
    val samples: Int get() = samplesRead.get()

    /** True while a read is blocked waiting for the test to offer audio. */
    @Volatile var waitingForAudio = false

    private val pending = LinkedBlockingQueue<Any>()
    private var current: ShortArray? = null
    private var consumed = 0

    fun offerFrame(samples: ShortArray) {
        pending.put(samples)
    }

    /** Offer [count] distinguishable frames; sample `i` of frame `n` is `n * 1000 + i`. */
    fun offerFrames(count: Int, from: Int = 0) {
        repeat(count) { n ->
            offerFrame(ShortArray(MicrophoneSource.SAMPLES_PER_FRAME) { i -> ((from + n) * 1_000 + i).toShort() })
        }
    }

    override fun open(): Boolean {
        openCount.incrementAndGet()
        pending.clear()
        current = null
        consumed = 0
        return openResult
    }

    override fun read(into: ShortArray, offsetSamples: Int, maxSamples: Int): Int {
        reads.incrementAndGet()
        failNextReadWith?.let { code ->
            failNextReadWith = null
            return code
        }
        var chunk = current
        if (chunk == null || consumed >= chunk.size) {
            val next = try {
                waitingForAudio = true
                pending.take()
            } catch (interrupted: InterruptedException) {
                return 0
            } finally {
                waitingForAudio = false
            }
            if (next === STOP_READING) return 0
            chunk = next as ShortArray
            current = chunk
            consumed = 0
        }
        val count = minOf(maxSamples, chunk.size - consumed, maxChunkSamples)
        System.arraycopy(chunk, consumed, into, offsetSamples, count)
        consumed += count
        samplesRead.addAndGet(count)
        return count
    }

    override fun stop() {
        pending.put(STOP_READING)
    }

    override fun close() {
        if (closeDelayMs > 0L) Thread.sleep(closeDelayMs)
        closeCount.incrementAndGet()
        onClose?.invoke()
    }
}

private open class RecordingConsumer : PcmConsumer {
    val frames = AtomicInteger()
    val dropped = AtomicInteger()
    val gaps = AtomicInteger()
    val lastFrame = AtomicReference<ShortArray?>()

    override fun onFrame(frame: PcmFrame) {
        lastFrame.set(frame.samples)
        frames.incrementAndGet()
    }

    override fun onDropped(count: Int) {
        dropped.addAndGet(count)
        gaps.incrementAndGet()
    }
}

/** Holds its delivery thread inside `onFrame` until the test opens the gate. */
private class GatedConsumer(private val gate: CountDownLatch) : RecordingConsumer() {
    val attempts = AtomicInteger()

    override fun onFrame(frame: PcmFrame) {
        attempts.incrementAndGet()
        gate.await(10L, TimeUnit.SECONDS)
        super.onFrame(frame)
    }
}

private class ThrowingConsumer : RecordingConsumer() {
    val attempts = AtomicInteger()

    override fun onFrame(frame: PcmFrame) {
        attempts.incrementAndGet()
        throw IllegalStateException("this consumer always fails")
    }
}

/** Changes nothing; counts how often it was freed. */
private class IdleCanceller : EchoCanceller {
    val closes = AtomicInteger()

    override fun process(samples: ShortArray, speaker: ShortArray?) = Unit

    override fun report() = ""

    override fun close() {
        closes.incrementAndGet()
    }
}

/** Hands a conversation the negated samples, so a cleaned frame is told apart from a raw one; optionally fails on frame n. */
private class NegatingStage(private val failOnFrame: Int = -1) : CaptureStage {
    val closes = AtomicInteger()
    private var calls = 0

    override fun process(samples: ShortArray, timestampNs: Long): ShortArray? {
        if (++calls == failOnFrame) throw IllegalStateException("stage failed")
        return ShortArray(samples.size) { (-samples[it]).toShort() }
    }

    override fun close() {
        closes.incrementAndGet()
    }
}
