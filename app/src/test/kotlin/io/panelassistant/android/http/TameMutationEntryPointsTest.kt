package io.panelassistant.android.http

import io.panelassistant.android.testsupport.TestSources
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The call sites [TameHandBackRaceTest] cannot see: it drives the production hand-back dependencies and authority,
 * but not another caller. This counts the callers of the three actuators that must run under TAME_MUTATION_LOCK, so a
 * new one is noticed. The callers counted here run inside the authority's pass or HandBackHomeController.handBack,
 * which both hold it.
 *
 * Source-text reason: a caller that does not exist yet cannot be exercised; the call sites are the contract.
 */
class TameMutationEntryPointsTest {
    @Test
    fun `the locked vendor-package actuators gain no further caller`() {
        val callers = mapOf(
            // The authority's pass, and restoreEveryOwnedPackage's own body.
            "reconcileBlocklist" to 2,
            // The hand-back's restore and re-enable.
            "restoreEveryOwnedPackage" to 1,
            "adoptAndEnable" to 1,
        )
        val production = TestSources.productionCode()
        callers.forEach { (actuator, locked) ->
            val call = Regex("""(?<!fun )\b$actuator\b""")
            val sites = production.flatMap { (path, code) ->
                code.lines().flatMap { line -> call.findAll(line).map { "$path: ${line.trim()}" } }
            }
            assertEquals("callers of $actuator; a new one must hold TAME_MUTATION_LOCK: $sites", locked, sites.size)
        }
    }
}
