package io.panelassistant.android.http

import org.junit.Assert.assertEquals
import org.junit.Test

class WebViewSigningDiagnosticTest {
    @Test fun fingerprintsTheInstalledActiveProviderRatherThanInferringItsSignerFromItsName() {
        var queriedPackage: String? = null
        val line = PanelInfo.webViewSigningLine("com.google.android.webview") { packageName ->
            queriedPackage = packageName
            listOf("abc".toByteArray())
        }

        assertEquals("com.google.android.webview", queriedPackage)
        assertEquals(
            "[webview-signing] provider=com.google.android.webview cert_sha256=" +
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            line,
        )
    }

    @Test fun includesEveryCurrentSignerInStableOrder() {
        val line = PanelInfo.webViewSigningLine("com.android.webview") {
            listOf("abc".toByteArray(), "hello".toByteArray())
        }

        assertEquals(
            "[webview-signing] provider=com.android.webview cert_sha256=" +
                "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824," +
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            line,
        )
    }

    @Test fun missingProviderDoesNotQueryOrInventASigner() {
        assertEquals(
            "[webview-signing] provider=unknown cert_sha256=unavailable",
            PanelInfo.webViewSigningLine(null) { error("Must not query an unknown provider") },
        )
    }

    @Test fun inaccessibleOrEmptySigningDataIsExplicitlyUnavailable() {
        val expected = "[webview-signing] provider=com.google.android.webview cert_sha256=unavailable"
        assertEquals(expected, PanelInfo.webViewSigningLine("com.google.android.webview") { error("private error") })
        assertEquals(expected, PanelInfo.webViewSigningLine("com.google.android.webview") { emptyList() })
        assertEquals(expected, PanelInfo.webViewSigningLine("com.google.android.webview") { listOf(byteArrayOf()) })
    }

    @Test fun tlsTrustLineDistinguishesIsrgRootX1FromIsrgRootX2AcrossSystemAndApexStores() {
        val systemDir = java.nio.file.Files.createTempDirectory("cacerts-sys").toFile()
        val apexDir = java.nio.file.Files.createTempDirectory("cacerts-apex").toFile()
        try {
            assertEquals(
                "[tls-trust] isrg_root_x1=absent isrg_root_x2=absent",
                PanelInfo.tlsTrustLine(listOf(systemDir, apexDir)),
            )

            // Android 8.1-11 full-ROM panels: ISRG Root X1 (6187b673.0) present, X2 (8794b4e3.0) absent.
            java.io.File(systemDir, PanelInfo.ISRG_ROOT_X1_CACERT).writeText("x1")
            assertEquals(
                "[tls-trust] isrg_root_x1=present isrg_root_x2=absent",
                PanelInfo.tlsTrustLine(listOf(systemDir, apexDir)),
            )

            // Android 14 (APEX conscrypt) or Shelly 2.8.5+: both ISRG Root X1 and X2 present.
            java.io.File(apexDir, PanelInfo.ISRG_ROOT_X2_CACERT).writeText("x2")
            assertEquals(
                "[tls-trust] isrg_root_x1=present isrg_root_x2=present",
                PanelInfo.tlsTrustLine(listOf(systemDir, apexDir)),
            )
        } finally {
            systemDir.deleteRecursively()
            apexDir.deleteRecursively()
        }
    }
}
