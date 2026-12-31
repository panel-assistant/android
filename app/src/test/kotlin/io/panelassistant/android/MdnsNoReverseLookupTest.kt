package io.panelassistant.android

import io.panelassistant.android.MdnsResponderTestSupport.RUN
import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

/** A DNS server that ignores reverse lookups must not hold up opening the panel's responder. */
class MdnsNoReverseLookupTest {
    @Test fun openingAResponderNeverLooksUpTheNameOfItsAddress() {
        val ip = "127.${1 + RUN % 250}.${RUN / 250 % 250}.31"
        val address = InetAddress.getByName(ip)
        assertEquals("the address handed over still has a name to look up", "$ip/$ip", withoutReverseLookup(address).toString())
        MdnsSendRetryDns(address, "no-lookup-panel").use { dns ->
            // InetAddress remembers a lookup's answer, or the address itself when there is none, before the slash.
            assertEquals("/$ip", address.toString())
            assertEquals("no-lookup-panel.local.", dns.hostName)
            assertEquals(ip, dns.inetAddress.hostAddress)
        }
    }

    @Test fun aLinkLocalAddressKeepsItsInterface() {
        val bytes = InetAddress.getByName("fe80::1").address
        val scoped = withoutReverseLookup(Inet6Address.getByAddress(null, bytes, 3)) as Inet6Address
        assertEquals(3, scoped.scopeId)
        assertEquals("fe80:0:0:0:0:0:0:1%3", scoped.hostAddress)
        assertEquals("2001:db8:0:0:0:0:0:1", withoutReverseLookup(InetAddress.getByName("2001:db8::1")).hostAddress)
    }
}
