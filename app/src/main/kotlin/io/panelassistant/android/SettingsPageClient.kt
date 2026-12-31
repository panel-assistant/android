package io.panelassistant.android

import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient

/** The client of the settings screen's page. Installing one also keeps links and the settings form's POST inside it. */
internal class SettingsPageClient(
    /** A page is on screen. */
    private val shown: () -> Unit,
    /** Close the settings screen, which releases its page. */
    private val close: () -> Unit,
) : WebViewClient() {
    override fun onPageFinished(view: WebView, url: String) = shown()

    /** The page shares its engine with the dashboard, and Android ends the whole app unless this answers for it. */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        Log.w(DashboardActivity.TAG, "settings page's renderer gone (crash=${detail.didCrash()}) — closing it")
        close()
        return true
    }
}
