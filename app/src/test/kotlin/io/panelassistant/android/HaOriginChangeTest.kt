package io.panelassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The one rule the Configure door, imports and restores use to clear a sign-in when the panel moves to another
 * Home Assistant: another spelling of the same address keeps it. */
class HaOriginChangeTest {
    private val stored = "https://ha.example.net:8123"
    private val incoming = mapOf("ha_token" to "token-new")

    @Test fun anotherSpellingOfTheSameAddressKeepsTheSignIn() {
        for (spelling in listOf(
            "https://HA.Example.NET:8123",
            "HTTPS://ha.example.net:8123/",
            "https://ha.example.net.:8123",
            " https://ha.example.net:8123 ",
        )) {
            assertNull(spelling, haSignInAfterOriginChange(stored, incoming + ("ha_url" to spelling)))
        }
        assertNull(haSignInAfterOriginChange("http://ha.local", mapOf("ha_url" to "http://ha.local:80")))
        assertNull(haSignInAfterOriginChange("https://ha.local:443", mapOf("ha_url" to "https://ha.local")))
    }

    @Test fun anotherHomeAssistantClearsTheSignIn() {
        for (moved in listOf(
            "https://other.example.net:8123",
            "http://ha.example.net:8123",
            "https://ha.example.net:8124",
            "https://ha.example.net:8123/second",
        )) {
            val after = haSignInAfterOriginChange(stored, incoming + ("ha_url" to moved))
            assertNotNull(moved, after)
            assertEquals(moved, after!!.url)
            assertEquals("token-new", after.accessToken)
            assertEquals("", after.refreshToken)
        }
    }
}
