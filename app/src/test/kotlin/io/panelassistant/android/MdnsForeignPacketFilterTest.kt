package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.MdnsResponderTestSupport.RUN
import io.panelassistant.android.MdnsResponderTestSupport.browse
import io.panelassistant.android.MdnsResponderTestSupport.readOnlyPreferences
import io.panelassistant.android.util.MonotonicDeadline
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.jmdns.impl.ServiceInfoImpl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Other devices' service traffic never reaches JmDNS; everything the app answers or browses still does. */
class MdnsForeignPacketFilterTest {
    @get:Rule val quick = QuickMdnsResponders()

    @Test fun advertiserIgnoresForeignServicesButStillAnswersAndFindsHomeAssistant() {
        val panel = "filter_test_panel_$RUN"
        lateinit var dns: MdnsSendRetryDns
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = Config(readOnlyPreferences()),
            runtimePanelId = panel,
            runtimeFriendlyName = "Filter Test Panel",
            runtimeHttpPort = 8888,
            acquireMulticastLock = { {} },
            discoveryId = { "filter-test-did" },
            createDns = { address, name -> MdnsSendRetryDns(address, name).also { dns = it } },
        )
        val other = JmDNS.create(InetAddress.getByName(OTHER), "other-device-$RUN")
        val listener = JmDNS.create(InetAddress.getByName(OTHER), "other-listener-$RUN")
        try {
            advertiser.start(OWN)

            val lamp = ServiceInfo.create(FOREIGN_TYPE, "lamp-$RUN", 9, "") as ServiceInfoImpl
            other.registerService(lamp)
            assertTrue("the foreign service was never on the wire", waitFor {
                listener.list(FOREIGN_TYPE, 1_500).any { it.name == "lamp-$RUN" }
            })
            // JmDNS announces services in the same state together; one packet with both would rightly be kept.
            assertTrue("the foreign service never finished announcing", waitFor { lamp.isAnnounced })
            val url = "http://home-$RUN.local:8123"
            other.registerService(ServiceInfo.create(HA_TYPE, "home-$RUN", 8123, 0, 0, mapOf("internal_url" to url)))
            var home: ServiceInfo? = null
            assertTrue("Home Assistant was never found", waitFor {
                home = dns.list(HA_TYPE, 1_500).firstOrNull { it.name == "home-$RUN" }
                home != null
            })
            assertEquals(url, home!!.getPropertyString("internal_url"))
            assertEquals(listOf(OTHER), home!!.inetAddresses.map { it.hostAddress })

            assertFalse("a foreign service was decoded and kept", FOREIGN_TYPE in dns.serviceTypes.keys)
            assertNotNull("the panel is no longer discoverable", browse(listener, panel))
        } finally {
            advertiser.stop()
            listOf(other, listener).forEach { runCatching { it.close() } }
        }
    }

    @Test fun onlyServicePacketsThatNameNothingOfOursAreSkipped() {
        val own = "test_panel".toByteArray()
        fun matters(name: String) = mdnsQuery(name).let { mdnsPacketMatters(it, it.size, own) }

        listOf(
            Config.MDNS_SERVICE_TYPE,
            "TEST_PANEL._http._tcp.local.",
            "adb-SERIAL._adb._tcp.local.",
            "Home._home-assistant._tcp.local.",
            "_services._dns-sd._udp.local.",
            "10.2.0.192.in-addr.arpa.",
            "homeassistant.local.",
        ).forEach { assertTrue(it, matters(it)) }
        listOf("_googlecast._tcp.local.", "Lamp._hap._tcp.local.", "_sleep-proxy._udp.local.")
            .forEach { assertFalse(it, matters(it)) }

        val foreign = mdnsQuery("_googlecast._tcp.local.")
        val reusedBuffer = foreign + mdnsQuery(Config.MDNS_SERVICE_TYPE)
        assertFalse("bytes past the packet's length were read", mdnsPacketMatters(reusedBuffer, foreign.size, own))
    }

    @Test fun receiveSkipsAForeignPacketAndDeliversTheNextOneWhole() {
        val foreign = mdnsQuery("_hap._tcp.local.")
        val wanted = mdnsQuery("some-longer-instance-name.${Config.MDNS_SERVICE_TYPE}")
        MulticastSocket(InetSocketAddress(OWN, 0)).use { source ->
            source.soTimeout = 5_000
            DatagramSocket().use { sender ->
                listOf(foreign, wanted).forEach { sender.send(DatagramPacket(it, it.size, source.localSocketAddress)) }
            }
            val packet = DatagramPacket(ByteArray(1_500), 1_500)
            FilteredMdnsSocket(source, "test_panel").receive(packet)
            assertArrayEquals(wanted, packet.data.copyOf(packet.length))
        }
    }

    private fun waitFor(condition: () -> Boolean): Boolean {
        val deadline = MonotonicDeadline(10_000)
        while (deadline.remainingMs() > 0) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private companion object {
        const val HA_TYPE = "_home-assistant._tcp.local."
        // Per-JVM type and addresses: test JVMs and real devices can share the loopback multicast group.
        val FOREIGN_TYPE = "_f$RUN._tcp.local."
        val OWN = "127.${1 + RUN % 250}.${RUN / 250 % 250}.7"
        val OTHER = "127.${1 + RUN % 250}.${RUN / 250 % 250}.8"
    }
}
