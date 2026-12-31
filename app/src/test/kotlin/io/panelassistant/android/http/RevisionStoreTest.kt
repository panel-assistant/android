package io.panelassistant.android.http

import io.panelassistant.android.config.ConfigBundle
import io.panelassistant.android.config.RevisionRing
import io.panelassistant.android.testsupport.PowerCut
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RevisionStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun snapshotRetainsExactlyTheConfiguredRingCapacity() {
        val store = RevisionStore(temporary.root)
        repeat(RevisionRing.MAX + 5) { index ->
            store.snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to "panel-$index")))
        }

        val revisions = store.list()
        assertEquals(RevisionRing.MAX, revisions.size)
        assertEquals("panel-${RevisionRing.MAX + 4}", revisions.first().second.values["friendly_name"])
        assertEquals("panel-5", revisions.last().second.values["friendly_name"])
    }

    @Test fun aPowerCutOrAFullDiskNeverLeavesAnUnreadableRevision() {
        fun names(root: File): List<String?> {
            val history = RevisionStore(root).list().map { it.second.values["friendly_name"] }
            val saved = File(root, "config-revisions").list().orEmpty().count { it.endsWith(".json") }
            assertEquals("every saved revision can be read back", saved, history.size)
            return history
        }
        val full = List(RevisionRing.MAX) { "panel-$it" }
        val save = PowerCut(
            prepare = { root -> full.forEach { RevisionStore(root).snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to it))) } },
        ) { root, files -> RevisionStore(root, files).snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to "changed"))) }

        save.afterEveryStep { start ->
            val history = names(start.root)
            assertTrue("$history", history.containsAll(full.drop(1)))
            if (start.returned != null) assertEquals("changed", history.first())
            RevisionStore(start.root).snapshot(ConfigBundle.fromValues(mapOf("friendly_name" to "next")))
            val leftovers = File(start.root, "config-revisions").list().orEmpty().filterNot { it.endsWith(".json") }
            assertEquals("the next revision clears what the cut left", emptyList<String>(), leftovers)
        }
        save.whenEveryStepIsRefused { start ->
            val history = names(start.root)
            assertTrue("$history", history.containsAll(full.drop(1)))
            if (start.returned!!.getOrThrow() != null) assertEquals("changed", history.first())
        }
    }
}
