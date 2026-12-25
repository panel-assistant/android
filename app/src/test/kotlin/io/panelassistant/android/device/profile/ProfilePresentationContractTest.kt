package io.panelassistant.android.device.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePresentationContractTest {
    @Test fun `every admitted code has an exact constructible parameter contract`() {
        assertEquals(211, ProfilePresentation.SUPPORTED_CODES.size)
        ProfilePresentation.SUPPORTED_CODES.forEach { code ->
            val names = requireNotNull(ProfilePresentation.expectedParams(code))
            assertTrue("$code has too many parameters", names.size <= 8)
            val presentation = ProfilePresentation(code, names.associateWith { "sample" })
            assertEquals(code, presentation.code)
            assertEquals(names, presentation.params.keys)
        }
    }

    @Test fun `invalid or oversized presentation parameters cannot be admitted`() {
        assertTrue(runCatching { ProfilePresentation("unknown-value") }.isFailure)
        assertTrue(runCatching { ProfilePresentation("unknown-value", mapOf("wrong" to "value")) }.isFailure)
        assertTrue(
            runCatching {
                ProfilePresentation("unknown-value", mapOf("value" to "x".repeat(513)))
            }.isFailure,
        )
    }
}
