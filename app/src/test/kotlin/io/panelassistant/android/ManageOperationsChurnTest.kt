package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManageOperationsChurnTest {
    private val applied = ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null)
    private val holding = CountDownLatch(1)
    private val ran = java.util.concurrent.atomic.AtomicInteger()
    private val operations = ManageOperations(
        ManageTable().apply {
            register("press", ManageKind.COMMAND) { ran.incrementAndGet(); applied }
            register("hold", ManageKind.COMMAND) { holding.await(20, TimeUnit.SECONDS); applied }
        },
    )

    @After fun stop() {
        holding.countDown()
        operations.stop()
    }

    private fun send(op: String, address: String, id: String): CountDownLatch {
        val answered = CountDownLatch(1)
        operations.manage(id, op, JSONObject(), CommandOrigin.peer(address)) { answered.countDown() }
        return answered
    }

    private fun press(address: String, id: String) = assertTrue(send("press", address, id).await(10, TimeUnit.SECONDS))

    /** Nothing outside the owner reports how many browsers it remembers. */
    private fun rememberedOrigins(): Long =
        (ManageOperations::class.java.getDeclaredField("remembered").apply { isAccessible = true }.get(operations) as Map<*, *>)
            .size.toLong()

    @Test fun aBrowserWhoseAddressKeepsChangingIsForgotten() {
        Churn.assertFlat(400, Churn.Gauge("remembered browsers", read = ::rememberedOrigins)) { press("2001:db8::$it", "c$it") }
    }

    @Test fun aRunningCommandAndARecentAnswerOutliveOtherBrowsers() {
        val held = send("hold", "2001:db8::a", "held")
        press("2001:db8::b", "recent")
        repeat(100) {
            press("2001:db8:1::$it", "c$it")
            press("2001:db8::b", "recent")
        }

        assertEquals("a repeated command is answered, not run again", 101, ran.get())
        val repeated = send("hold", "2001:db8::a", "held")
        holding.countDown()
        assertTrue(held.await(10, TimeUnit.SECONDS))
        assertTrue("the running command still answers its repeat", repeated.await(10, TimeUnit.SECONDS))
    }
}
