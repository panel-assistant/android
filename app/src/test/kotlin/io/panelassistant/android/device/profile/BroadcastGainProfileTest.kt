package io.panelassistant.android.device.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BroadcastGainProfileTest {
    private fun parse(line: String) =
        ProfileYaml.parse(ProfileYaml.serialize(testProfileDocument()).replaceFirst("\nhardware:\n", "\nhardware:\n$line"))

    private fun gain(document: ProfileDocument) =
        DataDeviceProfile(document = document, productVersion = "", revision = "test", trustedBundledContent = true).broadcastGain

    private fun issuePaths(document: ProfileDocument) = ProfileValidator.validate(document, "1.0.0", bundled = false).map { it.path }

    @Test fun anOmittedGainIsTheDefault() {
        assertEquals(0.3f, gain(checkNotNull(parse("").document)))
    }

    @Test fun aGainInRangeReachesTheProfileAndSurvivesSerialization() {
        listOf("0.05" to 0.05f, "0.42" to 0.42f, "1.0" to 1f).forEach { (text, expected) ->
            val parsed = parse("  broadcast_gain: $text\n")
            assertEquals(emptyList<ProfileIssue>(), parsed.issues)
            val document = checkNotNull(parsed.document)
            assertTrue(text, issuePaths(document).isEmpty())
            assertEquals(expected, gain(document))
            assertEquals(document, ProfileYaml.parse(ProfileYaml.serialize(document)).document)
        }
    }

    @Test fun aGainOutsideTheRangeIsRefused() {
        listOf("0.04", "1.01").forEach { text ->
            val document = parse("  broadcast_gain: $text\n").document
            assertNotNull(text, document)
            assertEquals(text, listOf("hardware.broadcast_gain"), issuePaths(document!!))
        }
    }
}
