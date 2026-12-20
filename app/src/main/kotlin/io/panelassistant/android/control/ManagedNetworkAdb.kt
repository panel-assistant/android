package io.panelassistant.android.control

/**
 * Whether the helper's lease holds ADB off on this panel. The lease runs only because the owner chose it:
 * the Keep ADB off setting. Panel Assistant never closes ADB on its own; its work goes
 * over its own connection. Saved manual intent (the Network ADB switch) remains separate.
 */
internal object ManagedNetworkAdb {
    /** The helper reports the lease holding ADB off. A change counts as an ownership change
     *  ([io.panelassistant.android.Config.networkAdbOwnershipEpoch]). */
    @Volatile var managed = false
        set(value) {
            if (field != value) io.panelassistant.android.Config.networkAdbOwnershipEpoch.incrementAndGet()
            field = value
        }
    /** The helper reopened ADB for a recovery or a removal and refuses to close it again in that session. */
    @Volatile var recoveryHold = false
    /** That hold is one Panel Assistant asked for in its current session (a removal or a repair), not one an
     *  owner's own Network ADB press or a Keep ADB off change left behind. Ends with that session. */
    @Volatile var panelAssistantHold = false
    /** The lease owner; absent until a lease runtime exists. */
    @Volatile var owner: Owner? = null
    /** The app leaves ADB to the helper: the lease holds it off, or Panel Assistant's recovery holds it open. */
    fun ownsRuntime(): Boolean = managed || (recoveryHold && panelAssistantHold)

    /** Gives the lease back so ADB reopens, straight away; false leaves everything as it was. Only inside an
     *  owner's [turn]; blocks briefly on the helper, so a caller must not hold the transition gate. */
    fun releaseForOwner(): Boolean = !managed || owner?.release() == true

    /**
     * Every owner press that changes ADB (Network ADB or Keep ADB off) runs as [press] in its turn on
     * the lease's one queue, so it never acts while a helper request it would race is in flight, and it decides
     * on state read from the helper just before it. A press made during a request runs straight after it, in the
     * order presses were made. [waiting] is the answer when the press could not wait for its own result: one
     * with [refuseIfLate] (one that opens ADB, answered to the owner) was withdrawn unrun; any other still runs.
     */
    fun <T> turn(refuseIfLate: Boolean, waiting: T, press: () -> T): T {
        val runtime = owner
        return if (runtime != null) runtime.turn(refuseIfLate, waiting, press) else press()
    }

    /** `"network_adb":{…}` for the status document. The owner's switch can immediately release a held lease. */
    fun statusJson(): String =
        "{\"managed\":$managed,\"owner_switch_wait_s\":${if (managed) "0" else "null"}}"

    interface Owner {
        /** Ends a held lease now so ADB reopens; true once the helper no longer holds it. Only in a [turn]. */
        fun release(): Boolean
        /** Arms the lease now when the owner wants it held. Never ends a lease. Only in a [turn]. */
        fun reconcile()
        /** Runs the owner's [press] in its turn on the lease's queue (see [ManagedNetworkAdb.turn]). */
        fun <T> turn(refuseIfLate: Boolean, waiting: T, press: () -> T): T
    }
}
