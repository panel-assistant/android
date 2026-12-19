package io.panelassistant.android

import java.util.Properties

// PackageManager can already see a replacement while this process still runs the previous APK.
internal object ReleaseVersion {
    @JvmField val CODE: Int
    @JvmField val NAME: String

    init {
        val version = Properties()
        checkNotNull(javaClass.getResourceAsStream("/panel-assistant-version.properties")).use(version::load)
        CODE = version.getProperty("versionCode").toInt()
        NAME = version.getProperty("versionName")
    }
}
