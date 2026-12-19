package io.panelassistant.android.gecko

/**
 * What has been asked of the top-level document, by the port it speaks through. A port that goes away or
 * is replaced by a new document's takes its questions with it: each gets a null answer at once, so no
 * caller waits on a document that can no longer reply.
 */
internal class TopDocumentQuestions<P : Any> {
    var port: P? = null
        private set
    private val pending = mutableMapOf<Int, (String?) -> Unit>()
    private var next = 0

    /** [port] is now the top-level document's; a different one before it is dropped. */
    fun attach(port: P) {
        if (this.port !== port) drop()
        this.port = port
    }

    /** The top-level document is gone: answer what it was asked with null. */
    fun drop() {
        port = null
        pending.values.toList().also { pending.clear() }.forEach { it(null) }
    }

    /** [dropped] went away; only the current port's loss drops anything. */
    fun lost(dropped: P) {
        if (port === dropped) drop()
    }

    /** Ask the current document through [send]; null at once when there is none. */
    fun ask(result: ((String?) -> Unit)?, send: (port: P, id: Int) -> Unit) {
        val port = port ?: return Unit.also { result?.invoke(null) }
        val id = next++
        result?.let { pending[id] = it }
        send(port, id)
    }

    /** [from] answered question [id]; an answer from any other port is ignored. */
    fun answer(from: P, id: Int, value: String?) {
        if (from === port) pending.remove(id)?.invoke(value)
    }

    /** Forget everything without answering: the surface is being destroyed. */
    fun clear() {
        port = null
        pending.clear()
    }
}

/**
 * Callers waiting for something made once. A failed attempt releases every waiter with null and keeps
 * nothing, so the next caller starts a fresh attempt.
 */
internal class MadeOnce<T : Any> {
    var value: T? = null
        private set
    private var making = false
    private val waiting = mutableListOf<(T?) -> Unit>()

    /** Run [action] with the value, now if it exists. Returns true when the caller must start making it. */
    fun await(action: (T?) -> Unit): Boolean {
        value?.let { action(it); return false }
        waiting += action
        if (making) return false
        making = true
        return true
    }

    /** The attempt ended with [made], or null when it failed. */
    fun finished(made: T?) {
        making = false
        value = made
        waiting.toList().also { waiting.clear() }.forEach { it(made) }
    }
}

/**
 * A surface's script set, registered before any load that runs under it. A load asked for while the set
 * is changed or being registered waits for the registration; one that fails drops every waiting load
 * and reports the failure once, so no page starts without its scripts and the owner's retry starts
 * afresh. [register] registers the named set and answers with an error or null.
 */
internal class ScriptSetCommits(
    private val newSet: () -> String,
    private val register: (set: String, done: (error: String?) -> Unit) -> Unit,
    private val failed: (reason: String) -> Unit,
) {
    /** The set now registered, or null before the first registration and after the bridge lost it. */
    var committed: String? = null
        private set
    private var changed = true
    private var committing: String? = null
    private class Waiter(val load: () -> Unit, val dropped: () -> Unit)
    private val waiting = mutableListOf<Waiter>()

    /** Whether a load may start now: the registered set is the current one. */
    val settled: Boolean get() = !changed && committed != null && committing == null

    /** The scripts or listeners changed: the next load registers them first. */
    fun changed() { changed = true }

    /**
     * Run [load] under the current set, registering it first when it is not the registered one.
     * [dropped] runs instead when the registration fails, for a caller that owes someone an answer.
     */
    fun run(dropped: () -> Unit = {}, load: () -> Unit) {
        if (settled) { load(); return }
        waiting += Waiter(load, dropped)
        if (committing == null) commit()
    }

    private fun commit() {
        val set = newSet()
        committing = set
        changed = false
        register(set) { error ->
            if (set != committing) return@register
            committing = null
            if (error != null) {
                changed = true
                waiting.toList().also { waiting.clear() }.forEach { it.dropped() }
                failed(error)
                return@register
            }
            committed = set
            if (changed) commit() else waiting.toList().also { waiting.clear() }.forEach { it.load() }
        }
    }

    /** The bridge lost every registration: nothing is registered, and an answer still owed never comes. */
    fun lost() {
        committed = null
        committing = null
        changed = true
    }

    /** The surface is being destroyed: nothing waits any more. */
    fun clear() {
        committing = null
        waiting.clear()
    }
}
