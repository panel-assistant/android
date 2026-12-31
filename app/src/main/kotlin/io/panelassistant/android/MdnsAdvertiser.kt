package io.panelassistant.android

import android.content.Context
import android.net.wifi.WifiManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import io.panelassistant.android.util.InstallPresentation
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.RetirableMutationGate
import io.panelassistant.android.util.interruptAndJoin
import io.panelassistant.android.util.localIpv4
import io.panelassistant.android.util.localIpv6
import io.panelassistant.android.util.shutdownNowAndAwait
import io.panelassistant.android.util.submit
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import javax.jmdns.impl.DNSOutgoing
import javax.jmdns.impl.DNSTaskStarter
import javax.jmdns.impl.JmDNSImpl

private const val HA_SERVICE_TYPE = "_home-assistant._tcp.local."

// A type this app starts browsing must be added here, or its answers are dropped unread.
private val WANTED_SERVICES =
    listOf(Config.MDNS_SERVICE_TYPE, OwnAdbSerial.SERVICE_TYPE, HA_SERVICE_TYPE, "_dns-sd._udp.local.")
        .map { it.substringBefore('.').toByteArray() }
private val SERVICE_PROTOCOLS = listOf("_tcp", "_udp").map { it.toByteArray() }

/**
 * Whether JmDNS needs to see this packet: it names a service this app uses or [ownName], or it names no
 * service at all (address answers). DNS compression only points back into the same packet, so every label
 * is present as plain bytes.
 */
internal fun mdnsPacketMatters(data: ByteArray, length: Int, ownName: ByteArray): Boolean =
    SERVICE_PROTOCOLS.none { containsAscii(data, length, it) } ||
        WANTED_SERVICES.any { containsAscii(data, length, it) } ||
        containsAscii(data, length, ownName)

// Setting bit 0x20 ignores ASCII case. The few other bytes it confuses can only keep a packet, never drop one.
private fun containsAscii(data: ByteArray, length: Int, needle: ByteArray): Boolean {
    for (start in 0..length - needle.size) {
        var matched = 0
        while (matched < needle.size &&
            (data[start + matched].toInt() or 0x20) == (needle[matched].toInt() or 0x20)
        ) matched++
        if (matched == needle.size) return true
    }
    return false
}

/** Receives from [source] but skips other devices' service traffic, which JmDNS would decode and cache. */
internal class FilteredMdnsSocket(val source: MulticastSocket, ownName: String) : MulticastSocket(null) {
    private val ownNameBytes = ownName.toByteArray()

    init {
        close() // Only [source] is used; release this object's own descriptor.
    }

    override fun receive(packet: DatagramPacket) {
        while (true) {
            source.receive(packet)
            if (mdnsPacketMatters(packet.data, packet.length, ownNameBytes)) return
            packet.length = packet.data.size // As JmDNS does before each receive: offer the whole buffer again.
        }
    }
}

/**
 * [address] carrying its own text as its host name. JmDNS asks every address for its host name, even when it is
 * given the name to use, and a DNS server that ignores reverse lookups would hold up the responder for 10 s or more.
 */
internal fun withoutReverseLookup(address: InetAddress): InetAddress =
    if (address is Inet6Address) {
        // A link-local address reaches the network only through its interface's scope; -1 is "no scope".
        Inet6Address.getByAddress(address.hostAddress, address.address, address.scopeId.takeIf { it > 0 } ?: -1)
    } else {
        InetAddress.getByAddress(address.hostAddress, address.address)
    }

internal open class MdnsSendRetryDns(address: InetAddress, name: String) :
    JmDNSImpl(withoutReverseLookup(address), name) {
    // JmDNS starts its listener thread inside the super constructor, so getSocket() can run before this
    // class's initialisers, and an exception there ends the app. Keep this field without an initialiser.
    private lateinit var filtered: FilteredMdnsSocket

    // Only the listener's receive uses this. JmDNS opens a new socket when it recovers.
    override fun getSocket(): MulticastSocket? {
        val source = super.getSocket() ?: return null
        if (!::filtered.isInitialized || filtered.source !== source) filtered = FilteredMdnsSocket(source, name)
        return filtered
    }

    protected open fun sendPacket(outgoing: DNSOutgoing) = super.send(outgoing)

    // JmDNS closes its whole responder if one response send throws. Android has returned a single
    // sendto EPERM on live panels; retry that packet once before allowing JmDNS's normal failure path.
    override fun send(outgoing: DNSOutgoing) {
        try {
            sendPacket(outgoing)
        } catch (failure: IOException) {
            var cause: Throwable? = failure
            var permissionDenied = false
            while (cause != null) {
                if ((cause is ErrnoException && cause.errno == OsConstants.EPERM) ||
                    (cause is SocketException && cause.message?.startsWith("sendto failed: EPERM") == true)
                ) {
                    permissionDenied = true
                    break
                }
                cause = cause.cause
            }
            if (!permissionDenied) throw failure
            sendPacket(outgoing)
        }
    }
}

/**
 * Advertises `_ha-paneld._tcp.local.` via JmDNS so HA's zeroconf discovery can auto-pair the
 * panel. JmDNS is used in preference to Android's NsdManager because NsdManager's TXT-record
 * handling is unreliable across the API 26→30 range the fleet spans. A WifiManager.MulticastLock
 * is held for the lifetime of the advertisement (panels otherwise drop multicast in doze).
 */
