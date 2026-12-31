package io.panelassistant.android.audio

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import sun.misc.Unsafe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MicrophoneMuteWatchTest {
    @Test fun `a mute just before registration is included in the first reading`() {
        var muted = false
        val context = object : ContextWrapper(null) {
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
                muted = true
                return null
            }
        }
        val published = mutableListOf<Pair<Boolean, Boolean>>()
        val watch = MicrophoneMuteWatch(context, { true }, { value, initial -> published += value to initial }, ownerMuted = { muted })
        // Exercise Android 9 with an eager dispatcher so a read launched too early completes before registration.
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run { isAccessible = true; get(null) as Unsafe }
        val sdk = Build.VERSION::class.java.getDeclaredField("SDK_INT")
        val base = unsafe.staticFieldBase(sdk)
        val offset = unsafe.staticFieldOffset(sdk)
        val original = Build.VERSION.SDK_INT
        try {
            unsafe.putInt(base, offset, Build.VERSION_CODES.P)
            watch.start(CoroutineScope(Dispatchers.Unconfined))
            assertEquals(listOf(true to true), published)
        } finally {
            unsafe.putInt(base, offset, original)
            watch.close()
        }
    }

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
