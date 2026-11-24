package io.panelassistant.android.http

import io.ktor.http.Parameters
import org.junit.Assert.assertTrue
import org.junit.Test

class FormApprovalBindingTest {
    @Test fun directConfigRejectsAmbiguousDuplicatesInEitherOrder() {
        val firstThenSecond = duplicate("tame_vendor_packages", "com.example.first", "com.example.second")
        val secondThenFirst = duplicate("tame_vendor_packages", "com.example.second", "com.example.first")

        assertTrue(normalizeConfigPostParameters(firstThenSecond) is ConfigPostParameters.Bad)
        assertTrue(normalizeConfigPostParameters(secondThenFirst) is ConfigPostParameters.Bad)
    }

    private fun duplicate(field: String, first: String, second: String) = Parameters.build {
        append(field, first)
        append(field, second)
    }
}
