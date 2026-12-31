package io.panelassistant.android

import java.util.TimerTask
import javax.jmdns.impl.DNSTaskStarter.DNSTaskStarterImpl
import javax.jmdns.impl.DNSTaskStarter.DNSTaskStarterImpl.StarterTimer
import javax.jmdns.impl.DNSTaskStarter.Factory
import org.junit.rules.ExternalResource

/**
 * JmDNS waits a second between the announcements that open a responder and between the goodbyes that close one, so each
 * responder costs a test several seconds. Under this rule it waits a tenth of that; every other time stays the library's own.
 */
class QuickMdnsResponders : ExternalResource() {
    override fun before() = Factory.setClassDelegate { dns ->
        DNSTaskStarterImpl(dns).also { starter ->
            val field = DNSTaskStarterImpl::class.java.getDeclaredField("_stateTimer").apply { isAccessible = true }
            (field.get(starter) as StarterTimer).cancel()
            field.set(starter, object : StarterTimer("JmDNS(${dns.name}).State.Timer", true) {
                override fun schedule(task: TimerTask, delay: Long, period: Long) =
                    if (period == SECOND) super.schedule(task, delay / 10, period / 10) else super.schedule(task, delay, period)
            })
        }
    }

    override fun after() = Factory.setClassDelegate(null)

    private companion object { const val SECOND = 1_000L }
}
