package io.panelassistant.android.util

import java.util.UUID
import kotlinx.coroutines.Job

/**
 * Process-wide ownership and progress for destructive control-plane operations. HTTP, Home Assistant, and scheduled
 * callers all acquire the same single slot before installs, uninstall, repair, or restore; the web UI polls
 * GET /api/v1/install/status for the current owner and result.
 */
object InstallProgress {
    class Ticket internal constructor(internal val id: Long)
    class ConfigMutationTicket internal constructor(internal val id: Long)

    enum class Outcome(val wireValue: String) {
        SUCCEEDED("succeeded"),
        PARTIAL("partial"),
        FAILED("failed"),
        SKIPPED("skipped"),
        ROLLED_BACK("rolled_back"),
        ROLLBACK_FAILED("rollback_failed"),
    }

    /** Fixed-shape, bounded machine result for multi-component control-plane operations. Details are
     * deliberately short and optional: this status endpoint must never become a path for bundle data,
     * credentials, entity ids, or other request-controlled payloads. */
    data class ComponentResult(
        val status: Outcome,
        val items: Int? = null,
        val detail: String = "",
        val presentation: InstallPresentation? = null,
    )

    data class OperationResult(
        val status: Outcome,
        val config: ComponentResult? = null,
        val profiles: ComponentResult? = null,
        val companion: ComponentResult? = null,
        val rollback: ComponentResult? = null,
        /** Imported wake words a restore carried; absent when the backup held none. */
        val wakeWords: ComponentResult? = null,
        /** Admitted durable state and owner choices, with withheld/failed values accounted separately. */
        val state: ComponentResult? = null,
        /** The operation never finished: the app process ended part way, and a later process reports it. */
        val interrupted: Boolean = false,
    )

    data class PresentationSnapshot(
        val generation: Long,
        val running: Boolean,
        val component: String,
        val message: String,
        val presentation: InstallPresentation?,
    )

    @Volatile var running: Boolean = false; private set
    @Volatile var component: String = ""; private set
    @Volatile var message: String = ""; private set
    @Volatile private var presentation: InstallPresentation? = null
    @Volatile private var result: OperationResult? = null
    private var apkAttemptId: UUID? = null
    private var generation = 0L
    private var active: Ticket? = null
    private var activeConfigMutation: ConfigMutationTicket? = null
    private var restoreInterrupted: Boolean? = false

    /**
     * Told after every claim or release of the visible operation lane, outside this object's monitor.
     * The service republishes the Home Assistant update entities' progress from it; this object stays transport-free.
     */
    @Volatile var observer: (() -> Unit)? = null

    private fun notifyObserver() {
        observer?.let { runCatching { it() } }
    }

    /** Claim the operation lane for [component]. Returns null if another owner is already in flight. */
    fun start(component: String, presentation: InstallPresentation? = null): Ticket? {
        val ticket = startLocked(component, presentation) ?: return null
        notifyObserver()
        return ticket
    }

    @Synchronized
    private fun startLocked(
        component: String,
        presentation: InstallPresentation?,
    ): Ticket? {
        if (running || activeConfigMutation != null) return null
        val ticket = Ticket(++generation)
        active = ticket
        this.component = component
        this.message = "Working…"
        this.presentation = presentation
        this.result = null
        this.apkAttemptId = null
        this.running = true
        return ticket
    }

    /**
     * Claim the same process-wide operation lane for an ordinary Configure mutation without exposing it
     * as an install/restore progress operation. A destructive operation already in flight must make the
     * save fail visibly rather than apply a value that the older operation then restores from its archive.
     */
    @Synchronized
    fun startConfigMutation(): ConfigMutationTicket? {
        if (running || activeConfigMutation != null) return null
        return ConfigMutationTicket(++generation).also { activeConfigMutation = it }
    }

    /** Release a Configure claim only when [ticket] still owns it. */
    @Synchronized
    fun finishConfigMutation(ticket: ConfigMutationTicket) {
        if (activeConfigMutation == ticket) {
            activeConfigMutation = null
            claimReleases.value++
        }
    }

    private val claimReleases = kotlinx.coroutines.flow.MutableStateFlow(0L)

    /** Counts each release of the process-wide claim, so a settings write turned away can wait for the next. */
    val releases: kotlinx.coroutines.flow.StateFlow<Long> get() = claimReleases

    /** Keep a short filesystem commit outside any install, restore, or Configure mutation. */
    @Synchronized
    internal fun <T> whileIdle(action: () -> T): T? =
        if (running || activeConfigMutation != null) null else action()

    /** Identify a claimed staged APK independently of its commit authority. */
    @Synchronized
    internal fun identifyApkAttempt(ticket: Ticket): UUID {
        check(active == ticket)
        return UUID.randomUUID().also { apkAttemptId = it }
    }

    /** Verify an explicitly threaded operation ticket without exposing the current owner. */
    @Synchronized
    fun owns(ticket: Ticket): Boolean = running && active == ticket

