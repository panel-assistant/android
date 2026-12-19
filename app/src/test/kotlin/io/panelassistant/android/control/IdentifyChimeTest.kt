package io.panelassistant.android.control

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The repeat-press chime stays gentle: it starts and ends in silence (no click), and the loud call is louder and longer. */
internal class IdentifyChimeTest {
    private fun peak(pcm: ShortArray) = pcm.maxOf { abs(it.toInt()) }

    @Test fun eachChimeStartsAndEndsSilentAndTheLoudOneIsLouderAndLonger() {
        val soft = IdentifyChime.samples(loud = false)
        val loud = IdentifyChime.samples(loud = true)
        for (pcm in listOf(soft, loud)) {
            assertTrue("no click at the start", abs(pcm.first().toInt()) < 200)
            assertTrue("no click at the end", abs(pcm.last().toInt()) < 200)
        }
        assertTrue("the soft chime stays quiet", peak(soft) < Short.MAX_VALUE * 0.3)
        assertTrue("the loud chime is louder", peak(loud) > peak(soft) * 2)
        assertTrue("the loud chime is longer", loud.size > soft.size * 2)
    }
}
