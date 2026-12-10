package io.panelassistant.android.device.profile

import io.panelassistant.android.device.WebViewSpec
import io.panelassistant.android.util.InstallPins

/** Audited artifacts compiled into the core; declarative profiles can select but cannot redefine them. */
object ProfileArtifacts {
    val webViews: Map<String, WebViewSpec> = mapOf(
        "lineageos-138-arm" to WebViewSpec(
            url = "https://panel-assistant.io/downloads/webview/3fe65c631ce9b0f8e573198a783cf8ad1013aef02b83f04e7871952879b599cf.apk",
            version = "138.0.7204.63",
            certSha256 = InstallPins.WEBVIEW_CERT_SHA256_A,
            apkSha256 = "3fe65c631ce9b0f8e573198a783cf8ad1013aef02b83f04e7871952879b599cf",
            versionCode = 720406301L,
            size = 244902814L,
            // This exact APK contains both 64-bit and 32-bit ARM ELF payloads.
            abis = setOf("arm64-v8a", "armeabi-v7a"),
            minSdk = 26,
            maxSdk = 28,
        ),
        "lineageos-150-arm" to WebViewSpec(
            url = "https://panel-assistant.io/downloads/webview/7b35eee0823ddf68cf758d903aee724de4ab1326f458e283612caa682d496f7b.apk",
            version = "150.0.7871.63",
            certSha256 = InstallPins.WEBVIEW_CERT_SHA256_B,
            apkSha256 = "7b35eee0823ddf68cf758d903aee724de4ab1326f458e283612caa682d496f7b",
            versionCode = 787106300L,
            size = 95283023L,
            abis = setOf("armeabi-v7a"),
            minSdk = 29,
        ),
        "lineageos-150-arm64" to WebViewSpec(
            url = "https://panel-assistant.io/downloads/webview/1319b1e76b4e1cb32d7019b6f7566ebb048e3c09bd0f344124122e58390b5939.apk",
            version = "150.0.7871.63",
            certSha256 = InstallPins.WEBVIEW_CERT_SHA256_B,
            apkSha256 = "1319b1e76b4e1cb32d7019b6f7566ebb048e3c09bd0f344124122e58390b5939",
            versionCode = 787106301L,
            size = 262187199L,
            abis = setOf("arm64-v8a", "armeabi-v7a"),
            minSdk = 29,
        ),
        "lineageos-156-arm" to WebViewSpec(
            url = "https://panel-assistant.io/downloads/webview/0dc261c3f37e9ac16a4f593ef316a097fc59815bb2082a8e38c519647bbcb3cc.apk",
            version = "156.0.8078.47",
            certSha256 = InstallPins.WEBVIEW_CERT_SHA256_B,
            apkSha256 = "0dc261c3f37e9ac16a4f593ef316a097fc59815bb2082a8e38c519647bbcb3cc",
            versionCode = 807804700L,
            size = 98126751L,
            abis = setOf("armeabi-v7a"),
            minSdk = 29,
        ),
    )
}
