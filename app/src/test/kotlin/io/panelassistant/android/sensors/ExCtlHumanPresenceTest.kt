package io.panelassistant.android.sensors

import io.panelassistant.android.testsupport.scratchDirectory
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExCtlHumanPresenceTest {

    @Test fun parsesActiveLowPresenceWithTrailingNulBytesAndWhitespace() {
        val presentCases = listOf(
            byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0),
            byteArrayOf('0'.code.toByte(), 0),
            byteArrayOf('0'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte(), 0, 0),
            byteArrayOf(' '.code.toByte(), '0'.code.toByte(), '\n'.code.toByte(), 0, ' '.code.toByte()),
            byteArrayOf('0'.code.toByte(), '\n'.code.toByte()),
            byteArrayOf('0'.code.toByte()),
        )
        presentCases.forEach { raw ->
            assertTrue("expected active-low '0' to be present", ExCtlHumanPresenceReader.parsePresent(ByteArrayInputStream(raw)))
            assertEquals(0f, ExCtlHumanPresenceReader.parse(ByteArrayInputStream(raw)), 0f)
        }

        val clearCases = listOf(
            byteArrayOf('1'.code.toByte(), '\n'.code.toByte(), 0),
            byteArrayOf('1'.code.toByte(), 0),
            byteArrayOf('1'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte(), 0, 0),
            byteArrayOf('\t'.code.toByte(), '1'.code.toByte(), '\n'.code.toByte(), 0),
            byteArrayOf('1'.code.toByte(), '\n'.code.toByte()),
            byteArrayOf('1'.code.toByte()),
        )
        clearCases.forEach { raw ->
            assertFalse("expected active-low '1' to be clear", ExCtlHumanPresenceReader.parsePresent(ByteArrayInputStream(raw)))
            assertEquals(1f, ExCtlHumanPresenceReader.parse(ByteArrayInputStream(raw)), 0f)
        }
    }

    @Test fun rejectsMalformedEmbeddedNulAndOversizedPayloads() {
        val badCases = listOf(
            byteArrayOf(),
            byteArrayOf(0),
            byteArrayOf('\n'.code.toByte(), 0),
            byteArrayOf('2'.code.toByte(), '\n'.code.toByte(), 0),
            byteArrayOf('0'.code.toByte(), 0, '1'.code.toByte()),
            byteArrayOf('0'.code.toByte(), ' '.code.toByte(), '1'.code.toByte()),
            "present\n\u0000".toByteArray(Charsets.US_ASCII),
            ByteArray(17) { '0'.code.toByte() },
        )
        badCases.forEach { raw ->
            assertThrows(IllegalArgumentException::class.java) {
                ExCtlHumanPresenceReader.parse(ByteArrayInputStream(raw))
            }
        }
    }

    @Test fun readerDetectsPresentFileAndRejectsMissingOrMalformedFiles() {
        val dir = scratchDirectory("ex-ctl-human-reader").toFile()
        try {
            val missing = ExCtlHumanPresenceReader(File(dir, "missing"))
            assertFalse(missing.isPresent())

            val node = File(dir, "human")
            node.writeBytes(byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0))
            val reader = ExCtlHumanPresenceReader(node)
            assertTrue(reader.isPresent())
            assertEquals(0f, reader.read(), 0f)

            node.writeBytes(byteArrayOf('1'.code.toByte(), '\n'.code.toByte(), 0))
            assertTrue(reader.isPresent())
            assertEquals(1f, reader.read(), 0f)

            node.writeBytes("corrupt\u0000".toByteArray(Charsets.US_ASCII))
            assertTrue("isPresent is metadata-only and must not read synchronously", reader.isPresent())
            assertThrows(IllegalArgumentException::class.java) { reader.read() }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun acquisitionPolicyAndDriftMarginHandleExCtlHuman() {
        assertEquals(
            ProximityAcquisition.EX_CTL_HUMAN,
            proximityAcquisition(
                hasVi530x = false,
                proximityGpio = null,
                hasHal = false,
                hasExCtlHuman = true,
            ),
        )
        assertEquals(
            ProximityAcquisition.ABSENT,
            proximityAcquisition(
                hasVi530x = false,
                proximityGpio = null,
                hasHal = false,
                proximityDeclared = false,
                hasExCtlHuman = true,
            ),
        )
        val policy = proximitySourcePolicy(ProximityAcquisition.EX_CTL_HUMAN, halReportingMode = null)
        assertTrue(policy.sparseLearning)
        assertFalse(policy.onChangeHalLiveness)
        assertEquals(0f, proximityDriftMargin(ProximityAcquisition.EX_CTL_HUMAN), 0f)
    }

    @Test fun clientPollsTransitionsAndReportsUnavailableWhenNodeDisappears() {
        val dir = scratchDirectory("ex-ctl-human-client").toFile()
        val node = File(dir, "human")
        node.writeBytes(byteArrayOf('1'.code.toByte(), '\n'.code.toByte(), 0))
        val values = CopyOnWriteArrayList<Float>()
        val firstSeen = CountDownLatch(1)
        val secondSeen = CountDownLatch(1)
        val unavailableSeen = CountDownLatch(1)
        val client = ExCtlHumanPresenceClient(
            reader = ExCtlHumanPresenceReader(node),
            pollIntervalMs = 20L,
            onSample = { v ->
                if (values.lastOrNull() != v) {
                    values.add(v)
                    if (values.size == 1) firstSeen.countDown()
                    if (values.size == 2) secondSeen.countDown()
                }
            },
            onUnavailable = { unavailableSeen.countDown() },
        )
        try {
            client.start()
            assertTrue("initial clear state should be delivered", firstSeen.await(2, TimeUnit.SECONDS))
            assertEquals(1f, values[0], 0f)

            node.writeBytes(byteArrayOf('0'.code.toByte(), '\n'.code.toByte(), 0))
            assertTrue("motion transition should be delivered", secondSeen.await(2, TimeUnit.SECONDS))
            assertEquals(0f, values[1], 0f)

            assertTrue(node.delete())
            assertTrue("missing node should trigger unavailable", unavailableSeen.await(2, TimeUnit.SECONDS))
        } finally {
            client.stop()
            dir.deleteRecursively()
        }
    }
}
