package io.panelassistant.android

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsableIpv4Test {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test
    fun linkLocalFirstDoesNotHideUsableAddress() {
        val list = listOf(ip("127.0.0.1"), ip("169.254.10.20"), ip("192.168.1.50"))
        assertEquals("192.168.1.50", defaultNetworkIpv4(list))
    }

    @Test
    fun onlyLoopbackAndLinkLocalYieldsNone() {
        val list = listOf(ip("127.0.0.1"), ip("169.254.10.20"))
        assertNull(defaultNetworkIpv4(list))
    }
}
