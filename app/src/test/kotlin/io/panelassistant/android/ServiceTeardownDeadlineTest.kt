package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.util.ServiceRuntimeOwner
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A real mDNS responder takes seconds to retire, because JmDNS waits for its goodbye announcements.
 * The service stop must not spend its main-thread deadline on that wait, and the goodbye must still
 * reach the network.
 */
class ServiceTeardownDeadlineTest {
    @get:Rule val quick = QuickMdnsResponders()

    @Test fun aRetiringMdnsResponderDoesNotHoldTheServiceStopPastItsDeadline() {
        val browser = JmDNS.create(InetAddress.getByName(LOOPBACK), "teardown-test-browser")
        val seen = CountDownLatch(1)
        val removed = CountDownLatch(1)
        browser.addServiceListener(Config.MDNS_SERVICE_TYPE, object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                if (event.name == PANEL) seen.countDown()
            }
            override fun serviceRemoved(event: ServiceEvent) {
                if (event.name == PANEL) removed.countDown()
            }
            override fun serviceResolved(event: ServiceEvent) = Unit
        })
        val retiring = CountDownLatch(1)
        val allowGoodbye = java.util.concurrent.CompletableFuture<Unit>()
        val released = CountDownLatch(1)
        val locksHeld = AtomicInteger()
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = Config(fakePreferences().instance),
            runtimePanelId = PANEL,
            runtimeFriendlyName = "Teardown Test Panel",
            runtimeHttpPort = 8888,
            acquireMulticastLock = {
                locksHeld.incrementAndGet()
                val release: () -> Unit = {
                    locksHeld.decrementAndGet()
                    released.countDown()
                }
                release
            },
            createDns = { address, name ->
                object : MdnsSendRetryDns(address, name) {
                    override fun unregisterAllServices() {
                        retiring.countDown()
                        allowGoodbye.orTimeout(20, TimeUnit.SECONDS).join()
                        super.unregisterAllServices()
                    }
                }
            },
            discoveryId = { "teardown-test-did" },
        )
        try {
            advertiser.start(LOOPBACK)
            assertTrue("the browser never saw the advertisement", seen.await(10, TimeUnit.SECONDS))
            val service = PaneldService()
            fenceProcessExit(service)
            val runtime = installRuntime(service, idleCore(), idleCommands(), advertiser)

            try {
                service.onDestroy()
            } catch (_: NullPointerException) {
                // The JVM stub has no Application, so the application-state flush that follows a timely
                // runtime stop cannot run here. On an overrun it is skipped, and nothing throws.
            }

            // onDestroy may exhaust its main-thread budget under load. Join the shutdown it
            // already queued while the responder still cannot send its goodbye.
            assertTrue("responder retirement never started", retiring.await(10, TimeUnit.SECONDS))
            assertTrue("runtime shutdown waited for the responder", runtime.shutdown(5_000) {
                error("onDestroy did not queue shutdown")
            })
            assertTrue("service stop blocked until goodbye timed out", allowGoodbye.complete(Unit))
            assertTrue("the goodbye must still reach the network", removed.await(15, TimeUnit.SECONDS))
            assertTrue("responder did not release its lock", released.await(10, TimeUnit.SECONDS))
            assertEquals("the retired responder must release its multicast lock", 0, locksHeld.get())
        } finally {
            allowGoodbye.complete(Unit)
            advertiser.stop()
            browser.close()
        }
    }

    /** A state core with nothing registered: its stop drains at once. */
    private fun idleCore(): PanelStateCore = allocate(PanelStateCore::class.java).also { core ->
        setOn(core, "lifecycle", io.panelassistant.android.util.RetirableMutationGate())
        setOn(core, "converger", io.panelassistant.android.state.StateConverger())
    }

    /** A command dispatcher with nothing queued: its stop drains at once. */
    private fun idleCommands(): PanelCommandDispatcher = allocate(PanelCommandDispatcher::class.java).also { commands ->
        val zigbee = ZigbeeActuationCoordinator()
        setOn(commands, "lifecycle", io.panelassistant.android.util.RetirableMutationGate())
        setOn(commands, "zigbeeActuation", zigbee)
        setOn(commands, "zigbeeLease", zigbee.activate())
        setOn(commands, "queue", CommandQueue())
        setOn(commands, "operations", ManageOperations(ManageTable()))
        setOn(commands, "zigbeeWorker", io.panelassistant.android.util.LatestDispatcher.singleSlot<Boolean>("teardown-test-zigbee", consume = {}))
    }

    private fun setOn(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun installRuntime(
        service: PaneldService,
        core: PanelStateCore,
        commands: PanelCommandDispatcher,
        mdns: MdnsAdvertiser,
    ): ServiceRuntimeOwner<Any> {
        val type = Class.forName("${PaneldService::class.java.name}\$NetworkRuntime")
        val pair = type.declaredConstructors.single().apply { isAccessible = true }.newInstance(core, commands, mdns)
        val owner = ServiceRuntimeOwner<Any>(pair, "test-runtime-lane")
        assertTrue(owner.start { }.get(5, TimeUnit.SECONDS))
        setField(service, "runtime", owner)
        return owner
    }

    /**
     * The asynchronous finalizer ends in `exitProcess` on an incomplete teardown. Claiming the one
     * recovery slot first makes every later boundary run return before it, so the test JVM survives.
     */
    private fun fenceProcessExit(service: PaneldService) {
        val boundary = field(service, "teardownBoundary") as ServiceTeardownBoundary
        assertTrue(boundary.recordCompletionAndClaimRecovery(false))
    }

    private fun field(service: PaneldService, name: String): Any? =
        PaneldService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(service)

    private fun setField(service: PaneldService, name: String, value: Any?) {
        PaneldService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocate(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, type) as T
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        /** Per-JVM suffix: concurrent debug and release test JVMs share the loopback multicast group. */
        val PANEL = "teardown-test-panel-${ProcessHandle.current().pid()}"
    }
}
