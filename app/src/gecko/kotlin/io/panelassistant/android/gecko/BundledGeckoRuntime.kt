package io.panelassistant.android.gecko

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import java.io.File

/**
 * The single GeckoView runtime of the bundled-renderer build. GeckoView allows one runtime per process,
 * so every Gecko surface (dashboard, sign-in) shares this instance.
 */
internal object BundledGeckoRuntime {
    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile private var debugging = false

    /** GeckoView's DevTools socket, on the same terms as the system WebView's. */
    fun setDebugging(enabled: Boolean) {
        debugging = enabled
        runtime?.settings?.remoteDebuggingEnabled = enabled
    }

    /**
     * Preferences a touchless wall panel needs: camera and intercom streams start, with sound, without a
     * tap, a Home Assistant reached over plain HTTP on the owner's network can still ask for the
     * microphone, and a dashboard can reach camera relays on the owner's network from whichever route
     * it was opened on, as a system WebView dashboard can. Read from a path the app sets, which GeckoView
     * honours in any build.
     */
    private const val PREFS = """prefs:
  media.autoplay.default: 0
  media.autoplay.block-webaudio: false
  media.devices.insecure.enabled: true
  media.getusermedia.insecure.enabled: true
  network.lna.blocking: false
"""

    fun get(context: Context): GeckoRuntime = runtime ?: synchronized(this) {
        runtime ?: run {
            val config = File(context.applicationContext.filesDir, "geckoview-config.yaml")
            if (!config.exists() || config.readText() != PREFS) config.writeText(PREFS)
            GeckoUdpReceiveBuffers.start()
            GeckoRuntime.create(
                context.applicationContext,
                GeckoRuntimeSettings.Builder().configFilePath(config.absolutePath).consoleOutput(true)
                    .remoteDebuggingEnabled(debugging).build(),
            )
        }.also { runtime = it }
    }
}
