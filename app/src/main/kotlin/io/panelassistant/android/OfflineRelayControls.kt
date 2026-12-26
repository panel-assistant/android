package io.panelassistant.android

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.OfflineRelayAccess
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bridges the service's single [RelayController] and active [DeviceProfile] to [OfflineRelayAccess]. */
internal class RelayControllerOfflineAccess(
    private val profile: () -> DeviceProfile,
    private val relay: RelayController,
    private val onSwitched: (Int) -> Unit = {},
) : OfflineRelayAccess {
    override val declaredCount: Int
        get() {
            val active = profile()
            val hasHardware = active.relayBase != null ||
                active.relayBaseFallbacks.isNotEmpty() ||
                active.relayGpioControl.isNotEmpty()
            return when {
                !hasHardware -> 0
                active.relayCount != null -> active.relayCount!!.coerceIn(0, MAX_OFFLINE_RELAYS)
                active.relayGpioControl.isNotEmpty() -> active.relayGpioControl.size.coerceIn(0, MAX_OFFLINE_RELAYS)
                else -> relay.count().coerceIn(0, MAX_OFFLINE_RELAYS)
            }
        }

    override fun read(n: Int): Boolean? = relay.read(n)

    override fun set(n: Int, on: Boolean): Boolean = relay.set(n, on).also { ok ->
        if (ok) onSwitched(n)
    }

    private companion object {
        const val MAX_OFFLINE_RELAYS = 16
    }
}

/**
 * Physical state shown for one relay button on the offline screen. Only [Known] carries an ON/OFF
 * state, and it is populated solely from a live [OfflineRelayAccess.read] read-back.
 */
internal sealed interface OfflineRelaySlotState {
    /** Initial read-back has not completed yet. */
    data object Reading : OfflineRelaySlotState

    /** Physical state read back from the relay. */
    data class Known(val on: Boolean) : OfflineRelaySlotState

    /** Relay could not be read back; switching is refused until a read-back succeeds. */
    data object Unavailable : OfflineRelaySlotState
}

/**
 * Owns the safety invariants for offline relay buttons:
 * - Never writes any relay on open, redraw, or refresh (read-only).
 * - Shows an ON/OFF state only when read back from the relay.
 * - Never switches a relay whose live state cannot be read back (`read(n) == null`).
 * - After a write, displays the post-write read-back rather than assuming the write took effect.
 */
internal class OfflineRelayController(
    private val access: OfflineRelayAccess,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onState: (relay: Int, state: OfflineRelaySlotState, busy: Boolean) -> Unit,
) {
    val count: Int = access.declaredCount.coerceAtLeast(0)
    private val states = HashMap<Int, OfflineRelaySlotState>(count)
    private val busy = HashSet<Int>()

    /** Read back every declared relay once without writing anything. */
    fun refreshAll(): Job? {
        if (count <= 0) return null
        for (n in 1..count) {
            states[n] = OfflineRelaySlotState.Reading
            busy.add(n)
            onState(n, OfflineRelaySlotState.Reading, true)
        }
        return scope.launch(main) {
            val observed = withContext(io) {
                (1..count).associateWith { n -> runCatching { access.read(n) }.getOrNull() }
            }
            for (n in 1..count) {
                val next = observed[n]?.let(OfflineRelaySlotState::Known) ?: OfflineRelaySlotState.Unavailable
                states[n] = next
                busy.remove(n)
                onState(n, next, false)
            }
        }
    }

    /**
     * Toggle 1-based relay [n] after confirming its live physical state can be read back.
     * Refuses to write if [n] is out of range, already busy, not in a known state, or if the
     * pre-write read-back returns null.
     */
    fun toggle(n: Int): Job? {
        if (n !in 1..count) return null
        if (n in busy || states[n] !is OfflineRelaySlotState.Known) return null
        busy.add(n)
        onState(n, states[n]!!, true)
        return scope.launch(main) {
            val after = withContext(io) {
                val current = runCatching { access.read(n) }.getOrNull() ?: return@withContext null
                runCatching { access.set(n, !current) }
                runCatching { access.read(n) }.getOrNull()
            }
            val next = after?.let(OfflineRelaySlotState::Known) ?: OfflineRelaySlotState.Unavailable
            states[n] = next
            busy.remove(n)
            onState(n, next, false)
        }
    }
}

