package io.panelassistant.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import io.panelassistant.android.audio.MicrophoneMuteWatch
import org.junit.Assert.assertEquals
import org.junit.Test

class ServicePackageReceiverTest {
    private val context = RecordingContext()
    private var observations = 0

    init {
        ServiceReceivers(
            context = context,
            teardownBoundary = ServiceTeardownBoundary(),
            microphoneMute = MicrophoneMuteWatch(context, offered = { false }, onChange = { _, _ -> }),
            vendorServiceStarter = { null },
            screen = { error("unexpected screen reconciliation") },
            core = { error("unexpected state publication") },
            webViewRebindRestart = { error("unexpected WebView restart") },
            onPackageChanged = { observations++ },
        ).startWebViewRebindWatch()
    }

    @Test fun observesAReplacementOnlyAfterTheReplacedBroadcast() {
        deliver(Intent.ACTION_PACKAGE_REMOVED, replacing = true)
        deliver(Intent.ACTION_PACKAGE_ADDED, replacing = true)
        assertEquals("the replacement is still in progress", 0, observations)

        deliver(Intent.ACTION_PACKAGE_REPLACED, replacing = true)
        assertEquals(1, observations)
    }

    @Test fun observesAStandaloneInstallAndRemoval() {
        deliver(Intent.ACTION_PACKAGE_ADDED)
        assertEquals(1, observations)

        deliver(Intent.ACTION_PACKAGE_REMOVED, replacing = false)
        assertEquals(2, observations)
    }

    private fun deliver(action: String, replacing: Boolean? = null) {
        // The mockable android.jar does not store Intent fields.
        val intent = object : Intent() {
            override fun getAction(): String = action

            override fun getBooleanExtra(name: String, defaultValue: Boolean): Boolean =
                if (name == Intent.EXTRA_REPLACING) replacing ?: defaultValue else defaultValue
        }
        context.receiver.onReceive(context, intent)
    }

    private class RecordingContext : ContextWrapper(null) {
        lateinit var receiver: BroadcastReceiver

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            this.receiver = checkNotNull(receiver)
            return null
        }

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
            registerReceiver(receiver, filter)
    }
}
