package io.panelassistant.android.control

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import io.panelassistant.android.util.CompanionInstaller

/**
 * URL navigate — push a URL for the panel to display. ha-paneld cannot reach into the HA Companion
 * WebView directly, so it fires an `ACTION_VIEW` intent, by default targeting the Companion package
 * so the dashboard host handles it; falls back to the system default if that fails.
 *
 * ⚠️ Least-certain capability: depends on the Companion build honouring an external VIEW intent for
 * in-app navigation. Needs on-device validation; the deep-link contract may differ by build. The
 * uniform `text.<panel>_navigate` entity is stable regardless of how this resolves.
 */
class NavigateController internal constructor(
    /** Starts one ACTION_VIEW for [url], targeted at the package when one is given; throws when Android refuses it. */
    private val startView: (url: String, pkg: String?) -> Unit,
) {
    constructor(context: Context) : this({ url, pkg ->
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg != null) setPackage(pkg)
            },
        )
    })

    /** Hands [url] to the Companion, else to the system default. False when nothing was started: a Companion
     *  data operation suppressed it, or Android refused both starts. */
    fun navigate(url: String, companionPackage: String? = DEFAULT_COMPANION): Boolean {
        if (CompanionDataOperationGate.blocksImplicitNavigation()) {
            Log.i(TAG, "navigate suppressed while Companion data operation is active")
            return false
        }
        try {
            startView(url, companionPackage)
            Log.d(TAG, "navigate -> $url (pkg=$companionPackage)")
            return true
        } catch (e: Exception) {
            try {
                startView(url, null)
                Log.d(TAG, "navigate -> $url (system default)")
                return true
            } catch (e2: Exception) {
                Log.w(TAG, "navigate failed for $url", e2)
                return false
            }
        }
    }

    companion object {
        private const val TAG = "ha-paneld/navigate"
        private const val DEFAULT_COMPANION = CompanionInstaller.MINIMAL_PKG

        internal fun homeUrl(path: String): String = "homeassistant://navigate$path"
    }
}
