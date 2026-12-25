package io.panelassistant.android.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class BrightnessWriteAttributionTest {
    @Test fun matchingOwnedWriteIsConsumedOnlyOnce() {
        val journal = BrightnessWriteAttribution()
        journal.record(120, 1_000)

        assertTrue(journal.consume(120, 1_100))
        assertFalse(journal.consume(120, 1_101))
    }

    @Test fun reorderedCallbacksCanMatchDifferentRecentLevels() {
        val journal = BrightnessWriteAttribution()
        journal.record(80, 1_000)
        journal.record(160, 1_010)

        assertTrue(journal.consume(160, 1_020))
        assertTrue(journal.consume(80, 1_030))
    }

    @Test fun expiredOrDifferentLevelIsExternal() {
        val journal = BrightnessWriteAttribution(windowMs = 100)
        journal.record(100, 1_000)

        assertFalse(journal.consume(101, 1_050))
        assertFalse(journal.consume(100, 1_101))
    }

    @Test fun journalIsBounded() {
        val journal = BrightnessWriteAttribution(maximumEntries = 3)
        repeat(10) { journal.record(it, it.toLong()) }
        assertEquals(3, journal.sizeForTest())
    }

    @Test fun aFailedClaimCancelsOnlyItselfNotAnEarlierWriteOfTheSameLevel() {
        val journal = BrightnessWriteAttribution()
        journal.record(120, 1_000)
        val pending = journal.begin(120)
        journal.cancel(pending)
        assertTrue("the earlier accepted write of 120 is still owned", journal.consume(120, 1_020))
        assertFalse(journal.consume(120, 1_030))
    }

    /** A report taken while a repeat of the level is pending is the accepted write's, whatever the repeat does next. */
    @Test fun aReportDuringARepeatOfTheLevelTakesTheAcceptedWrite() {
        val refusedRepeat = BrightnessWriteAttribution()
        refusedRepeat.record(120, 1_000)
        val refused = refusedRepeat.begin(120)
        assertTrue(refusedRepeat.consume(120, 1_010))
        refusedRepeat.cancel(refused)
        assertFalse("nothing is left to swallow a genuine return to 120", refusedRepeat.consume(120, 1_020))

        val acceptedRepeat = BrightnessWriteAttribution()
        acceptedRepeat.record(120, 1_000)
        val accepted = acceptedRepeat.begin(120)
        assertTrue(acceptedRepeat.consume(120, 1_010))
        acceptedRepeat.accept(accepted, 1_015)
        assertTrue("the repeat keeps its own claim for its own report", acceptedRepeat.consume(120, 1_020))
        assertFalse(acceptedRepeat.consume(120, 1_030))

        // Two writers of one level: the older is still pending when the newer is accepted and reported.
        val overlapping = BrightnessWriteAttribution()
        val older = overlapping.begin(120)
        overlapping.record(120, 1_000)
        assertTrue(overlapping.consume(120, 1_010))
        overlapping.cancel(older)
        assertFalse("the refused older write leaves no claim behind", overlapping.consume(120, 1_020))
    }

    @Test fun aPendingClaimOutlivesTheWindowAndAnAcceptedOneAgesFromAcceptance() {
        val journal = BrightnessWriteAttribution(windowMs = 3_000)
        journal.record(50, 0)
        journal.begin(120)
        assertTrue("a write still pending after the window keeps its claim", journal.consume(120, 3_001))
        val accepted = journal.begin(130)
        journal.accept(accepted, 5_000)
        assertTrue("aged from acceptance, not from the claim", journal.consume(130, 7_999))
        val late = journal.begin(140)
        journal.accept(late, 5_000)
        assertFalse(journal.consume(140, 8_001))
    }

    @Test fun aPendingClaimNeverEvictsAnAcceptedWrite() {
        val journal = BrightnessWriteAttribution(maximumEntries = 3)
        repeat(3) { journal.record(10 + it, 1_000L + it) }
        val refused = journal.begin(99)
        // An outside change the observer looks up while the write is pending prunes the journal.
        assertFalse(journal.consume(77, 1_050))
        journal.cancel(refused)
        repeat(3) { assertTrue("accepted write ${10 + it} is still owned", journal.consume(10 + it, 1_100)) }
    }

    /** The observer samples the clock at 100, the writer accepts at 101, then the observer takes the journal. */
    @Test fun anAcceptanceNewerThanTheObserversClockSampleIsStillOwned() {
        val journal = BrightnessWriteAttribution()
        val claim = journal.begin(120)
        journal.accept(claim, 101)
        assertTrue(journal.consume(120, 100))
        assertFalse(journal.consume(120, 100))
    }

    @Test fun clearAcceptedExceptDropsOlderAcceptedClaimsAndKeepsCurrentAndPending() {
        val journal = BrightnessWriteAttribution()
        journal.record(110, 1_000)
        val pending = journal.begin(90)
        val zero = journal.begin(0)
        journal.clearAcceptedExcept(zero)
        journal.accept(zero, 1_010)

        assertFalse("pre-off accepted 110 claim is cleared", journal.consume(110, 1_020))
        assertTrue("unrelated pending claim is preserved", journal.consume(90, 1_020))
        assertTrue("current zero claim is preserved", journal.consume(0, 1_020))
    }
}
