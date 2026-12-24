package io.panelassistant.android.assist

import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.testsupport.PowerCut
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WakeClipsTest {
    @get:Rule val temporary = TemporaryFolder()

    private var now = 1_700_000_000_000L
    private var until = now + 3_600_000L
    private var pressure = false
    /** The capture clock, on the same scale as the frames' timestamps. */
    private var nanoNow = 0L
    private var ids = 0
    private lateinit var dir: File
    /** The account configured on the panel; an admitted write of [until] is its consent. */
    private var configured: String? = OWNER
    private var ended = 0

    /** [consent]: the end time was just written by an admitted writer, as the settings listener reports it. */
    private fun clips(max: Int = WakeClips.MAX_CLIPS, sync: (java.io.FileOutputStream) -> Unit = {}, consent: Boolean = true): WakeClips {
        if (!::dir.isInitialized) dir = temporary.newFolder("wake-clips")
        return WakeClips(
            dir, until = { until }, versionCode = 2930, storagePressure = { pressure }, clock = { now },
            maxClips = max, sync = sync, newId = { "%032x".format(++ids) },
            configuredOwner = { configured }, endConsent = { ended++; until = 0L }, nanoTime = { nanoNow },
        ).also { if (consent) it.consentChanged() }
    }

    /** An admitted write of a new end time by the account configured now. */
    private fun optIn(c: WakeClips) {
        until = now + 3_600_000L
        c.consentChanged()
    }

    private fun takeOrNull(c: WakeClips): WakeClipTake? {
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(tap, 0, 10)
        return tap.take(activation)
    }

    private val frame = MicrophoneSource.SAMPLES_PER_FRAME
    private val frameNs = 10_000_000L

    /** Frame n carries sample values n*160 .. n*160+159 (mod 2^16), so order and the end are visible. */
    private fun push(tap: PcmConsumer, from: Int, count: Int, offsetNs: Long = 0L) {
        for (n in from until from + count) {
            tap.onFrame(PcmFrame(ShortArray(frame) { (n * frame + it).toShort() }, timestampNs = offsetNs + n * frameNs))
        }
    }

    private val activation = WakeWordActivation("okay_nabu", "Okay Nabu", probability = 0.97f, cutoff = 0.9f)

    private fun take(c: WakeClips, frames: Int = 10): WakeClipTake {
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(tap, 0, frames)
        return requireNotNull(tap.take(activation))
    }

    private fun queue(c: WakeClips, count: Int, followed: Boolean = true) = repeat(count) {
        now += 1_000
        c.finished(take(c), followed)
    }

    @Test fun `the ring holds exactly the last three seconds ending at the hit, fewer when the stream is younger`() {
        val c = clips().apply { grant(true, OWNER) }
        val heard = ArrayList<PcmFrame>()
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) { heard += frame } })
        push(tap, 0, 120)
        val young = requireNotNull(tap.take(activation))
        assertEquals(120 * frame, young.samples.size)
        assertEquals(0.toShort(), young.samples.first())
        push(tap, 120, 300)
        val full = requireNotNull(tap.take(activation))
        assertEquals(WakeClips.RING_SAMPLES, full.samples.size)
        assertEquals((420 * frame - 1).toShort(), full.samples.last())
        assertEquals(((420 - 300) * frame).toShort(), full.samples.first())
        assertEquals("the listener still hears every frame", 420, heard.size)
    }

    @Test fun `a gap in capture time starts the clip afresh`() {
        val c = clips().apply { grant(true, OWNER) }
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(tap, 0, 100)
        push(tap, 100, 20, offsetNs = 5_000_000_000L)
        val clip = requireNotNull(tap.take(activation))
        assertEquals(20 * frame, clip.samples.size)
        assertEquals((100 * frame).toShort(), clip.samples.first())
    }

    @Test fun `read-time jitter of the real capture loop is not a gap`() {
        val c = clips().apply { grant(true, OWNER) }
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        // The capture loop stamps each frame when its read starts, so stamps wander by tens of milliseconds.
        for (n in 0 until 400) {
            val jitter = if (n % 2 == 0) 0L else 40_000_000L
            tap.onFrame(PcmFrame(ShortArray(frame) { (n * frame + it).toShort() }, timestampNs = n * frameNs + jitter))
        }
        assertEquals(WakeClips.RING_SAMPLES, requireNotNull(tap.take(activation)).samples.size)
    }

    @Test fun `nothing is kept while the window is closed or ungranted`() {
        val c = clips()
        val ungranted = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(ungranted, 0, 50)
        c.grant(true, OWNER)
        assertNull("frames heard before the grant were never kept", ungranted.take(activation))

        until = now - 1
        val expired = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(expired, 0, 50)
        assertNull(expired.take(activation))
        until = now + 60_000
        assertNull("the closed window kept no ring", expired.take(activation))
    }

    @Test fun `a finished clip is saved as a 16 kHz mono WAV and its metadata, atomically`() {
        val c = clips().apply { grant(true, OWNER) }
        c.finished(take(c, frames = 30), commandFollowed = false)
        val names = dir.list()!!.sorted()
        assertEquals(listOf("%032x.json".format(1), "%032x.wav".format(1)), names)
        val wav = File(dir, "%032x.wav".format(1)).readBytes()
        assertEquals(44 + 2 * 30 * frame, wav.size)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(1.toShort(), header.getShort(20))
        assertEquals(1.toShort(), header.getShort(22))
        assertEquals(16_000, header.getInt(24))
        assertEquals(16.toShort(), header.getShort(34))
        assertEquals(2 * 30 * frame, header.getInt(40))
        assertEquals(1, c.size())
    }

    @Test fun `a full queue saves nothing more and never overwrites`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 25)
        val before = dir.listFiles()!!.associate { it.name to it.readBytes().toList() }
        assertEquals(50, before.size)
        assertEquals("queue_full", c.status().get("paused"))
        assertFalse(c.collecting())
        c.finished(WakeClipTake(ShortArray(10), activation, now, OWNER), true)
        assertEquals(25, c.size())
        assertEquals(before, dir.listFiles()!!.associate { it.name to it.readBytes().toList() })
    }

    @Test fun `storage pressure saves nothing`() {
        val c = clips().apply { grant(true, OWNER) }
        val clip = take(c)
        pressure = true
        c.finished(clip, true)
        assertEquals(0, c.size())
        assertTrue(dir.list()!!.isEmpty())
        assertEquals("storage_pressure", c.status().get("paused"))
    }

    @Test fun `the oldest clip is sent alone with the fields section 29 names`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 2)
        val frame = JSONObject(requireNotNull(c.next(7, 0, "token", "panel_assistant/report_wake_clip")))
        assertEquals("panel_assistant/report_wake_clip", frame.getString("type"))
        assertEquals(7, frame.getInt("id"))
        assertEquals("token", frame.getString("session"))
        assertEquals("%032x".format(1), frame.getString("clip"))
        assertTrue(frame.getString("recorded_at").matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z")))
        assertEquals("okay_nabu", frame.getString("wake_word"))
        assertEquals("Okay Nabu", frame.getString("phrase"))
        assertEquals(0.97, frame.getDouble("score"), 0.001)
        assertEquals(0.9, frame.getDouble("cutoff"), 0.001)
        assertTrue(frame.getBoolean("command_followed"))
        assertEquals(2930, frame.getInt("version_code"))
        assertFalse(frame.has("recorded_at_ms"))
        assertFalse("the owner key stays on the panel", frame.has("owner"))
        assertFalse("the audio never rides a session frame", frame.has("wav"))
        assertFalse(frame.has("upload"))
        val wav = File(dir, "%032x.wav".format(1)).readBytes()
        assertEquals(WakeClips.sha256(wav), frame.getString("sha256"))
        assertEquals(wav.size, frame.getInt("bytes"))
        assertNull("one outstanding request", c.next(8, 0, "token", "t"))
    }

    private fun slot(c: WakeClips, id: Long, clip: String, path: String = PATH) =
        c.result(id, 0, true, JSONObject().put("clip", clip).put("upload", path), null)

    @Test fun `an upload slot moves the WAV by PUT, then a report naming the path is stored and deletes the clip`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 2)
        val clip = "%032x".format(1)
        val first = JSONObject(c.next(1, 0, "s", "t")!!)
        assertTrue(slot(c, 1, clip))
        assertNull("nothing is sent while the PUT is due", c.next(2, 0, "s", "t"))
        val put = requireNotNull(c.takeUpload())
        assertNull("the PUT is taken once", c.takeUpload())
        assertEquals("u4lbZp1y6wVKw3ZQx7_3iA", put.token)
        assertArrayEquals(File(dir, "$clip.wav").readBytes(), put.bytes)
        assertNull("nothing is sent while the PUT runs", c.next(2, 0, "s", "t"))
        assertNull("no busy deadline while the PUT runs", c.deadline())
        c.uploaded(put, ok = true, now = 0)
        val confirm = JSONObject(c.next(3, 0, "s", "t")!!)
        assertEquals(clip, confirm.getString("clip"))
        assertEquals(PATH, confirm.getString("upload"))
        assertEquals(first.getString("sha256"), confirm.getString("sha256"))
        assertEquals(first.getInt("bytes"), confirm.getInt("bytes"))
        assertFalse(confirm.has("wav"))
        assertEquals(2, c.size())
        c.result(3, 0, true, JSONObject().put("clip", clip).put("stored", true), null)
        assertEquals(1, c.size())
        assertFalse(File(dir, "$clip.wav").exists())
        assertFalse("the next clip starts at step 1", JSONObject(c.next(4, 0, "s", "t")!!).has("upload"))
    }

    @Test fun `a failed PUT keeps the clip and starts again at step 1 after a backoff`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        val clip = "%032x".format(1)
        c.next(1, 0, "s", "t")
        slot(c, 1, clip)
        c.uploaded(requireNotNull(c.takeUpload()), ok = false, now = 0)
        assertEquals(1, c.size())
        assertNull(c.next(2, 500, "s", "t"))
        val retry = JSONObject(c.next(3, 1_000, "s", "t")!!)
        assertFalse(retry.has("upload"))
    }

    @Test fun `a store failure after the PUT keeps the clip and starts again at step 1`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        val clip = "%032x".format(1)
        c.next(1, 0, "s", "t")
        slot(c, 1, clip)
        c.uploaded(requireNotNull(c.takeUpload()), ok = true, now = 0)
        assertTrue(JSONObject(c.next(2, 0, "s", "t")!!).has("upload"))
        c.result(2, 0, false, null, "wake_clip_store_failed")
        assertEquals(1, c.size())
        assertFalse(JSONObject(c.next(3, 1_000, "s", "t")!!).has("upload"))
    }

    @Test fun `an upload path outside the blob view is never PUT`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        val clip = "%032x".format(1)
        for ((n, path) in listOf("https://elsewhere.example/api/panel_assistant/blob/u4lbZp1y6wVKw3ZQx7_3iA", "/api/other/u4lbZp1y6wVKw3ZQx7_3iA", "/api/panel_assistant/blob/short").withIndex()) {
            val id = n.toLong() * 2 + 1
            assertNotNull(c.next(id, n * 120_000L, "s", "t"))
            c.result(id, n * 120_000L, true, JSONObject().put("clip", clip).put("upload", path), null)
            assertNull(path, c.takeUpload())
        }
        assertEquals(1, c.size())
    }

    @Test fun `a session that ends while the PUT runs abandons it, and its late end changes nothing`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        val clip = "%032x".format(1)
        c.next(1, 0, "s", "t")
        slot(c, 1, clip)
        val put = requireNotNull(c.takeUpload())
        c.disconnect()
        c.grant(true, OWNER)
        c.uploaded(put, ok = true, now = 0)
        assertFalse("the new session starts at step 1", JSONObject(c.next(2, 0, "s", "t")!!).has("upload"))
    }

    @Test fun `a save whose sync fails stores nothing and leaves nothing, and the next save works`() {
        var failing = true
        val c = clips(sync = { if (failing) throw java.io.IOException("sync failed") }).apply { grant(true, OWNER) }
        queue(c, 26)
        assertEquals(0, c.size())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        failing = false
        queue(c, 1)
        assertEquals(1, c.size())
        assertEquals(2, dir.list()!!.size)
    }

    @Test fun `a metadata write that fails after the WAV is in place leaves neither half`() {
        var syncs = 0
        val c = clips(sync = { if (++syncs == 2) throw java.io.IOException("sync failed") }).apply { grant(true, OWNER) }
        queue(c, 1)
        assertEquals(0, c.size())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        queue(c, 1)
        assertEquals(1, c.size())
    }

    @Test fun `a hello from another owner deletes the queue and grant recorded under the first`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 3)
        val pending = take(c)
        c.disconnect()
        c.grant(true, OTHER)
        assertEquals(0, c.size())
        assertEquals("none of the first owner's clips remain", emptyList<String>(), dir.list()!!.toList())
        c.finished(pending, true)
        assertEquals("a wake heard under the first owner is not kept for the second", 0, c.size())
        configured = OTHER
        optIn(c)
        queue(c, 1)
        val restarted = clips(consent = false)
        assertEquals("the queue is the second owner's", 1, restarted.size())
        restarted.grant(true, OTHER)
        assertEquals(1, restarted.size())
    }

    @Test fun `a live ring heard under one owner gives another owner none of that sound`() {
        val c = clips().apply { grant(true, OWNER) }
        val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
        push(tap, 0, 200)
        configured = OTHER
        c.grant(true, OTHER)
        optIn(c)
        assertNull("nothing heard since the change of owner", tap.take(activation))
        push(tap, 200, 50)
        val clip = requireNotNull(tap.take(activation))
        assertEquals("only the frames heard under the new owner", 50 * frame, clip.samples.size)
        assertEquals((200 * frame).toShort(), clip.samples.first())
        assertEquals(OTHER, clip.owner)
        c.finished(clip, true)
        assertEquals(1, c.size())
    }

    @Test fun `sound heard while Off or past the end time is never in a clip once the window reopens`() {
        for (closeBy in listOf("off", "end time")) {
            val c = clips().apply { grant(true, OWNER) }
            val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
            push(tap, 0, 10)
            if (closeBy == "off") {
                until = 0L
                c.consentChanged()
            } else {
                now = until + 1L
            }
            push(tap, 10, 10)
            assertNull(closeBy, tap.take(activation))
            optIn(c)
            push(tap, 20, 5)
            val clip = requireNotNull(tap.take(activation)) { closeBy }
            assertEquals(closeBy, 5 * frame, clip.samples.size)
            assertEquals(closeBy, (20 * frame).toShort(), clip.samples.first())
        }
    }

    @Test fun `sound captured while the window was closed but delivered after it reopens is never in a clip`() {
        for (closeBy in listOf("off", "end time")) {
            nanoNow = 0L
            val c = clips().apply { grant(true, OWNER) }
            val tap = c.tap(object : PcmConsumer { override fun onFrame(frame: PcmFrame) {} })
            if (closeBy == "off") {
                until = 0L
                c.consentChanged()
            } else {
                now = until + 1L
            }
            // Frames 0–9 are captured while closed and wait in the microphone's delivery queue; the window reopens as
            // frame 10's capture begins, and the queue then delivers one unbroken stream.
            nanoNow = 10 * frameNs
            optIn(c)
            push(tap, 0, 15)
            val clip = requireNotNull(tap.take(activation)) { closeBy }
            assertEquals(closeBy, 5 * frame, clip.samples.size)
            assertEquals(closeBy, (10 * frame).toShort(), clip.samples.first())
        }
    }

    @Test fun `an end time set under one account records nothing for another, before its hello, after a restart or after it`() {
        val c = clips().apply { grant(true, OWNER) }
        assertNotNull(takeOrNull(c))
        configured = OTHER
        assertNull("the panel now signs in as another account, before its hello", takeOrNull(c))
        assertEquals(0L, c.status().getLong("until"))
        assertFalse(c.status().getBoolean("collecting"))
        val restarted = clips(consent = false)
        assertNull("after a restart", takeOrNull(restarted))
        restarted.grant(true, OTHER)
        assertEquals("the new account's hello ends the earlier opt-in", 1, ended)
        assertEquals(0L, until)
        until = now + 3_600_000L
        assertNull("an end time no admitted write set for this account", takeOrNull(restarted))
        restarted.consentChanged()
        val clip = takeOrNull(restarted)
        assertNotNull("the new account's own opt-in records", clip)
        assertEquals(OTHER, clip!!.owner)
        clips(consent = false).grant(true, OTHER)
        assertEquals("a later hello from the same account ends nothing", 1, ended)
    }

    @Test fun `an account that opts in before its own hello records nothing under the earlier account's grant`() {
        val c = clips().apply { grant(true, OWNER) }
        configured = OTHER
        until = now + 7_200_000L
        c.consentChanged()
        for ((label, clips) in listOf("before its hello" to c, "after a restart" to clips(consent = false))) {
            assertNull(label, takeOrNull(clips))
            assertFalse(label, clips.collecting())
            val status = clips.status()
            assertEquals(label, until, status.getLong("until"))
            assertEquals(label, WakeClips.PAUSED_NOT_GRANTED, status.getString("paused"))
        }
        assertEquals(0, c.size())
        c.grant(true, OTHER)
        assertEquals("its own hello keeps its opt-in", 0, ended)
        val clip = takeOrNull(c)
        assertNotNull("and from its hello it records", clip)
        assertEquals(OTHER, clip!!.owner)
    }

    @Test fun `a hello from the same owner keeps the queue, across a restart and a withheld grant`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 2)
        c.grant(false, OWNER)
        val restarted = clips(consent = false)
        restarted.grant(true, OWNER)
        assertEquals(2, restarted.size())
        assertEquals("the same account's opt-in stands", 0, ended)
        assertNotNull("and it still records", takeOrNull(restarted))
        assertEquals("%032x".format(1), JSONObject(restarted.next(1, 0, "s", "t")!!).getString("clip"))
    }

    @Test fun `a stored answer naming the clip deletes it, duplicate or not`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 2)
        assertNotNull(c.next(1, 0, "s", "t"))
        assertTrue(c.result(1, 0, true, JSONObject().put("clip", "%032x".format(1)).put("stored", true), null))
        assertFalse(File(dir, "%032x.wav".format(1)).exists())
        assertEquals(now, c.status().get("last_handover"))
        val second = JSONObject(c.next(2, 0, "s", "t")!!)
        assertEquals("%032x".format(2), second.getString("clip"))
        c.result(2, 0, true, JSONObject().put("clip", "%032x".format(2)).put("stored", true).put("duplicate", true), null)
        assertEquals(0, c.size())
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun `a success naming another clip keeps it`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.next(1, 0, "s", "t")
        c.result(1, 0, true, JSONObject().put("clip", "%032x".format(9)).put("stored", true), null)
        assertEquals(1, c.size())
        c.next(2, 60_000, "s", "t")
        c.result(2, 60_000, true, JSONObject().put("clip", "%032x".format(1)), null)
        assertEquals("not stored is not an acknowledgement", 1, c.size())
    }

    @Test fun `an invalid clip is dropped`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.next(1, 0, "s", "t")
        c.result(1, 0, false, null, "wake_clip_invalid")
        assertEquals(0, c.size())
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun `a refused grant keeps the clip and waits for a hello that grants again`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.next(1, 0, "s", "t")
        c.result(1, 0, false, null, "wake_clips_not_granted")
        assertEquals(1, c.size())
        assertNull(c.next(2, 120_000, "s", "t"))
        assertEquals("not_granted", c.status().get("paused"))
        c.grant(true, OWNER)
        assertEquals("%032x".format(1), JSONObject(c.next(3, 120_000, "s", "t")!!).getString("clip"))
    }

    @Test fun `a failed store is kept and retried after a backoff, never in a loop`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.next(1, 0, "s", "t")
        c.result(1, 0, false, null, "wake_clip_store_failed")
        assertEquals(1, c.size())
        assertNull(c.next(2, 500, "s", "t"))
        assertEquals(1_000L, c.deadline())
        val retry = JSONObject(c.next(3, 1_000, "s", "t")!!)
        assertEquals("%032x".format(1), retry.getString("clip"))
        c.result(3, 1_000, false, null, "wake_clip_store_failed")
        assertNull("the backoff grows", c.next(4, 2_500, "s", "t"))
        assertNotNull(c.next(5, 3_000, "s", "t"))
    }

    @Test fun `an unanswered request is kept and retried after the timeout and a backoff`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.next(1, 0, "s", "t")
        assertEquals(WakeClips.ACK_TIMEOUT_MS, c.deadline())
        c.expire(WakeClips.ACK_TIMEOUT_MS - 1)
        assertNull(c.next(2, WakeClips.ACK_TIMEOUT_MS - 1, "s", "t"))
        c.expire(WakeClips.ACK_TIMEOUT_MS)
        assertEquals(1, c.size())
        assertNull(c.next(3, WakeClips.ACK_TIMEOUT_MS, "s", "t"))
        assertNotNull(c.next(4, WakeClips.ACK_TIMEOUT_MS + 1_000, "s", "t"))
        assertFalse("a late answer to the expired request is not ours", c.result(1, 0, true, null, null))
    }

    @Test fun `without a grant nothing is sent`() {
        val c = clips().apply { grant(true, OWNER) }
        queue(c, 1)
        c.grant(false, OWNER)
        assertNull(c.next(1, 0, "s", "t"))
        assertEquals("not_granted", c.status().get("paused"))
    }

    @Test fun `while Panel Assistant is away clips keep queuing and go over once it is back`() {
        val c = clips().apply { grant(true, OWNER) }
        c.disconnect()
        queue(c, 2)
        assertEquals("captured while away", 2, c.size())
        assertNull("nothing is sent without a session", c.next(1, 0, "s", "t"))
        assertEquals(true, c.status().get("collecting"))
        c.grant(true, OWNER)
        assertNotNull(c.next(2, 0, "s", "t"))
    }

    @Test fun `the grant outlives a restart until a hello withholds it`() {
        clips().grant(true, OWNER)
        val restarted = clips()
        assertEquals(true, restarted.status().get("available"))
        queue(restarted, 1)
        assertEquals("a restart while Home Assistant is down still captures", 1, restarted.size())
        restarted.grant(false, OWNER)
        assertEquals(false, clips().status().get("available"))
    }

    @Test fun `a restart reloads the queue in recorded order and clears partial writes`() {
        val first = clips().apply { grant(true, OWNER) }
        queue(first, 3)
        File(dir, "%032x.wav.tmp".format(9)).writeText("partial")
        File(dir, "%032x.wav".format(8)).writeBytes(ByteArray(10))
        File(dir, "%032x.json".format(7)).writeText(JSONObject().put("clip", "%032x".format(7)).toString())
        val reloaded = clips().apply { grant(true, OWNER) }
        assertEquals(3, reloaded.size())
        assertEquals(6, dir.list()!!.size)
        val order = (1..3).map { id ->
            JSONObject(reloaded.next(id.toLong(), 0, "s", "t")!!).getString("clip").also { clip ->
                reloaded.result(id.toLong(), 0, true, JSONObject().put("clip", clip).put("stored", true), null)
            }
        }
        assertEquals((1..3).map { "%032x".format(it) }, order)
    }

    @Test fun `the end time is cut to seven days and anything not positive is off`() {
        val clock = 1_000_000L
        assertEquals("0", ok(io.panelassistant.android.config.SettingsRegistry.validateWakeClipsUntil("-5", clock)))
        assertEquals("0", ok(io.panelassistant.android.config.SettingsRegistry.validateWakeClipsUntil("0", clock)))
        assertEquals("2000000", ok(io.panelassistant.android.config.SettingsRegistry.validateWakeClipsUntil("2000000", clock)))
        assertEquals((clock + WakeClips.MAX_WINDOW_MS).toString(),
            ok(io.panelassistant.android.config.SettingsRegistry.validateWakeClipsUntil(Long.MAX_VALUE.toString(), clock)))
    }

    private fun ok(v: io.panelassistant.android.config.Validation) = (v as io.panelassistant.android.config.Validation.Ok).normalized

    private companion object {
        const val OWNER = "owner-a"
        const val OTHER = "owner-b"
        const val PATH = "/api/panel_assistant/blob/u4lbZp1y6wVKw3ZQx7_3iA"
    }

    /** The markers beside the queue as the next start reads them, for the account configured then. */
    private fun restarted(root: File, account: String) =
        WakeClips(File(root, "wake-clips"), until = { until }, versionCode = 2930, clock = { now }, configuredOwner = { account })

    @Test fun `a power cut or a full disk while the opt-in changes account leaves one account's opt-in`() {
        val change = PowerCut(prepare = { restarted(it, OWNER).consentChanged() }) { root, files ->
            WakeClips(File(root, "wake-clips"), until = { until }, versionCode = 2930, files = files, configuredOwner = { OTHER })
                .consentChanged()
        }
        fun optedIn(root: File) = listOf(OWNER, OTHER).filter { restarted(root, it).status().getLong("until") > 0L }
        change.afterEveryStep { start ->
            assertEquals(1, optedIn(start.root).size)
            if (start.returned != null) assertEquals(listOf(OTHER), optedIn(start.root))
        }
        change.whenEveryStepIsRefused { assertEquals(1, optedIn(it.root).size) }
    }

    @Test fun `a grant Home Assistant withdrew does not come back after a power cut`() {
        PowerCut(prepare = { restarted(it, OWNER).grant(true, OWNER) }) { root, files ->
            WakeClips(File(root, "wake-clips"), until = { until }, versionCode = 2930, files = files).grant(false, OWNER)
        }.afterEveryStep { if (it.returned != null) assertFalse(restarted(it.root, OWNER).isGranted) }
    }

    @Test fun `a hello that repeats the grant writes nothing`() {
        val steps = PowerCut(prepare = { restarted(it, OWNER).grant(true, OWNER) }) { root, files ->
            WakeClips(File(root, "wake-clips"), until = { until }, versionCode = 2930, files = files).grant(true, OWNER)
        }.steps()
        assertEquals(emptyList<String>(), steps)
    }
}
