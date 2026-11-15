package io.panelassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseIdentityContractTest {
    // The release identity is declared once, in app/version.properties. Pinning the numbers here as well
    // meant every version allocation had to edit this test, and a forgotten edit failed CI on the release
    // commit twice. Release builds carry that identity; debug builds keep a stable development identity.
    @Test fun buildConfigCarriesTheDeclaredReleaseIdentity() {
        // app/build.gradle.kts passes the declared values; the version code only to the release tests, so a
        // version-code bump leaves the debug test task's inputs unchanged.
        val versionName = requireNotNull(System.getProperty("hapaneld.test.declaredVersionName"))
        assertTrue("versionName $versionName is not a release version", Regex("""\d+\.\d+\.\d+(-(rc|preview)\d+)?""").matches(versionName))
        if (BuildConfig.DEBUG) {
            assertEquals("1.0.0", BuildConfig.VERSION_NAME)
            assertEquals(1, BuildConfig.VERSION_CODE)
        } else {
            val versionCode = requireNotNull(System.getProperty("hapaneld.test.declaredVersionCode")).toInt()
            assertTrue("versionCode $versionCode must be positive", versionCode > 0)
            assertEquals(versionName, BuildConfig.VERSION_NAME)
            assertEquals(versionCode, BuildConfig.VERSION_CODE)
        }
    }
}
