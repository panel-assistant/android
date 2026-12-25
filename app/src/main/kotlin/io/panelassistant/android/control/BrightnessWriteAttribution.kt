package io.panelassistant.android.control

/**
 * Bounded acknowledgement journal used to distinguish our Settings writes from another app's.
 *
 * A write claims its level with [begin] before Android has the value, because Android can deliver the
 * observer before the writing thread returns. A pending claim never expires and is never evicted: it ends
 * when the write resolves, with [accept] (from then it ages like any acknowledged write) or [cancel], which
 * removes that claim only and leaves every earlier write of the same level owned.
 */
internal class BrightnessWriteAttribution(
    private val windowMs: Long = 3_000L,
    private val maximumEntries: Int = 16,
) {
    /** One write's claim on a level; identity, not level, names it. */
    internal class Claim(val level: Int) {
        /** Null while the write is pending. */
        internal var acceptedAtMs: Long? = null
    }

    private val entries = ArrayList<Claim>()

    @Synchronized
    fun begin(level: Int): Claim = Claim(level.coerceIn(0, 255)).also { entries.add(it) }

    /** Android accepted the claim's write. A claim the observer has already consumed stays consumed. */
    @Synchronized
    fun accept(claim: Claim, nowMs: Long) {
        if (entries.none { it === claim }) return
        claim.acceptedAtMs = nowMs
        prune(nowMs)
    }

    /** Android stored nothing for this claim, so a change to its level is not this write's. */
    @Synchronized
    fun cancel(claim: Claim) {
        entries.removeAll { it === claim }
    }

    /** Drop older acknowledged claims superseded by a newer accepted write (such as blanking to 0). */
    @Synchronized
    fun clearAcceptedExcept(keep: Claim) {
        entries.removeAll { it !== keep && it.acceptedAtMs != null }
    }

    @Synchronized
    fun record(level: Int, nowMs: Long) = accept(begin(level), nowMs)

    /**
     * Takes the oldest accepted claim on [level], and a pending one only when none is accepted. An accepted
     * write's report is certain; a pending write may yet be refused, and a report credited to it would leave
     * the accepted claim behind to swallow a genuine change.
     */
    @Synchronized
    fun consume(level: Int, nowMs: Long): Boolean {
        prune(nowMs)
        var index = entries.indexOfFirst { it.level == level && it.acceptedAtMs != null }
        if (index < 0) index = entries.indexOfFirst { it.level == level }
        if (index < 0) return false
        entries.removeAt(index)
        return true
    }

    @Synchronized internal fun sizeForTest(): Int = entries.size

    /**
     * Ages and bounds acknowledged writes only; a pending claim is the write in progress. An acceptance newer
     * than [nowMs] is kept: the observer read its clock before the writer accepted, then took this monitor after.
     */
    private fun prune(nowMs: Long) {
        entries.removeAll { claim ->
            val at = claim.acceptedAtMs ?: return@removeAll false
            nowMs - at > windowMs
        }
        var accepted = entries.count { it.acceptedAtMs != null }
        val iterator = entries.iterator()
        while (accepted > maximumEntries && iterator.hasNext()) {
            if (iterator.next().acceptedAtMs != null) {
                iterator.remove()
                accepted -= 1
            }
        }
    }
}
