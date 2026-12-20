package io.panelassistant.android.audio

import android.content.ContextWrapper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MicrophoneMuteWatchTest {
    @Test fun `refresh reports a change of the owner's mute once and nothing while it is unchanged`() = runTest {
        var owner = false
        val published = mutableListOf<Pair<Boolean, Boolean>>()
        val watch = MicrophoneMuteWatch(
            ContextWrapper(null),
            offered = { true },
            onChange = { muted, initial -> published += muted to initial },
            ownerMuted = { owner },
        )
        owner = true
        watch.refresh()
        runCurrent()
        assertEquals("the first reading belongs to start", emptyList<Pair<Boolean, Boolean>>(), published)

        watch.start(this)
        runCurrent()
        assertEquals(listOf(true to true), published)
        watch.refresh()
        runCurrent()
        assertEquals("unchanged, so nothing is reported", listOf(true to true), published)

        owner = false
        watch.refresh()
        watch.refresh()
        runCurrent()
        assertEquals(listOf(true to true, false to false), published)

        owner = true
        watch.refresh()
        runCurrent()
        assertEquals(listOf(true to true, false to false, true to false), published)
        assertTrue(watch.mute.muted)

        watch.close()
        owner = false
        watch.refresh()
        runCurrent()
        assertEquals("nothing after close", 3, published.size)
    }
}
