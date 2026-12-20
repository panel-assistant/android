package io.panelassistant.android

import io.panelassistant.android.gecko.GeckoDashboardEngine

/** This build bundles GeckoView, which draws the dashboard in place of the system WebView. */
internal val bundledDashboardEngine: BundledDashboardEngine? = GeckoDashboardEngine