/**
 * Manages listener and late-publication lifecycle for a mounted offline relay row:
 * - Registers zero listeners until [onAttached], so a discarded view is never retained.
 * - Rebinds automatically if the service publishes [OfflineRelayAccess] after a cold offline screen renders.
 * - Unregisters every listener and cancels the child scope on [onDetached].
 */
internal class OfflineRelayMountLifecycle(
    parentScope: CoroutineScope,
    private val readAccess: () -> OfflineRelayAccess?,
    private val subscribeAccess: ((OfflineRelayAccess?) -> Unit) -> Unit = BuiltinDashboard::addOfflineRelaysListener,
    private val unsubscribeAccess: ((OfflineRelayAccess?) -> Unit) -> Unit = BuiltinDashboard::removeOfflineRelaysListener,
    private val subscribeFacts: ((Set<String>) -> Unit) -> Unit = PanelAssistantHaFactsStore::addListener,
    private val unsubscribeFacts: ((Set<String>) -> Unit) -> Unit = PanelAssistantHaFactsStore::removeListener,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onMount: (OfflineRelayAccess, CoroutineScope) -> Unit,
    private val onLabelsChanged: () -> Unit,
) {
    private val childScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private var attached = false
    private var mounted = false
    private var accessSubscribed = false

    private val factsListener: (Set<String>) -> Unit = { sections ->
        if (PanelAssistantHaFactsProtocol.RELAY_LABELS in sections) {
            childScope.launch(main) {
                if (attached && mounted) onLabelsChanged()
            }
        }
    }

    private val accessListener: (OfflineRelayAccess?) -> Unit = { published ->
        if (published != null) {
            childScope.launch(main) {
                if (attached && !mounted) tryBind(published)
            }
        }
    }

    fun onAttached() {
        if (attached) return
        attached = true
        subscribeFacts(factsListener)
        val initial = readAccess()
        if (initial != null) {
            tryBind(initial)
        } else {
            accessSubscribed = true
            subscribeAccess(accessListener)
            // Cover publication racing between the initial read and subscribeAccess.
            readAccess()?.let(::tryBind)
        }
        if (mounted) onLabelsChanged()
    }

    private fun tryBind(access: OfflineRelayAccess) {
        if (mounted) return
        mounted = true
        if (accessSubscribed) {
            accessSubscribed = false
            unsubscribeAccess(accessListener)
        }
        if (access.declaredCount > 0) {
            onMount(access, childScope)
        }
    }

    fun onDetached() {
        if (!attached) return
        attached = false
        unsubscribeFacts(factsListener)
        if (accessSubscribed) {
            accessSubscribed = false
            unsubscribeAccess(accessListener)
        }
        childScope.cancel()
    }
}

/** Formats button labels and wires [OfflineRelayController] into a [Notice] card. */
internal object OfflineRelayControls {
    /** Offline admission outcomes where Home Assistant is unreachable rather than rejecting credentials/version. */
    internal fun showOnAdmissionOutcome(outcome: AdmissionOutcome?): Boolean = when (outcome) {
        AdmissionOutcome.TRANSPORT_FAILED,
        AdmissionOutcome.DASHBOARD_LIST_UNREADABLE,
        AdmissionOutcome.BRIDGE_HANDSHAKE_MISSED,
        AdmissionOutcome.VERSION_UNVERIFIABLE,
        -> true
        else -> false
    }

    internal fun labelFor(
        relay: Int,
        cachedLabels: Map<Int, String>,
        defaultLabel: (Int) -> String,
    ): String = cachedLabels[relay]?.trim()?.takeIf { it.isNotEmpty() } ?: defaultLabel(relay)

    internal fun buttonText(
        label: String,
        state: OfflineRelaySlotState,
        onWord: String,
        offWord: String,
        unavailableWord: String,
        formatWithState: (String, String) -> String = { name, status -> "$name · $status" },
    ): String = when (state) {
        OfflineRelaySlotState.Reading -> label
        is OfflineRelaySlotState.Known -> formatWithState(label, if (state.on) onWord else offWord)
        OfflineRelaySlotState.Unavailable -> formatWithState(label, unavailableWord)
    }

