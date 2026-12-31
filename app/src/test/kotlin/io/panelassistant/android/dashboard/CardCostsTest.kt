package io.panelassistant.android.dashboard

import io.panelassistant.android.HaPaneldV2Protocol
import io.panelassistant.android.control.BuiltinDashboard
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class CardCostsTest {
    private val owner = BuiltinDashboard.acquireActivityOwner()
    private val ran = mutableListOf<String>()
    private var loaded = true

    @Before fun show() {
        BuiltinDashboard.setPageRunner(owner) { script -> loaded.also { if (it) ran += script } }
        BuiltinDashboard.setActivityForeground(owner, true)
    }

    @After fun leave() = BuiltinDashboard.releaseActivityOwner(owner)

    private fun page(payload: String) = HaPaneldV2Protocol.parse("""{"type":"cardCosts","payload":$payload}""")
    /** The page's answer to the last script it was given, or to an [earlier] one. */
    private fun answers(payload: String, earlier: String = ran.last()) {
        val run = earlier.substringAfterLast('(').removeSuffix(")")
        CardCosts.answered((page(payload.replaceFirst("{", """{"run":$run,""")) as HaPaneldV2Protocol.Incoming.CardCosts).answer)
    }

    @Test fun `the shown page runs the script and its answer is the result`() = runBlocking {
        val asked = async(start = CoroutineStart.UNDISPATCHED) { CardCosts.measure("time the cards") }
        assertEquals("time the cards", ran.single().substringBeforeLast('('))
        assertEquals("a second request does not start another", "busy", CardCosts.measure("again").getString("error"))
        assertEquals(1, ran.size)

        answers("""{"cards":[{"type":"tile","name":"Lamp","ms":2.5,"extra":1}]}""")
        assertEquals("""{"cards":[{"type":"tile","name":"Lamp","ms":2.5}]}""", ordered(asked.await()))
        assertEquals("the next request may run", "failed", CardCosts.measure("again", timeoutMs = 1).getString("error"))
    }

    @Test fun `an answer that comes after its request is over is not given to the next one`() = runBlocking {
        assertEquals("failed", CardCosts.measure("time the cards", timeoutMs = 1).getString("error"))
        val late = ran.single()
        val retry = async(start = CoroutineStart.UNDISPATCHED) { CardCosts.measure("time the cards") }
        answers("""{"cards":[{"type":"gone","name":"","ms":9}]}""", earlier = late)
        answers("""{"cards":[{"type":"tile","name":"","ms":2}]}""")
        assertEquals("""{"cards":[{"type":"tile","name":"","ms":2.0}]}""", ordered(retry.await()))
    }

    @Test fun `a dashboard with no page loaded is not waited for`() = runBlocking {
        loaded = false
        assertEquals("not_shown", CardCosts.measure("time the cards").getString("error"))
    }

    @Test fun `a dashboard that is not on the screen is not measured`() = runBlocking {
        BuiltinDashboard.setActivityForeground(owner, false)
        assertEquals("not_shown", CardCosts.measure("time the cards").getString("error"))
        assertEquals(emptyList<String>(), ran)
    }

    @Test fun `an answer that is not a list of times is refused`() {
        for (bad in listOf("null", "{}", """{"cards":[1]}""", """{"cards":[{"type":"tile","ms":-1}]}""", """{"cards":[{"type":"tile"}]}""")) {
            assertEquals(bad, HaPaneldV2Protocol.Incoming.Malformed("invalid-card-costs"), page(bad))
        }
        assertEquals("failed", (page("""{"error":"anything"}""") as HaPaneldV2Protocol.Incoming.CardCosts).answer.result.getString("error"))
    }

    private fun ordered(answer: JSONObject): String = answer.getJSONArray("cards").let { cards ->
        (0 until cards.length()).joinToString(",", """{"cards":[""", "]}") {
            cards.getJSONObject(it).run { """{"type":"${getString("type")}","name":"${getString("name")}","ms":${getDouble("ms")}}""" }
        }
    }
}
