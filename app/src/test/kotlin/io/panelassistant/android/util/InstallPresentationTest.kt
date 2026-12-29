package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class InstallPresentationTest {
    @Test fun frozenVocabularyAndCanonicalEnvelopeAreExact() {
        assertEquals(121, InstallPresentation.SUPPORTED_CODES.size)
        val presentation = InstallPresentation(
            "managed-pinned",
            mapOf("component" to "companion", "current" to "0.9.6", "latest" to "0.9.7", "cap" to "0.9.6"),
        )

        val json = JSONObject(presentation.json())
        assertEquals(setOf("code", "params"), json.keys().asSequence().toSet())
        assertEquals("managed-pinned", json.getString("code"))
        assertEquals("companion", json.getJSONObject("params").getString("component"))
    }

    @Test fun codeSpecificRequiredOptionalAndUnknownParametersFailClosed() {
        assertNull(InstallPresentation.create("unknown-code"))
        assertNull(InstallPresentation.create("operation-working"))
        assertNull(InstallPresentation.create("restore-completed", mapOf("detail" to "raw exception")))
        assertNotNull(InstallPresentation.create("status-storage-warning"))
        assertNotNull(InstallPresentation.create("status-storage-warning", mapOf("usable_bytes" to "42")))
        assertNull(InstallPresentation.create("status-storage-warning", mapOf("count" to "1")))
    }

    @Test fun parameterDomainsAndEnvelopeBoundsAreEnforced() {
        assertNull(InstallPresentation.create("operation-working", mapOf("owner" to "raw English")))
        assertNull(InstallPresentation.create("restore-completed-with-state", mapOf("count" to "01")))
        assertNull(InstallPresentation.create("package-uninstalled", mapOf("package" to "not a package")))
        assertNull(
            InstallPresentation.create(
                "status-webview-old",
                mapOf("current_engine" to "1", "target_chromium" to "2", "guide_url" to "javascript:alert(1)"),
            ),
        )
        assertNull(
            InstallPresentation.create(
                "status-storage-warning",
                mapOf(
                    "usable_bytes" to "1".repeat(19),
                    "total_bytes" to "2".repeat(19),
                    "used_percent" to "99.${"9".repeat(513)}",
                    "database_bytes" to "3".repeat(19),
                    "wal_bytes" to "4".repeat(19),
                ),
            ),
        )
        assertTrue(
            InstallPresentation("operation-working", mapOf("owner" to "paneld"))
                .json().toByteArray(Charsets.UTF_8).size <= InstallPresentation.MAX_SERIALIZED_BYTES,
        )
    }

    @Test fun parametersAreSnapshottedAfterAdmission() {
        val mutable = linkedMapOf("owner" to "paneld")
        val presentation = InstallPresentation("operation-working", mutable)
        mutable["owner"] = "companion"

        assertEquals("paneld", presentation.params["owner"])
        assertFalse(presentation.params === mutable)

        val parameterMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (presentation.params as MutableMap<String, String>)["owner"] = "companion"
        }.exceptionOrNull()
        assertTrue(parameterMutation is UnsupportedOperationException)
        assertEquals("paneld", JSONObject(presentation.json()).getJSONObject("params").getString("owner"))

        val vocabularyMutation = runCatching {
            @Suppress("UNCHECKED_CAST")
            (InstallPresentation.SUPPORTED_CODES as MutableSet<String>).add("attacker-code")
        }.exceptionOrNull()
        assertTrue(vocabularyMutation is UnsupportedOperationException)
        assertNull(InstallPresentation.create("attacker-code"))
    }

}
