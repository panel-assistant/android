package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.MdnsResponderTestSupport.LOOPBACK
import io.panelassistant.android.MdnsResponderTestSupport.RUN
import io.panelassistant.android.MdnsResponderTestSupport.browse
import java.net.InetAddress
import javax.jmdns.JmDNS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

/** One TXT entry holds 255 bytes; JmDNS answers a longer one by publishing no entries at all. */
class MdnsLongPanelNameResponderTest {
    @get:Rule val quick = QuickMdnsResponders()

    @Test fun aLongNameIsShortenedAndEveryOtherKeyStillArrives() {
        val panel = "long-name-test-panel-$RUN"
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = Config(MdnsResponderTestSupport.readOnlyPreferences()),
            runtimePanelId = panel,
            runtimeFriendlyName = "xx" + "客".repeat(100),
            runtimeHttpPort = 8888,
            acquireMulticastLock = { {} },
            discoveryId = { "long-name-test-did" },
        )
        try {
            advertiser.start(LOOPBACK)
            val service = JmDNS.create(InetAddress.getByName(LOOPBACK), "long-name-browser").use { browse(it, panel) }
            assertNotNull("no advertisement with its keys ever arrived", service)
            assertEquals("long-name-test-did", service!!.getPropertyString("did"))
            // "name=" takes 5 of the 255 bytes and each character takes 3: 82 fit whole.
            assertEquals("xx" + "客".repeat(82), service.getPropertyString("name"))
        } finally {
            advertiser.stop()
        }
    }
}
