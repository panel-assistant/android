package io.panelassistant.android.gecko

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings

/**
 * The single GeckoView runtime of the bundled-renderer build. GeckoView allows one runtime per process,
 * so every Gecko surface (dashboard, sign-in) shares this instance.
 */
internal object BundledGeckoRuntime {
    @Volatile private var runtime: GeckoRuntime? = null

    fun get(context: Context): GeckoRuntime = runtime ?: synchronized(this) {
        runtime ?: GeckoRuntime.create(
            context.applicationContext,
            GeckoRuntimeSettings.Builder().build(),
        ).also { runtime = it }
    }
}