    /**
     * Build one [Notice] container with a button for each declared relay, or null when the active
     * profile is already known to declare no relays. When the service has not published relay access
     * yet (cold HOME boot while offline), returns a hidden container that binds as soon as
     * [BuiltinDashboard.setOfflineRelays] publishes. Registers listeners only while attached to a
     * window and cleans them up on detach.
     */
    fun attach(
        context: Context,
        notice: Notice,
        parentScope: CoroutineScope,
        readConfig: () -> Config,
        readAccess: () -> OfflineRelayAccess? = BuiltinDashboard::offlineRelays,
        io: CoroutineDispatcher = Dispatchers.IO,
        main: CoroutineDispatcher = Dispatchers.Main.immediate,
    ): View? {
        val current = readAccess()
        if (current != null && current.declaredCount <= 0) return null
        val onWord = context.getString(R.string.offline_relay_on)
        val offWord = context.getString(R.string.offline_relay_off)
        val unavailableWord = context.getString(R.string.offline_relay_unavailable)
        val defaultLabel: (Int) -> String = { n -> context.getString(R.string.offline_relay_default, n) }
        val formatWithState: (String, String) -> String = { name, status ->
            context.getString(R.string.offline_relay_label_state, name, status)
        }

        val container = FrameLayout(context).apply {
            tag = ROW_TAG
            visibility = View.GONE
        }
        var cachedLabels: Map<Int, String> = runCatching {
            PanelAssistantHaFactsStore.read(readConfig())?.relayLabels
        }.getOrNull().orEmpty()
        val currentStates = HashMap<Int, OfflineRelaySlotState>()
        val currentBusy = HashSet<Int>()
        val buttons = ArrayList<Button>()

        fun paint(n: Int) {
            val button = buttons.getOrNull(n - 1) ?: return
            val state = currentStates[n] ?: OfflineRelaySlotState.Reading
            val label = labelFor(n, cachedLabels, defaultLabel)
            button.text = buttonText(label, state, onWord, offWord, unavailableWord, formatWithState)
            button.isEnabled = state is OfflineRelaySlotState.Known && n !in currentBusy
            button.isSelected = state is OfflineRelaySlotState.Known && state.on
        }

        val lifecycle = OfflineRelayMountLifecycle(
            parentScope = parentScope,
            readAccess = readAccess,
            main = main,
            onMount = { access, scope ->
                val count = access.declaredCount
                cachedLabels = runCatching {
                    PanelAssistantHaFactsStore.read(readConfig())?.relayLabels
                }.getOrNull().orEmpty()
                lateinit var controller: OfflineRelayController
                for (n in 1..count) {
                    currentStates[n] = OfflineRelaySlotState.Reading
                    currentBusy.add(n)
                    val button = notice.action(labelFor(n, cachedLabels, defaultLabel), primary = false) {
                        controller.toggle(n)
                    }.apply {
                        isEnabled = false
                        tag = "offline_relay_$n"
                    }
                    buttons += button
                }
                controller = OfflineRelayController(
                    access = access,
                    scope = scope,
                    io = io,
                    main = main,
                ) { n, state, isBusy ->
                    currentStates[n] = state
                    if (isBusy) currentBusy.add(n) else currentBusy.remove(n)
                    paint(n)
                }
                container.removeAllViews()
                container.addView(notice.actions(*buttons.toTypedArray()))
                container.visibility = View.VISIBLE
                controller.refreshAll()
            },
            onLabelsChanged = {
                cachedLabels = runCatching {
                    PanelAssistantHaFactsStore.read(readConfig())?.relayLabels
                }.getOrNull().orEmpty()
                for (n in 1..buttons.size) paint(n)
            },
        )
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = lifecycle.onAttached()
            override fun onViewDetachedFromWindow(v: View) = lifecycle.onDetached()
        })
        if (container.isAttachedToWindow) lifecycle.onAttached()
        return container
    }

    internal const val ROW_TAG = "offline_relays"
}
