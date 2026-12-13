package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.util.ServiceRuntimeOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Two credential changes whose transport refreshes overlap leave the transport on the credential committed last.
 * Each refresh reads the demand from the panel's real configuration and publishes through the real service runtime
 * owner, as `ServiceHaLinks.refreshPanelAssistantTransport` does.
 */
class TransportDemandAcrossOverlappingChangesTest {
    private val config = Config(fakePreferences(mapOf(
        "ha_url" to "https://ha.example", "ha_refresh_token" to "account-a", "ha_client_id" to "https://client.example/",
    )).instance)
    private val identity = PanelAssistantHelloIdentity(did = "00112233445566778899aabbccddeeff", appVersion = "1", appVersionCode = 1)
    private val owner = ServiceRuntimeOwner(Unit, "transport-demand-test")
    private val published = Collections.synchronizedList(mutableListOf<String?>())

    /** Pauses the first refresh after it read the demand, before it publishes. */
    private val firstRead = CountDownLatch(1)
    private val releaseFirst = CountDownLatch(1)
    @Volatile private var pauseNextRead = false

    private val refresh = LatestReadPublication({
        config.panelAssistantTransportDemand(identity).also {
            if (pauseNextRead) {
                pauseNextRead = false
                firstRead.countDown()
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
            }
        }
    }) { publish -> owner.runIfRunning { publish() } }

    private fun publish(demand: PanelAssistantTransportDemand?) { published += demand?.credential?.refreshToken }

    private fun commitAccount(token: String) = assertTrue(config.durableCommit { putString("ha_refresh_token", token) })

    private fun running() = assertTrue(owner.start {}.get(5, TimeUnit.SECONDS))

    @After fun stop() {
        releaseFirst.countDown()
        owner.shutdown(2_000) {}
    }

    @Test fun anOlderReadThatPublishesLastDoesNotReplaceTheNewerAccount() {
        running()
        // The cutover's refresh reads account A and pauses before publishing.
        pauseNextRead = true
        val cutover = thread { refresh.refresh(::publish) }
        assertTrue(firstRead.await(5, TimeUnit.SECONDS))
        // A Configure save commits account B, and its refresh publishes.
        commitAccount("account-b")
        refresh.refresh(::publish)
        releaseFirst.countDown()
        cutover.join(5_000)
        assertEquals("the transport ends on the account committed last", "account-b", published.last())
    }

    @Test fun controlRefreshesThatPublishInReadOrderEndOnTheNewerAccount() {
        running()
        refresh.refresh(::publish)
        commitAccount("account-b")
        refresh.refresh(::publish)
        assertEquals(listOf<String?>("account-a", "account-b"), published.toList())
    }

    @Test fun controlNothingIsPublishedBeforeTheServiceRuns() {
        refresh.refresh(::publish)
        assertEquals(emptyList<String?>(), published.toList())
    }
}