    /** One coherent progress read so native consumers cannot pair one operation's prose with another's metadata. */
    @Synchronized
    fun presentationSnapshot(): PresentationSnapshot =
        PresentationSnapshot(generation, running, component, message, presentation)

    /**
     * Replace the running operation's prose and presentation, for a stage the caller reaches inside it
     * (Android's install confirmation waiting for a tap). The slot is single-owner, so the running
     * operation is the caller's; nothing changes when no operation runs.
     */
    fun presentRunning(message: String, presentation: InstallPresentation) {
        if (presentRunningLocked(message, presentation)) notifyObserver()
    }

    @Synchronized
    private fun presentRunningLocked(message: String, presentation: InstallPresentation): Boolean {
        if (!running) return false
        this.message = message
        this.presentation = presentation
        return true
    }

    /** Record [result] only if [ticket] still owns the single progress slot. */
    fun finish(
        ticket: Ticket,
        result: String,
        structured: OperationResult? = null,
        presentation: InstallPresentation? = null,
        clearsInterruptedRestore: Boolean = false,
    ) {
        if (finishLocked(ticket, result, structured, presentation, clearsInterruptedRestore)) notifyObserver()
    }

    @Synchronized
    private fun finishLocked(
        ticket: Ticket,
        result: String,
        structured: OperationResult?,
        presentation: InstallPresentation?,
        clearsInterruptedRestore: Boolean,
    ): Boolean {
        if (active != ticket) return false
        if (clearsInterruptedRestore) restoreInterrupted = false
        this.message = result
        this.result = structured
        this.presentation = presentation
        this.running = false
        this.active = null
        claimReleases.value++
        return true
    }

    @Synchronized
    internal fun hasInterruptedRestore(): Boolean = restoreInterrupted == true

    @Synchronized
    internal fun isRestoreJournalUnavailable(): Boolean = restoreInterrupted == null

    @Synchronized
    internal fun reportRestoreJournalAvailability(available: Boolean) {
        if (restoreInterrupted != true) restoreInterrupted = if (available) false else null
    }

    /**
     * Report the restore an earlier process left unfinished. Nothing changes while an operation runs.
     * The interruption flag outlives the visible result, which belongs to the latest operation.
     */
    fun reportRestoreInterrupted(
        result: String,
        structured: OperationResult,
        presentation: InstallPresentation,
    ): Boolean = reportRestoreInterruptedLocked(result, structured, presentation)
        .also { if (it) notifyObserver() }

    @Synchronized
    private fun reportRestoreInterruptedLocked(
        result: String,
        structured: OperationResult,
        presentation: InstallPresentation,
    ): Boolean {
        if (running || activeConfigMutation != null) return false
        this.component = "Restore"
        this.apkAttemptId = null
        this.message = result
        this.result = structured
        this.presentation = presentation
        restoreInterrupted = true
        return true
    }

    /** Ensure cancellation before a launched body begins cannot strand the process-global slot busy. */
    fun finishOnFailure(ticket: Ticket, job: Job): Job = job.also {
        it.invokeOnCompletion { cause ->
            if (cause != null) finish(
                ticket,
                "cancelled",
                presentation = InstallPresentation("operation-cancelled"),
            )
        }
    }

    @Synchronized
    fun json(): String = buildString {
        append("{\"running\":").append(running)
        append(",\"component\":").append(Json.str(component))
        append(",\"message\":").append(Json.str(message))
        apkAttemptId?.let { append(",\"attempt_id\":").append(Json.str(it.toString())) }
        append(",\"restore_interrupted\":").append(restoreInterrupted)
        presentation?.let { append(",\"presentation\":").append(it.json()) }
        result?.let { append(",\"result\":").append(resultJson(it)) }
        append('}')
    }

    private fun resultJson(result: OperationResult): String = buildString {
        append("{\"status\":").append(Json.str(result.status.wireValue))
        result.config?.let { append(",\"config\":").append(componentJson(it)) }
        result.profiles?.let { append(",\"profiles\":").append(componentJson(it)) }
        result.companion?.let { append(",\"companion\":").append(componentJson(it)) }
        result.rollback?.let { append(",\"rollback\":").append(componentJson(it)) }
        result.wakeWords?.let { append(",\"wake_words\":").append(componentJson(it)) }
        result.state?.let { append(",\"state\":").append(componentJson(it)) }
        if (result.interrupted) append(",\"interrupted\":true")
        append('}')
    }

    private fun componentJson(result: ComponentResult): String = buildString {
        append("{\"status\":").append(Json.str(result.status.wireValue))
        result.items?.let { append(",\"items\":").append(it.coerceAtLeast(0)) }
        if (result.detail.isNotBlank()) append(",\"detail\":").append(Json.str(result.detail.take(MAX_DETAIL_CHARS)))
        result.presentation?.let { append(",\"presentation\":").append(it.json()) }
        append('}')
    }


    private const val MAX_DETAIL_CHARS = 256
}