class MdnsAdvertiser(
    private val context: Context,
    private val config: Config,
    private val runtimePanelId: String = config.panelId,
    private val runtimeFriendlyName: String = config.friendlyName,
    private val runtimeHttpPort: Int? = null,
    // Acquires the Wi-Fi multicast lock and returns its release. Injectable so the responder can run
    // on a JVM, where there is no WifiManager.
    private val acquireMulticastLock: () -> () -> Unit = { acquireWifiMulticastLock(context) },
    private val discoveryId: () -> String? = { panelAssistantDiscoveryId(config.deviceUid) },
    // The production cadence is fixed; a shorter interval lets the real responder recovery run in a JVM test.
    private val refreshIntervalMs: Long = REFRESH_MS,
    private val createDns: (InetAddress, String) -> JmDNS = ::MdnsSendRetryDns,
    // The production retry delays are fixed; shorter ones let a JVM test reach a later attempt and exhaustion.
    recoveryBackoffMs: LongArray = MdnsLivenessPolicy.BACKOFF_MS,
) {
    // The serial learned from this panel's own adbd announcement; the health line reads the same holder.
    private val ownAdbSerial = OwnAdbSerial.shared
    private val ownerGate = RetirableMutationGate()
    private var jmdns: JmDNS? = null
    private var lock: (() -> Unit)? = null
    @Volatile private var browsing = false
    @Volatile private var refreshThread: Thread? = null
    @Volatile private var resolver: ThreadPoolExecutor? = null
    private val browseGeneration = AtomicLong()
    private val retirement = AtomicReference<CompletableFuture<Boolean>?>()
    // The LAN address JmDNS is actually bound to. A panel's IPv4 arrives asynchronously (DHCP) and can
    // change later, so [start] compares this against the live address before keeping an advertisement.
    @Volatile private var boundIp: String? = null
    // The latest address explicitly supplied by the default-network owner. Recovery may recreate only
    // this topology; process-wide interface enumeration is never authoritative on multi-homed panels.
    private val topology = MdnsTopology()
    @Volatile private var advertisedInstanceName: String? = null
    // A dual-stack panel's IPv6 responder. JmDNS answers only its bound address's family, so this second
    // instance carries the AAAA record. It only answers: the primary alone browses for its own adbd and carries
    // the liveness probe, so a dual-stack panel's IPv4 advertisement behaves exactly as an IPv4-only one.
    @Volatile private var secondaryDns: JmDNS? = null
    @Volatile private var secondaryBoundIp: String? = null
    private var advertisedPort: Int? = null
    private var advertisedProps: Map<String, String>? = null
    private val liveness = MdnsLivenessPolicy(backoffMs = recoveryBackoffMs)
    private data class RecoveryRequest(
        val dns: JmDNS?,
        val generation: Long,
        val epoch: Long,
        val boundIp: String,
        val reason: String,
        val reservation: MdnsRecoveryReservation,
    )
    private val recoveryScheduler = LatestScheduledTask("ha-paneld-mdns-recovery")

    private fun newResolver() = ThreadPoolExecutor(
        RESOLVE_WORKERS, RESOLVE_WORKERS, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(RESOLVE_QUEUE),
        { task -> Thread(task, "mdns-resolve").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private fun JmDNS?.isStopped(): Boolean = (this as? JmDNSImpl)?.let {
        it.isCanceling || it.isCanceled || it.isClosing || it.isClosed
    } == true

    // Android's own adbd announces `_adb._tcp` as `adb-<serial>`. Every panel on the link answers, so only
    // a service resolved to an address this advertiser is bound to is ours. The primary alone browses it.
    private val adbListener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            val dns = event.dns.takeIf { it === jmdns } ?: return
            val type = event.type
            val name = event.name
            val executor = resolver ?: return
            try {
                executor.execute {
                    runCatching { dns.getServiceInfo(type, name, RESOLVE_MS) }.getOrNull()?.let { learnAdbSerial(it, dns) }
                }
            } catch (_: RejectedExecutionException) {
                Log.w(TAG, "mDNS resolve queue saturated; dropping $name")
            }
        }

        override fun serviceResolved(event: ServiceEvent) {
            event.info?.let { learnAdbSerial(it, event.dns) }
        }

        override fun serviceRemoved(event: ServiceEvent) {
            if (browsing && jmdns === event.dns) ownAdbSerial.forget(event.name)
        }
    }

    private fun learnAdbSerial(info: ServiceInfo, expectedDns: JmDNS) {
        if (!browsing || jmdns !== expectedDns) return
        val own = listOfNotNull(boundIp, secondaryBoundIp).mapNotNull {
            runCatching { InetAddress.getByName(it.substringBefore('%')).address }.getOrNull()
        }
        val resolved = info.inetAddresses.orEmpty().map { it.address }
        if (resolved.none { address -> own.any { it.contentEquals(address) } }) return
        ownAdbSerial.learn(info.name ?: return)
    }

    /**
     * Blocking network setup — call off the main thread.
     *
     * Safe to call after network changes: an already healthy advertisement is left alone, while a
     * changed LAN address is rebound. Silent responder stalls are handled separately by the bounded
     * liveness supervisor; network changes still reset that circuit because they start a fresh topology.
     */
    fun start(lanIp: String?, secondaryIp: String? = null) {
        val request = topology.request(lanIp, secondaryIp)
        if (request.changed) {
            cancelRecovery()
            liveness.onStarted(true)
        }
        start(lanIp, resetLivenessBudget = request.changed, expectedEpoch = request.epoch)
    }

    /** Bootstrap before ConnectivityManager has delivered the first authoritative default-network address. */
    fun start() {
        val current = topology.snapshot()
        if (current.lanIp == null) start(localIpv4() ?: localIpv6()) else ensureStarted()
    }

    /** Retry creation for the already-authoritative topology without enumerating another interface. */
    fun ensureStarted() {
        val current = topology.snapshot()
        start(current.lanIp, resetLivenessBudget = false, expectedEpoch = current.epoch)
    }

    private fun start(lanIp: String?, resetLivenessBudget: Boolean, expectedEpoch: Long): Boolean =
        ownerGate.runIfOpen(false) start@{
            if (!topology.matches(expectedEpoch, lanIp)) return@start false
            val secondaryIp = topology.snapshot().secondaryIp
            if (lanIp == null) {
                // ha-paneld can start before DHCP completes. Advertising loopback is worse than waiting:
                // peers cannot reach it and JmDNS joins multicast on `lo`, not the LAN interface.
                if (jmdns != null || lock != null) stopResources(MonotonicDeadline(OWNER_STOP_MS))
                Log.i(TAG, "mDNS advertise deferred — no LAN address yet")
                return@start false
            }
            if (jmdns != null || lock != null) {
                if (!mdnsRebindRequired(boundIp, lanIp, browsing) && advertisedPort == (runtimeHttpPort ?: config.httpPort)) {
                    if (resetLivenessBudget) liveness.onStarted(true)
                    reconcileSecondary(secondaryIp)
                    return@start true
                }
                // A scheduled retry owns an undrained teardown for this topology (a changed one resets it), including
                // one that closed the responder but could not release the multicast lock. A duplicate callback
                // leaves the teardown to it rather than tearing down early.
                if (!browsing && liveness.hasPendingRecovery()) return@start false
                Log.i(TAG, "mDNS address changed or advertiser stopped (bound=$boundIp lan=$lanIp); rebinding")
                if (!stopResources(MonotonicDeadline(OWNER_STOP_MS))) {
                    // A teardown that could not drain still owns its socket: never stack a second responder on
                    // top of it. No further network event may come, so this topology retries through the
                    // bounded recovery circuit once the old work (a resolve, at most RESOLVE_MS) has drained.
                    liveness.observeTerminalFailure(
                        monotonicMs(), "responder teardown did not drain", MdnsReasonCode.TEARDOWN_FAILED,
                    )?.let { submitRecovery(jmdns, "responder teardown did not drain", it) }
                    return@start false
                }
            }
            if (resolver?.isShutdown != false) resolver = newResolver()
            try {
                lock = acquireMulticastLock()
                val addr = InetAddress.getByName(lanIp)
                val dns = createDns(addr, runtimePanelId)
                dns.setDelegate { failedDns, _ ->
                    requestRecovery(
                        failedDns,
                        "JmDNS could not recover its multicast socket",
                        MdnsReasonCode.MULTICAST_SOCKET_FAILED,
                        terminal = true,
                    )
                }
                val generationProbeToken = UUID.randomUUID().toString()
                val props = buildMap {
                    put("ver", appVersion())
                    put("caps", "tts")
                    put("path", "/play")
                    // Friendly name so Panel Assistant's discovery can label this panel (falls back to the
                    // instance name = panel_id). Additive TXT key.
                    put("name", utf8Prefix(runtimeFriendlyName.ifBlank { runtimePanelId }, MAX_TXT_ENTRY_BYTES - "name=".length))
                    put("probe", generationProbeToken)
                    // A stable token lets Panel Assistant distinguish the mutable mDNS instance/name from
                    // a panel identity without advertising Settings.Secure.ANDROID_ID on the LAN.
                    discoveryId()?.let { put("did", it) }
                    // The serial heard from this panel's own adbd before this registration. One learned later
                    // reaches the health line at once and this record at the next registration: replacing a
                    // registered record's text (ServiceInfo.setText) stopped JmDNS answering for it on a Portal.
                    ownAdbSerial.current?.let { put("adb", it) }
                }
                val info = ServiceInfo.create(
                    Config.MDNS_SERVICE_TYPE,
                    runtimePanelId,
                    runtimeHttpPort ?: config.httpPort,
                    0,
                    0,
                    props,
                )
                jmdns = dns
                boundIp = lanIp
                dns.registerService(info)
                // JmDNS may rename a colliding instance during registration; monitor the actual name.
                advertisedInstanceName = info.name ?: runtimePanelId
                advertisedPort = info.port
                advertisedProps = props
                reconcileSecondary(secondaryIp)
                // The header switcher's roster comes from Panel Assistant; this panel browses only for
                // its own adbd's announcement.
                browsing = true
                runCatching { dns.addServiceListener(OwnAdbSerial.SERVICE_TYPE, adbListener) }
                // Periodic supervision: the on-wire self-probe and the IPv6 responder's rebind.
                val generation = browseGeneration.incrementAndGet()
                lateinit var worker: Thread
                worker = Thread {
                    var secondaryRetryAfterMs = 0L
                    while (mdnsRunCurrent(browseGeneration, generation, browsing, jmdns === dns)) {
                        try { Thread.sleep(refreshIntervalMs) } catch (e: InterruptedException) { break }
                        if (!mdnsRunCurrent(browseGeneration, generation, browsing, jmdns === dns)) break
                        when (probeMdnsService(
                                lanIp, advertisedInstanceName ?: runtimePanelId,
                                Config.MDNS_SERVICE_TYPE, generationProbeToken,
                            )
                        ) {
                            MdnsProbeResult.VISIBLE -> liveness.observeSelf(true, monotonicMs())
                            MdnsProbeResult.MISSING -> {
                                liveness.observeSelf(false, monotonicMs())?.let { reservation ->
                                    submitRecovery(
                                        dns,
                                        "own advertisement absent from $DEAD_SWEEPS consecutive on-wire probes",
                                        reservation,
                                    )
                                }
                            }
                            MdnsProbeResult.UNAVAILABLE -> Unit
                            MdnsProbeResult.INCONCLUSIVE -> Unit
                        }
                        val current = topology.snapshot()
                        val observedSecondary = secondaryDns
                        if (current.secondaryIp != null &&
                            (observedSecondary == null || observedSecondary.isStopped()) &&
                            monotonicMs() >= secondaryRetryAfterMs
                        ) {
                            val primaryHealthy = {
                                liveness.snapshot().let {
                                    it.state == MdnsLivenessState.HEALTHY && it.consecutiveMisses == 0
                                }
                            }
                            if (recoveryScheduler.scheduleIf(
                                    admitted = {
                                        jmdns === dns && secondaryDns === observedSecondary &&
                                            topology.matches(current.epoch, current.lanIp) &&
                                            topology.snapshot().secondaryIp == current.secondaryIp && primaryHealthy()
                                    },
                                    task = {
                                        ownerGate.runIfOpen(Unit) {
                                            if (jmdns === dns && secondaryDns === observedSecondary &&
                                                topology.matches(current.epoch, current.lanIp) &&
                                                topology.snapshot().secondaryIp == current.secondaryIp && primaryHealthy()) {
                                                Log.w(TAG, "mDNS secondary responder stopped; rebinding")
                                                reconcileSecondary(current.secondaryIp)
                                            }
                                        }
                                    },
                                    delayMs = 0L,
                                )) secondaryRetryAfterMs = saturatingAdd(monotonicMs(), 10_000L)
                        }
                    }
                    if (refreshThread === worker) refreshThread = null
                }.apply { isDaemon = true; name = "mdns-self-probe" }
                refreshThread = worker
                worker.start()
                liveness.onStarted(resetLivenessBudget)
                Log.i(TAG, "advertising ${Config.MDNS_SERVICE_TYPE} as $runtimePanelId @ $addr:${runtimeHttpPort ?: config.httpPort}")
                true
            } catch (e: Exception) {
                Log.w(TAG, "mDNS advertise failed", e)
                stopResources(MonotonicDeadline(OWNER_STOP_MS))
                false
            }
        }

    /**
     * Bind the dual-stack IPv6 responder to [wanted], or remove it. Runs under [ownerGate] after the
     * primary is registered, and advertises the primary's instance name and TXT record, so both families
     * describe one panel. A failure leaves the primary alone; the next network callback retries.
     */
    private fun reconcileSecondary(wanted: String?) {
        if (secondaryBoundIp == wanted &&
            (wanted == null || (secondaryDns != null && !secondaryDns.isStopped()))
        ) return
        if (!stopSecondary() || wanted == null) return
        val props = advertisedProps ?: return
        try {
            val dns = createDns(InetAddress.getByName(wanted), runtimePanelId)
            secondaryDns = dns
            dns.setDelegate { _, _ -> Log.w(TAG, "mDNS responder at $wanted could not recover its multicast socket") }
            dns.registerService(
                ServiceInfo.create(
                    Config.MDNS_SERVICE_TYPE,
                    advertisedInstanceName ?: runtimePanelId,
                    runtimeHttpPort ?: config.httpPort,
                    0,
                    0,
                    props,
                ),
            )
            secondaryBoundIp = wanted
            Log.i(TAG, "also advertising ${Config.MDNS_SERVICE_TYPE} @ $wanted:${runtimeHttpPort ?: config.httpPort}")
        } catch (e: Exception) {
            Log.w(TAG, "mDNS advertise at $wanted failed", e)
            stopSecondary()
        }
    }

    private fun stopSecondary(): Boolean {
        val dns = secondaryDns
        if (dns != null) {
            runCatching { dns.setDelegate(null) }
            if (runCatching { closeResponder(dns) }.isFailure) return false
        }
        secondaryDns = null
        secondaryBoundIp = null
        return true
    }

    /**
     * Withdraw [dns]'s services, close it and end its timers. JmDNS's close does nothing to a responder that
     * already closed itself or gave up recovering, and any other call on one starts its two timer threads
     * again in a process-wide table, where nothing would end them. Close also does nothing while JmDNS is
     * reopening a failed socket, and the reopened responder would answer for ever, so wait and close that.
     */
    private fun closeResponder(dns: JmDNS) {
        dns.close()
        if (dns !is JmDNSImpl) return
        val reopening = Thread.getAllStackTraces().keys.filter { it.name == "${dns.name}.recover()" }
        var interrupted = false
        try {
            for (worker in reopening) {
                // A cancelled recovery interrupts this thread. Leaving then would lose the responder still open.
                val deadline = MonotonicDeadline(REOPEN_MS)
                while (worker.isAlive && deadline.remainingMs() > 0L) {
                    try { worker.join(deadline.remainingMs().coerceAtLeast(1L)) } catch (_: InterruptedException) { interrupted = true }
                }
                check(!worker.isAlive) { "JmDNS is still reopening its socket" }
                dns.close()
            }
            dns.cancelTimer()
            dns.cancelStateTimer()
            DNSTaskStarter.Factory.getInstance().disposeStarter(dns)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Queue recovery off JmDNS and refresh threads; neither may tear down a responder it owns. */
    private fun requestRecovery(
        dns: JmDNS,
        reason: String,
        reasonCode: MdnsReasonCode,
        terminal: Boolean,
    ) {
        if (dns !== jmdns || !browsing) return
        if (!terminal) return
        liveness.observeTerminalFailure(monotonicMs(), reason, reasonCode)?.let { submitRecovery(dns, reason, it) }
    }

    private fun submitRecovery(
        dns: JmDNS?,
        reason: String,
        reservation: MdnsRecoveryReservation,
        expectedEpoch: Long? = null,
        expectedIp: String? = null,
    ) {
        val currentTopology = topology.snapshot()
        if (expectedEpoch != null &&
            (currentTopology.epoch != expectedEpoch || currentTopology.lanIp != expectedIp)
        ) {
            liveness.cancelPending(reservation.token)
            return
        }
        val ip = currentTopology.lanIp ?: run {
            liveness.cancelPending()
            return
        }
        val request = RecoveryRequest(
            dns, browseGeneration.get(), currentTopology.epoch, ip, reason, reservation,
        )
        if (!recoveryScheduler.scheduleIf(
            admitted = {
                topology.matches(request.epoch, request.boundIp) &&
                    liveness.isCurrent(request.reservation.token)
            },
            task = {
                runCatching { recover(request) }
                    .onFailure { Log.e(TAG, "mDNS recovery worker failed", it) }
            },
            delayMs = reservation.delayMs,
        )) liveness.cancelPending(request.reservation.token)
    }

    /** Full teardown and recreation, serialized with network rebind, reconfigure, stop and retirement. */
    private fun recover(request: RecoveryRequest) {
        if (!liveness.isCurrent(request.reservation.token)) return
        val outcome = runMdnsRecoveryTransaction(
            gate = ownerGate,
            admitted = {
                val currentTopology = topology.snapshot()
                liveness.isCurrent(request.reservation.token) && mdnsRecoveryStillCurrent(
                    request.epoch, currentTopology.epoch, request.boundIp, currentTopology.lanIp,
                    // With no live responder (a teardown closed it but kept the multicast lock) there is no identity to
                    // check: a current retry, from whichever responder reserved it, is the way out.
                    request.generation, browseGeneration.get(), request.dns === jmdns || jmdns == null,
                    responderStopped = !browsing,
                )
            },
            onAdmitted = { Log.w(TAG, "mDNS liveness recovery: ${request.reason}") },
            // Also with no responder: a teardown that closed it but kept the multicast lock is retried here.
            teardown = { stopResources(MonotonicDeadline(OWNER_STOP_MS)) },
            restart = {
                start(request.boundIp, resetLivenessBudget = false, expectedEpoch = request.epoch)
            },
            stillCurrent = {
                topology.matches(request.epoch, request.boundIp) &&
                    liveness.isCurrent(request.reservation.token)
            },
        )
        val failure = when (outcome) {
            MdnsRecoveryOutcome.TEARDOWN_FAILED ->
                "responder teardown did not drain" to MdnsReasonCode.TEARDOWN_FAILED
            MdnsRecoveryOutcome.RESTART_FAILED ->
                "responder recreation failed" to MdnsReasonCode.RECREATION_FAILED
            else -> null
        }
        if (failure != null && topology.matches(request.epoch, request.boundIp)) {
            liveness.recoveryFailed(
                request.reservation.token,
                monotonicMs(),
                failure.first,
                failure.second,
            )?.let { delay ->
                submitRecovery(jmdns, failure.first, delay, request.epoch, request.boundIp)
            }
        } else liveness.recoveryFinished(request.reservation.token)
    }

    /** Stop the current advertisement while still allowing a later network-recovery restart. */
    fun stop() {
        topology.stop()
        cancelRecovery()
        liveness.cancelPending()
        ownerGate.runExclusive { stopResources(MonotonicDeadline(OWNER_STOP_MS)) }
    }

    private fun cancelRecovery() {
        recoveryScheduler.cancel()
    }

    /** Advertiser state for the operator-visible status warning. Never throws. */
    fun health(): MdnsHealth = MdnsHealth(
        advertising = jmdns != null && browsing,
        boundIp = boundIp,
        lanIp = mdnsHealthLanIp(boundIp, topology.snapshot().lanIp, ::localIpv4),
        liveness = liveness.snapshot(),
    )

    /** Host-free, fixed-cardinality projection for `/diag` and the System card. */
    fun statusPublic(): String {
        val health = health()
        val live = health.liveness
        val responder = if (health.advertising) "advertising" else "stopped"
        return "$responder · ${live.state.name.lowercase()} · misses=${live.consecutiveMisses} · " +
            "recoveries=${live.recoveryAttempts} · retry=${live.retryAfterMs}ms"
    }

    /** Permanently close this runtime generation so a late recovery callback cannot resurrect it. */
    internal fun retire(deadline: MonotonicDeadline): CompletableFuture<Boolean> {
        ownerGate.closeAdmission()
        topology.stop()
        cancelRecovery()
        liveness.cancelPending()
        retirement.get()?.let { return it }
        val result = CompletableFuture<Boolean>()
        if (!retirement.compareAndSet(null, result)) return checkNotNull(retirement.get())
        Thread {
            try {
                val recoveryDrained = recoveryScheduler.closeAndJoin(deadline.remainingMs())
                val responderStopped = ownerGate.runExclusive { stopResources(deadline) }
                result.complete(recoveryDrained && responderStopped)
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
            }
        }.apply {
            isDaemon = true
            name = "mdns-retire"
            start()
        }
        return result
    }

    private fun stopResources(deadline: MonotonicDeadline): Boolean {
        var complete = true
        browsing = false
        browseGeneration.incrementAndGet()
        val refresh = refreshThread
        val refreshDrained = refresh.interruptAndJoin(deadline)
        if (refreshDrained) refreshThread = null else complete = false
        val activeResolver = resolver
        val resolverDrained = activeResolver?.shutdownNowAndAwait(deadline) ?: true
        if (resolverDrained) resolver = null else complete = false
        // Do not dismantle JmDNS underneath an admitted list/resolve call. The terminal retirement fence
        // is already installed; a failed drain selects the process boundary instead of a successor.
        if (!complete || deadline.remainingMs() <= 0L) return false
        // Best effort: the IPv6 responder is outside the liveness supervisor and must never make the
        // primary's teardown, and so its recovery, report failure.
        if (!stopSecondary()) {
            Log.w(TAG, "mDNS responder at $secondaryBoundIp did not close; abandoning it")
            secondaryDns = null
            secondaryBoundIp = null
        }
        val activeDns = jmdns
        runCatching { activeDns?.setDelegate(null) }
        runCatching { activeDns?.removeServiceListener(OwnAdbSerial.SERVICE_TYPE, adbListener) }
        if (activeDns != null && runCatching { closeResponder(activeDns) }.isFailure) {
            return false
        }
        jmdns = null
        boundIp = null
        advertisedInstanceName = null
        advertisedPort = null
        advertisedProps = null
        val activeLock = lock
        if (activeLock != null && runCatching { activeLock() }.isFailure) {
            return false
        }
        lock = null
        return true
    }

    /**
     * HA's own advertised base URL (scheme+host+port) from its zeroconf TXT — `internal_url` preferred,
     * then `base_url`, then `external_url`. Authoritative for setups that don't use the default http :8123
     * (e.g. HA Core terminating TLS on :443, or behind a reverse proxy), so callers never have to guess a
     * port/scheme. Null if no HA service is found or it advertises no URL. Blocking; call off the main thread.
     */
    fun discoverHaBaseUrl(timeoutMs: Long = 4000): String? =
        ownerGate.runIfOpen<String?>(null) {
        val dns = jmdns ?: return@runIfOpen null
        val url = runCatching {
            dns.list(HA_SERVICE_TYPE, timeoutMs)?.firstOrNull()?.let {
                val advertised = it.getPropertyString("internal_url") ?: it.getPropertyString("base_url")
                    ?: it.getPropertyString("external_url")
                val serviceIps = it.inetAddresses.orEmpty()
                    .mapNotNull { address -> address.hostAddress?.substringBefore('%') }
                    .toSet()
                // An IP-form advertised URL is rewritten to the record's own hostname (same record, same
                // trust) so the suggested HA URL stays hostname-shaped and IPv6-capable instead of
                // pinning the panel to one IPv4 address.
                HaDiscovery.preferServerHostname(safeAdvertisedHaUrl(advertised, serviceIps), it.server)
            }
        }.getOrNull()
        Log.i(TAG, "HA mDNS base url: ${url ?: "none"}")
        url
    }

    /**
     * Resolve the stable Home Assistant instance id advertised in zeroconf TXT. Identity is accepted only
     * when exactly one valid record matches the configured HA origin or one of [candidateUrls] returned by
     * that authenticated HA API. IP address and record order are deliberately irrelevant:
     * several HA instances can share a host or reverse proxy. A `<uuid>.local` candidate is also an exact
     * identity match because Home Assistant defines that hostname from the same advertised uuid.
     *
     * Blocking for at most the bounded JmDNS browse budget; call off the main thread. Malformed, ambiguous
     * and unmatched records all fail closed with null.
     */
    fun discoverHaInstanceUuid(candidateUrls: Collection<String> = emptyList(), timeoutMs: Long = 4000): String? =
        ownerGate.runIfOpen<String?>(null) {
        val dns = jmdns ?: return@runIfOpen null
        val candidates = buildList {
            config.haUrl.takeIf { it.isNotBlank() }?.let(::add)
            addAll(candidateUrls)
        }
        if (candidates.isEmpty()) return@runIfOpen null
        runCatching {
            val services = dns.list(HA_SERVICE_TYPE, timeoutMs.coerceIn(1L, MAX_HA_BROWSE_MS))
                ?.toList() ?: emptyList()
            // Truncating a crowded result could hide a second matching UUID. Likewise, silently dropping
            // a malformed record could turn an ambiguous browse into an apparently unique identity.
            if (services.size > MAX_HA_RECORDS) return@runCatching null
            val records = services.map { info ->
                parseHaTxtRecord(
                        uuid = info.getPropertyString("uuid"),
                        internalUrl = info.getPropertyString("internal_url"),
                        externalUrl = info.getPropertyString("external_url"),
                        baseUrl = info.getPropertyString("base_url"),
                        server = info.server,
                    ) ?: return@runCatching null
            }
            matchHaInstanceUuid(candidates, records)
        }.getOrNull()
    }

    /**
     * [discoverHaBaseUrl] plus *why* it came back empty, so setup can distinguish "nothing found yet"
     * from "this can never work here" and tell the user to type the address instead of leaving them at a
     * blank field. A panel on a different network segment from Home Assistant is the case that matters:
     * mDNS is link-local, so no amount of retrying will help, and only an explanation makes that obvious.
     *
     * The off-link judgement is made from addresses and interface prefixes, independently of the browse,
     * so it holds even when the browse itself succeeds at reaching nothing.
     *
     * Blocking for the same budget as [discoverHaBaseUrl]; call off the main thread.
     */
    fun discoverHaBaseUrlDetailed(timeoutMs: Long = 4000): DiscoveryResult {
        val attemptedAtMs = System.currentTimeMillis()
        val url = discoverHaBaseUrl(timeoutMs)
        return HaDiscovery.classify(
            mdnsRunning = jmdns != null,
            multicastLockHeld = lock != null,
            // The "nothing answered at all" inference stays unwired: counting responses would mean
            // restructuring the browse hot path for the one signal already known to be unreliable (a
            // healthy single-panel LAN whose HA simply does not advertise looks identical). The signals
            // above are facts; this one would be a guess, so it is not made.
            servicesSeen = SERVICES_SEEN_UNKNOWN,
            discoveredUrl = url.orEmpty(),
            attemptedAtMs = attemptedAtMs,
        )
    }

    companion object {
        private const val TAG = "ha-paneld/mdns"
        private const val RESOLVE_MS = 2500L // per-service mDNS resolve budget (off the JmDNS thread)
        private const val RESOLVE_WORKERS = 2
        private const val RESOLVE_QUEUE = 32
        private const val REFRESH_MS = 60_000L // self-probe interval
        private const val DEAD_SWEEPS = 3
        private const val OWNER_STOP_MS = 2_000L
        private const val REOPEN_MS = 15_000L // JmDNS waits up to 5 s for each service and 5 s for itself
        private const val MAX_HA_BROWSE_MS = 5_000L
        private const val MAX_HA_RECORDS = 16
    }
}

private const val PANEL_ASSISTANT_DISCOVERY_NAMESPACE = "panel-assistant-mdns-v1\u0000"

private fun acquireWifiMulticastLock(context: Context): () -> Unit {
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val lock = wifi.createMulticastLock("ha-paneld-mdns").apply {
        setReferenceCounted(true)
        acquire()
    }
    return lock::release
}

/** Domain-separated pseudonym of the persisted installation identity; never a raw hardware ID. */
internal fun panelAssistantDiscoveryId(installationId: String): String? {
    val source = installationId.trim()
    if (source.isEmpty()) return null
    return MessageDigest.getInstance("SHA-256")
        .digest((PANEL_ASSISTANT_DISCOVERY_NAMESPACE + source).toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/** Observable mDNS state. A null [lanIp] means DHCP has not supplied a usable IPv4 address yet. */
data class MdnsHealth(
    val advertising: Boolean,
    val boundIp: String?,
    val lanIp: String?,
    val liveness: MdnsLivenessSnapshot = MdnsLivenessSnapshot(),
)

/** Closed reason vocabulary for localized recovery warnings; [lastReason] remains exact diagnostic evidence. */
enum class MdnsReasonCode(val wireValue: String) {
    OWN_ADVERTISEMENT_ABSENT("own-advertisement-absent"),
    MULTICAST_SOCKET_FAILED("multicast-socket-failed"),
    TEARDOWN_FAILED("teardown-failed"),
    RECREATION_FAILED("recreation-failed"),
    NO_RESPONSE("no-response"),
}

/** Typed counterpart of [mdnsHealthWarning], preserving its exact precedence and null behavior. */
internal fun mdnsHealthPresentation(health: MdnsHealth): InstallPresentation? = when {
    health.lanIp == null -> null
    // A teardown that never drained leaves the responder stopped; exhaustion is still the reason to show.
    health.liveness.state == MdnsLivenessState.EXHAUSTED -> InstallPresentation.create(
        "status-mdns-unresponsive",
        mapOf(
            "attempts" to health.liveness.recoveryAttempts.toString(),
            "reason_code" to (health.liveness.reasonCode ?: MdnsReasonCode.NO_RESPONSE).wireValue,
        ),
    )
    // A restart also stops the advertisement for a moment; the recovery is what the owner should read.
    health.liveness.state == MdnsLivenessState.RECOVERING -> InstallPresentation.create(
        "status-mdns-recovering",
        mapOf("reason_code" to (health.liveness.reasonCode ?: MdnsReasonCode.NO_RESPONSE).wireValue),
    )
    !health.advertising -> InstallPresentation("status-mdns-not-running")
    health.boundIp != health.lanIp -> health.boundIp?.let { boundIp ->
        InstallPresentation.create(
            "status-mdns-stale-address",
            mapOf("bound_ip" to boundIp, "lan_ip" to health.lanIp),
        )
    }
    else -> null
}

/** A concise status warning for an advertiser that is absent or bound to an obsolete LAN address. */
internal fun mdnsHealthWarning(health: MdnsHealth): String? = when {
    // Before DHCP there is nothing useful to advertise; the network cards already explain that state.
    health.lanIp == null -> null
    health.liveness.state == MdnsLivenessState.EXHAUSTED ->
        "<b>Panel discovery stopped working</b> — ${health.liveness.recoveryAttempts} automatic " +
            (if (health.liveness.recoveryAttempts == 1) "restart" else "restarts") + " did not help, so Home " +
            "Assistant may not find this panel. The dashboard is not affected. Restart the panel. " +
            "(${health.liveness.lastReason ?: "no response"})"
    health.liveness.state == MdnsLivenessState.RECOVERING ->
        "<b>Panel discovery is restarting</b> — it stopped working, so Home Assistant may not find this panel for " +
            "now. The dashboard is not affected. The panel keeps trying; run the health audit again in 20 minutes " +
            "to check. (${health.liveness.lastReason ?: "no response"})"
    !health.advertising ->
        "<b>Panel discovery is off</b> — Home Assistant may not find this panel. The dashboard is not affected. " +
            "Run the health audit again in a minute. If this message is still there, restart the panel."
    health.boundIp != health.lanIp ->
        "<b>Panel discovery may use an old address</b> — it announces ${health.boundIp}, but this panel now reports " +
            "${health.lanIp}, so Home Assistant may not find it. Run the health audit again in a minute. If this " +
            "message is still there, restart the panel."
    else -> null
}

enum class MdnsLivenessState { HEALTHY, RECOVERING, EXHAUSTED }

data class MdnsLivenessSnapshot(
    val state: MdnsLivenessState = MdnsLivenessState.HEALTHY,
    val consecutiveMisses: Int = 0,
    val recoveryAttempts: Int = 0,
    val lastReason: String? = null,
    val retryAfterMs: Long = 0L,
    val reasonCode: MdnsReasonCode? = null,
)

internal data class MdnsRecoveryReservation(val delayMs: Long, val token: Long)

/**
 * Pure synchronized circuit for the responder watchdog. A successful active query must contain this
 * process's own registered service; peers may legitimately be absent. Three consecutive self misses are
 * required before recovery. A healthy self observation or a fresh network topology resets the budget.
 */
internal class MdnsLivenessPolicy(
    private val deadSweeps: Int = 3,
    private val maxAttempts: Int = 3,
    private val backoffMs: LongArray = BACKOFF_MS,
) {
    private var misses = 0
    private var attempts = 0
    private var retryAtMs = 0L
    private var state = MdnsLivenessState.HEALTHY
    private var reason: String? = null
    private var reasonCode: MdnsReasonCode? = null
    private var recoveryPending = false
    private var reservationToken = 0L

    init {
        require(deadSweeps > 0 && maxAttempts > 0 && backoffMs.isNotEmpty())
        require(backoffMs.all { it >= 0L })
    }

    @Synchronized fun onStarted(resetBudget: Boolean) {
        misses = 0
        if (resetBudget) resetHealthy()
    }

    @Synchronized fun observeSelf(visible: Boolean, nowMs: Long): MdnsRecoveryReservation? {
        if (visible) {
            resetHealthy()
            return null
        }
        misses++
        if (misses < deadSweeps) return null
        return reserveRecovery(
            nowMs,
            "own advertisement missing from $misses active queries",
            MdnsReasonCode.OWN_ADVERTISEMENT_ABSENT,
        )
    }

    @Synchronized fun observeTerminalFailure(
        nowMs: Long,
        failure: String,
        code: MdnsReasonCode = MdnsReasonCode.NO_RESPONSE,
    ): MdnsRecoveryReservation? = reserveRecovery(nowMs, failure, code)

    @Synchronized fun isCurrent(token: Long): Boolean = recoveryPending && reservationToken == token

    @Synchronized fun hasPendingRecovery(): Boolean = recoveryPending

    @Synchronized fun recoveryFinished(token: Long = reservationToken) {
        if (recoveryPending && reservationToken == token) recoveryPending = false
    }

    /** Advance the retry circuit only when this exact reservation still owns it. */
    @Synchronized fun recoveryFailed(
        token: Long,
        nowMs: Long,
        failure: String,
        code: MdnsReasonCode = MdnsReasonCode.NO_RESPONSE,
    ): MdnsRecoveryReservation? {
        if (!recoveryPending || reservationToken != token) return null
        recoveryPending = false
        return reserveRecovery(nowMs, failure, code)
    }

    @Synchronized fun cancelPending(token: Long? = null) {
        if (token != null && (!recoveryPending || reservationToken != token)) return
        recoveryPending = false
        reservationToken++
    }

    @Synchronized fun snapshot(nowMs: Long = monotonicMs()): MdnsLivenessSnapshot = MdnsLivenessSnapshot(
        state = state,
        consecutiveMisses = misses,
        recoveryAttempts = attempts,
        lastReason = reason,
        retryAfterMs = (retryAtMs - nowMs).coerceAtLeast(0L),
        reasonCode = reasonCode,
    )

    private fun reserveRecovery(
        nowMs: Long,
        failure: String,
        code: MdnsReasonCode,
    ): MdnsRecoveryReservation? {
        reason = failure
        reasonCode = code
        if (recoveryPending) return null
        if (attempts >= maxAttempts) {
            state = MdnsLivenessState.EXHAUSTED
            return null
        }
        val delay = backoffMs[attempts.coerceAtMost(backoffMs.lastIndex)]
        attempts++
        misses = 0
        retryAtMs = saturatingAdd(nowMs, delay)
        state = MdnsLivenessState.RECOVERING
        recoveryPending = true
        reservationToken++
        return MdnsRecoveryReservation(delay, reservationToken)
    }

    companion object {
        val BACKOFF_MS = longArrayOf(0L, 60_000L, 300_000L)
    }

    private fun resetHealthy() {
        misses = 0
        attempts = 0
        retryAtMs = 0L
        state = MdnsLivenessState.HEALTHY
        reason = null
        reasonCode = null
        recoveryPending = false
        reservationToken++
    }
}

internal fun saturatingAdd(left: Long, right: Long): Long =
    if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

/** One key=value entry of a TXT record. JmDNS publishes an empty record when any entry is longer. */
private const val MAX_TXT_ENTRY_BYTES = 255

/**
 * The longest start of [value] whose UTF-8 form fits [maxBytes], cut between characters. Cut from the finished bytes:
 * Android's encoder, unlike the JVM's, leaves part of a character in a buffer that is too small.
 */
private fun utf8Prefix(value: String, maxBytes: Int): String {
    val bytes = value.toByteArray()
    var end = minOf(bytes.size, maxBytes)
    while (end < bytes.size && bytes[end].toInt() and 0xC0 == 0x80) end--
    return String(bytes, 0, end)
}

internal fun monotonicMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

internal data class MdnsTopologySnapshot(
    val epoch: Long,
    val lanIp: String?,
    val changed: Boolean = false,
    val secondaryIp: String? = null,
)

/**
 * Default-network authority. Duplicate callbacks preserve the current recovery generation and budget.
 * Only the primary address defines the epoch: the dual-stack IPv6 responder is outside the liveness
 * supervisor, so a change to it alone must not cancel recovery or reset the budget.
 */
internal class MdnsTopology {
    private var epoch = 0L
    private var lanIp: String? = null
    private var secondaryIp: String? = null

    @Synchronized fun request(requestedIp: String?, requestedSecondaryIp: String? = null): MdnsTopologySnapshot {
        val changed = requestedIp != lanIp
        if (changed) {
            epoch++
            lanIp = requestedIp
        }
        secondaryIp = requestedSecondaryIp.takeIf { requestedIp != null }
        return MdnsTopologySnapshot(epoch, lanIp, changed, secondaryIp)
    }

    @Synchronized fun stop(): MdnsTopologySnapshot {
        epoch++
        lanIp = null
        secondaryIp = null
        return MdnsTopologySnapshot(epoch, null, true)
    }

    @Synchronized fun snapshot(): MdnsTopologySnapshot = MdnsTopologySnapshot(epoch, lanIp, secondaryIp = secondaryIp)

    @Synchronized fun matches(expectedEpoch: Long, expectedIp: String?): Boolean =
        epoch == expectedEpoch && lanIp == expectedIp
}

internal fun mdnsRecoveryStillCurrent(
    expectedEpoch: Long,
    currentEpoch: Long,
    expectedIp: String,
    currentIp: String?,
    expectedGeneration: Long,
    currentGeneration: Long,
    ownsResponder: Boolean,
    // A teardown that could not drain advances the generation but keeps the responder it stopped; a recovery
    // for that same responder is still the way out, whoever requested it before the failed attempt.
    responderStopped: Boolean = false,
): Boolean = expectedEpoch == currentEpoch && expectedIp == currentIp &&
    (expectedGeneration == currentGeneration || responderStopped) && ownsResponder

internal enum class MdnsRecoveryOutcome {
    NOT_ADMITTED, TEARDOWN_FAILED, READY_TO_RESTART, RESTARTED, RESTART_FAILED, SUPERSEDED,
}

/** The production teardown/restart transaction. Stop/rebind invalidates topology before waiting on [gate]. */
internal fun runMdnsRecoveryTransaction(
    gate: RetirableMutationGate,
    admitted: () -> Boolean,
    onAdmitted: () -> Unit = {},
    teardown: () -> Boolean,
    restart: () -> Boolean,
    stillCurrent: () -> Boolean,
): MdnsRecoveryOutcome {
    val teardownOutcome = gate.runIfOpen(MdnsRecoveryOutcome.NOT_ADMITTED) {
        if (!admitted()) return@runIfOpen MdnsRecoveryOutcome.NOT_ADMITTED
        onAdmitted()
        if (teardown()) MdnsRecoveryOutcome.READY_TO_RESTART else MdnsRecoveryOutcome.TEARDOWN_FAILED
    }
    if (teardownOutcome != MdnsRecoveryOutcome.READY_TO_RESTART) return teardownOutcome
    if (restart()) return MdnsRecoveryOutcome.RESTARTED
    return if (stillCurrent()) MdnsRecoveryOutcome.RESTART_FAILED else MdnsRecoveryOutcome.SUPERSEDED
}

/** Replaceable delayed task: cancelling an old backoff never occupies the sole worker or delays fresh work. */
internal class LatestScheduledTask(threadName: String) {
    private val executor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, threadName).apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var pending: ScheduledFuture<*>? = null
    private var generation = 0L
    private var runningThread: Thread? = null

    fun schedule(task: () -> Unit, delayMs: Long): Boolean = scheduleIf({ true }, task, delayMs)

    /** Validate and replace atomically so an obsolete submit cannot displace newer scheduled work. */
    @Synchronized fun scheduleIf(admitted: () -> Boolean, task: () -> Unit, delayMs: Long): Boolean {
        if (executor.isShutdown || !admitted()) return false
        pending?.cancel(true)
        runningThread?.takeIf { it !== Thread.currentThread() }?.interrupt()
        val taskGeneration = ++generation
        pending = try {
            executor.schedule(
                {
                    synchronized(this) {
                        if (generation == taskGeneration) pending = null
                        runningThread = Thread.currentThread()
                    }
                    try {
                        task()
                    } finally {
                        synchronized(this) {
                            if (runningThread === Thread.currentThread()) runningThread = null
                        }
                    }
                },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RejectedExecutionException) {
            return false
        }
        return true
    }

    @Synchronized fun cancel() {
        pending?.cancel(true)
        pending = null
        runningThread?.takeIf { it !== Thread.currentThread() }?.interrupt()
        generation++
    }

    fun closeAndJoin(timeoutMs: Long): Boolean {
        cancel()
        executor.shutdownNow()
        return executor.awaitTermination(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }
}

/**
 * The address the advertiser should be bound to, for the stale-address warning. An IPv4 panel keeps
 * comparing against the interface's live IPv4, which also catches a DHCP change no callback reported.
 * A responder bound to IPv6 compares against the default network's requested address instead: on a
 * host with IPv4 on some other interface, the live IPv4 would call a correct IPv6 binding stale.
 */
internal fun mdnsHealthLanIp(boundIp: String?, requestedIp: String?, liveIpv4: () -> String?): String? =
    if (boundIp?.contains(':') == true) requestedIp else liveIpv4() ?: requestedIp

/** True when an existing JmDNS instance must be replaced for the current LAN address. */
internal fun mdnsRebindRequired(boundIp: String?, lanIp: String, browsing: Boolean): Boolean =
    !browsing || boundIp != lanIp

/** A zeroconf TXT URL is untrusted input. Keep credentials on the service host that advertised it. */
internal fun safeAdvertisedHaUrl(raw: String?, serviceIps: Set<String>): String? {
    val uri = runCatching { java.net.URI(raw?.trim().orEmpty()) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    val destinationIps = runCatching {
        java.net.InetAddress.getAllByName(uri.host).mapNotNull { it.hostAddress?.substringBefore('%') }.toSet()
    }.getOrDefault(emptySet())
    if (serviceIps.isEmpty() || destinationIps.intersect(serviceIps).isEmpty()) return null
    return uri.toString().trimEnd('/')
}

internal fun mdnsRunCurrent(
    generation: AtomicLong,
    expected: Long,
    browsing: Boolean,
    ownsResolver: Boolean,
): Boolean = browsing && ownsResolver && generation.get() == expected

/** Validated identity-bearing subset of one resolved Home Assistant zeroconf record. */
internal data class HaTxtRecord(
    val uuid: String,
    val origins: Set<String>,
    val serverHost: String?,
)

/** Pure TXT parser. A malformed UUID or non-empty advertised URL invalidates the record. */
internal fun parseHaTxtRecord(
    uuid: String?,
    internalUrl: String?,
    externalUrl: String?,
    baseUrl: String?,
    server: String?,
): HaTxtRecord? {
    val id = uuid?.trim()?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return null
    val rawUrls = listOf(internalUrl, externalUrl, baseUrl).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
    val origins = rawUrls.map { canonicalHaOrigin(it) ?: return null }.toSet()
    val host = server?.trim()?.trimEnd('.')?.lowercase()?.takeIf(String::isNotEmpty)
    return HaTxtRecord(id, origins, host)
}

/**
 * Pure fail-closed identity matcher. Duplicate advertisements for one UUID are harmless; two distinct
 * matching UUIDs are ambiguous. URL paths are intentionally discarded because authenticated `/api/config`
 * candidates and configured dashboard paths still identify the same HTTP origin.
 */
internal fun matchHaInstanceUuid(candidateUrls: Collection<String>, records: Collection<HaTxtRecord>): String? {
    val candidates = candidateUrls.mapNotNull(::canonicalHaCandidate).toSet()
    if (candidates.isEmpty()) return null
    val matches = records.asSequence().filter { record ->
        candidates.any { candidate ->
            candidate.origin in record.origins ||
                candidate.host == "${record.uuid}.local" ||
                record.serverHost == "${record.uuid}.local" && candidate.host == record.serverHost
        }
    }.map { it.uuid }.toSet()
    return matches.singleOrNull()
}

private data class CanonicalHaCandidate(val origin: String, val host: String)

private fun canonicalHaCandidate(raw: String): CanonicalHaCandidate? {
    val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
    val origin = canonicalHaOrigin(uri) ?: return null
    return CanonicalHaCandidate(origin, uri.host.trimEnd('.').lowercase())
}

/** Canonical HTTP origin with scheme/host case and default ports normalized. */
internal fun canonicalHaOrigin(raw: String): String? =
    runCatching { URI(raw.trim()) }.getOrNull()?.let(::canonicalHaOrigin)

private fun canonicalHaOrigin(uri: URI): String? {
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val host = uri.host?.trimEnd('.')?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    if (uri.userInfo != null) return null
    val port = when {
        uri.port < 0 -> -1
        scheme == "http" && uri.port == 80 -> -1
        scheme == "https" && uri.port == 443 -> -1
        else -> uri.port
    }
    return URI(scheme, null, host, port, null, null, null).toString()
}
