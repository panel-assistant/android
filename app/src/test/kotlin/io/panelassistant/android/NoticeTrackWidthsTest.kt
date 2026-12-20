package io.panelassistant.android

import org.junit.Assert.assertEquals
import org.junit.Test

class NoticeTrackWidthsTest {
    @Test fun durationsSetTheWholeWidthWhenAllLabelsFit() {
        val labels = listOf(50, 60, 70)
        val times = listOf(1_000L, 3_000L, 2_000L)
        assertEquals(listOf(60, 180, 120), noticeTrackWidths(360, labels, times))
        assertEquals(listOf(50, 150, 100), noticeTrackWidths(300, labels, times))
    }

    @Test fun pinningOneLabelCanMakeAnotherTooSmall() {
        val labels = listOf(80, 40, 70)
        val times = listOf(1L, 7L, 2L)
        assertEquals(listOf(80, 210, 70), noticeTrackWidths(360, labels, times))
        assertEquals(listOf(80, 280, 80), noticeTrackWidths(440, labels, times))
    }

    @Test fun narrowRowsWrapInProportionToTextEvenForAnInstantStep() {
        val labels = listOf(120, 180, 100)
        val times = listOf(0L, 99L, 1L)
        assertEquals(listOf(60, 90, 50), noticeTrackWidths(200, labels, times))
        assertEquals(listOf(120, 180, 100), noticeTrackWidths(400, labels, times))
    }

    @Test fun fractionalSharesUseEveryPixel() {
        val widths = noticeTrackWidths(380, listOf(65, 70, 80), listOf(1L, 1L, 1L))
        assertEquals(380, widths.sum())
        assertEquals(listOf(126, 127, 127), widths.sorted())
    }
}
