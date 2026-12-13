package io.panelassistant.android.http

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The production wiring behind [TameHandBackRaceTest]: TameController and Config need an Android context, so the
 * race test builds the controller and the authority from fakes. This pins the production call sites instead, so a
 * new caller of a vendor-package actuator cannot bypass the two entry points that hold TAME_MUTATION_LOCK: the
 * authority's pass (every reconcileBlocklist call except the hand-back's own restore) and
 * HandBackHomeController.handBack (the restore and the re-enable), its only public entry point.
 *
 * Source-text reason: the production composition needs TameController and Config, which have no JVM seam (no
 * Robolectric), so the call sites are the only production-shaped evidence a unit test can read.
 */
class TameMutationEntryPointsTest {
    @Test
    fun `every production caller of a vendor-package actuator goes through a locked entry point`() {
        val root = File("src/main/kotlin")
        val calls = Regex("""\breconcileBlocklist\(|\brestoreEveryOwnedPackage\b|\badoptAndEnable\b|\bTameReconcileAuthority\(|\bhandBackHomeController\(""")
        val found = root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().asSequence()
                .filterNot { line -> line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/**") } }
                .filterNot { it.contains("fun reconcileBlocklist(") || it.contains("fun restoreEveryOwnedPackage(") ||
                    it.contains("fun adoptAndEnable(") || it.contains("fun handBackHomeController(") ||
                    it.contains("class TameReconcileAuthority(") }
                .flatMap { line -> calls.findAll(line).map { "${file.name}: ${it.value.trimEnd('(')}" } }
        }.sorted().toList()
        assertEquals(
            listOf(
                // The hand-back's restore and re-enable, bound inside handBack's lock.
                "HandBackHomeController.kt: adoptAndEnable",
                "HandBackHomeController.kt: restoreEveryOwnedPackage",
                // The production hand-back route builds the controller.
                "HandBackHomeRoutes.kt: handBackHomeController",
                // The single authority instance.
                "PaneldServer.kt: TameReconcileAuthority",
                // Startup's hand-back of an unfinished setup's HOME, through the same handBack.
                "PaneldService.kt: handBackHomeController",
                // restoreEveryOwnedPackage's body: reached only from the hand-back above.
                "TameController.kt: reconcileBlocklist",
                // The authority's production pass, run inside its lock.
                "TameReconcileAuthority.kt: reconcileBlocklist",
            ),
            found,
        )
    }
}
