package io.panelassistant.android.persistence

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The whole point of the section: a panel that had nothing stored and a panel that could not read what it
 * stored must not produce the same archive, and no reader may resolve the difference to silence.
 */
class StateArchiveSectionTest {
    private val entry = "state/app-state.txt"

    @Test fun `an empty panel and an unreadable database no longer write the same manifest`() {
        val empty = StateArchiveSection.manifestFragment(entry, bytes = null, rows = 0, captureFailed = false)
        val failed = StateArchiveSection.manifestFragment(entry, bytes = null, rows = 0, captureFailed = true)

        assertNull("a panel with no stored rows still writes no state section", empty)
        assertNotNull("an unreadable database must still write a state section", failed)
        val failure = JSONObject(failed!!)
        assertEquals(setOf("error"), failure.keys().asSequence().toSet())
        assertEquals("capture-failed", failure.get("error"))
        assertNotEquals("an unreadable database must be distinguishable from an empty one", empty, failed)
    }

    @Test fun `a captured section declares its entry size and row count`() {
        val section = JSONObject(requireNotNull(
            StateArchiveSection.manifestFragment(entry, bytes = 4096, rows = 76, captureFailed = false),
        ))
        assertEquals(setOf("entry", "size", "rows"), section.keys().asSequence().toSet())
        assertEquals(entry, section.get("entry"))
        assertEquals(4096, section.get("size"))
        assertEquals(76, section.get("rows"))
    }

    @Test fun `an entry name is JSON-escaped rather than concatenated`() {
        val oddEntry = "state/\"odd\".txt"
        val section = JSONObject(requireNotNull(
            StateArchiveSection.manifestFragment(oddEntry, bytes = 1, rows = 1, captureFailed = false),
        ))
        assertEquals(setOf("entry", "size", "rows"), section.keys().asSequence().toSet())
        assertEquals(oddEntry, section.get("entry"))
        assertEquals(1, section.get("size"))
        assertEquals(1, section.get("rows"))
    }

    @Test fun `a failed capture can never also declare a payload`() {
        assertThrows(IllegalArgumentException::class.java) {
            StateArchiveSection.manifestFragment(entry, bytes = 1, rows = 1, captureFailed = true)
        }
    }

    @Test fun `an absent section stays absent and a declared payload stays restorable`() {
        assertEquals(StateArchiveSection.Disposition.ABSENT, StateArchiveSection.restoreStateDisposition(null))
        assertEquals(
            StateArchiveSection.Disposition.RESTORABLE,
            StateArchiveSection.restoreStateDisposition(
                JSONObject("""{"entry":"state/app-state.txt","size":10,"rows":3}"""),
            ),
        )
    }

    @Test fun `a marked section is incomplete rather than nothing to restore`() {
        assertEquals(
            StateArchiveSection.Disposition.INCOMPLETE,
            StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":"capture-failed"}""")),
        )
    }

    @Test fun `an unknown error code is still incomplete so a newer writer is never read as complete`() {
        assertEquals(
            StateArchiveSection.Disposition.INCOMPLETE,
            StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":"some-later-code"}""")),
        )
    }

    @Test fun `a section that claims neither a payload nor a failure is malformed`() {
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("{}")))
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("""{"size":12}""")))
    }

    @Test fun `a section that claims both a payload and a failure is malformed`() {
        assertNull(
            StateArchiveSection.restoreStateDisposition(
                JSONObject("""{"entry":"state/app-state.txt","size":10,"rows":3,"error":"capture-failed"}"""),
            ),
        )
    }

    @Test fun `an error that is not usable text is malformed`() {
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":12}""")))
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":true}""")))
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":{"code":"x"}}""")))
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject("""{"error":""}""")))
    }

    @Test fun `an error code is bounded so a manifest cannot smuggle prose through it`() {
        val longest = "e".repeat(64)

        assertEquals(
            StateArchiveSection.Disposition.INCOMPLETE,
            StateArchiveSection.restoreStateDisposition(JSONObject(mapOf("error" to longest))),
        )
        assertNull(StateArchiveSection.restoreStateDisposition(JSONObject(mapOf("error" to longest + "e"))))
    }
}
