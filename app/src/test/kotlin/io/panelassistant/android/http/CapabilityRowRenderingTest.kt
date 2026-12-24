package io.panelassistant.android.http

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every capability row is catalogue text: each branch must render in every shipped locale with no
 * unknown key and no placeholder left unfilled.
 */
class CapabilityRowRenderingTest {
    private val placeholder = Regex("\\{[a-zA-Z_]+\\}")

    @Test fun `every row renders in every shipped locale with its placeholders filled`() {
        val locales = File("src/main/assets/i18n").list()!!.map { it.removeSuffix(".json") }
        val cases = capabilityRowCases()
        for (locale in locales) {
            val strings = testCatalogue.strings(locale)
            for ((label, cap) in cases) {
                val row = capRowsHtml(listOf(cap), strings)
                assertFalse("$locale $label left a placeholder: $row", placeholder.containsMatchIn(row))
            }
        }
    }

    @Test fun `a status mark is named only when the note does not already say the status`() {
        val strings = testCatalogue.strings("en")
        val available = capRowsHtml(listOf(DiagReader.systemActionsCapability(rootish = true)), strings)
        assertTrue(available, available.contains("<span aria-hidden=\"true\""))
        val absent = capRowsHtml(listOf(DiagReader.systemActionsCapability(rootish = false)), strings)
        assertTrue(absent, absent.contains("<span role=\"img\" aria-label=\"unavailable\""))
    }
}
