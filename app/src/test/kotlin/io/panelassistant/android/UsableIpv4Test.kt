package io.panelassistant.android

import io.panelassistant.android.util.firstUsableIpv4
import io.panelassistant.android.util.localIpv4
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsableIpv4Test {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun linkLocalFirstDoesNotHideUsableAddress() {
        val list = listOf(ip("127.0.0.1"), ip("169.254.10.20"), ip("192.0.2.50"))
        assertEquals("192.0.2.50", firstUsableIpv4(list))
        assertEquals("192.0.2.50", defaultNetworkIpv4(list))
    }

    @Test
    fun onlyLoopbackAndLinkLocalYieldsNone() {
        val list = listOf(ip("127.0.0.1"), ip("169.254.10.20"))
        assertNull(firstUsableIpv4(list))
        assertNull(defaultNetworkIpv4(list))
    }

    private fun interfaces(vararg groups: () -> List<InetAddress>) =
        { groups.asSequence().map { group -> { group().iterator() } } }

    @Test
    fun localIpv4SkipsLoopbackLinkLocalAndIpv6() {
        val found = localIpv4(
            interfaces(
                { listOf(ip("127.0.0.1"), ip("fe80::1")) },
                { listOf(ip("169.254.10.20")) },
                { listOf(ip("192.0.2.50")) },
            ),
        )
        assertEquals("192.0.2.50", found)
        assertNull(localIpv4(interfaces({ listOf(ip("127.0.0.1"), ip("169.254.10.20"), ip("fe80::1")) })))
    }

    @Test
    fun localIpv4KeepsAMatchWhenALaterInterfaceFails() {
        val found = localIpv4(
            interfaces({ listOf(ip("192.0.2.50")) }, { throw java.net.SocketException("gone") }),
        )
        assertEquals("192.0.2.50", found)
    }

    @Test
    fun defaultNetworkIpv4SkipsFe80() {
        assertEquals("198.51.100.5", defaultNetworkIpv4(listOf(ip("fe80::1"), ip("169.254.1.1"), ip("198.51.100.5"))))
    }
}
