package io.panelassistant.android.input

import android.util.Log
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.device.profile.ProfileRelayInput
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Toggles an on-board relay locally when a profile-declared wired switch input fires.
 *
 * Mains-relay safety invariants:
 * - Never switches any relay at start-up or attachment (only reacts to explicit input edges).
 * - Never switches a relay whose current state cannot be read back (`readRelay(n) == null`).
 * - Serialises toggles on a single worker so rapid pulses cannot race read-modify-write.
 */
internal class LocalRelayBinding(
    private val readRelay: (Int) -> Boolean?,
    private val setRelay: (Int, Boolean) -> Boolean,
    private val onChanged: (Int) -> Unit = {},
    private val isStopped: () -> Boolean = { false },
    private val execute: (Runnable) -> Unit,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    fun trigger(relayIndex: Int) {
        if (closed.get() || isStopped()) return
        runCatching {
            execute(Runnable {
                if (closed.get() || isStopped()) return@Runnable
                val current = runCatching { readRelay(relayIndex) }.getOrNull()
                if (current == null) {
                    Log.w(TAG, "local relay$relayIndex input ignored: current state could not be read back")
                    return@Runnable
                }
                if (closed.get() || isStopped()) return@Runnable
                val target = !current
                val wrote = runCatching { setRelay(relayIndex, target) }.getOrDefault(false)
                if (wrote) {
                    runCatching { onChanged(relayIndex) }
                        .onFailure { Log.w(TAG, "local relay$relayIndex reconcile failed", it) }
                } else {
                    Log.w(TAG, "local relay$relayIndex write failed")
                }
            })
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { onClose() }
        }
    }

    companion object {
        private const val TAG = "ha-paneld/buttons"

        /**
         * Attach [inputs] to [AccessibilityKeyRouter] backed by [relay] and a dedicated single-thread
         * daemon worker. Performs no reads or writes at start-up.
         */
        fun attach(
            inputs: List<ProfileRelayInput>,
            relay: RelayController,
            onChanged: (Int) -> Unit = {},
            isStopped: () -> Boolean = { false },
        ): AutoCloseable {
            if (inputs.isEmpty()) return AutoCloseable {}
            val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "local-relay-input").apply { isDaemon = true }
            }
            lateinit var subscription: AutoCloseable
            val binding = LocalRelayBinding(
                readRelay = relay::read,
                setRelay = relay::set,
                onChanged = onChanged,
                isStopped = isStopped,
                execute = { task -> if (!executor.isShutdown) executor.execute(task) },
                onClose = {
                    runCatching { subscription.close() }
                    executor.shutdown()
                },
            )
            subscription = AccessibilityKeyRouter.subscribeRelayInputs(inputs, binding::trigger)
            return binding
        }
    }
}
