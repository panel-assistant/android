package io.panelassistant.android.util

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android's package installer for self-updates (silent where Android allows) and for reviewed uploads on helper-only panels. */
internal object ConfirmedSelfInstaller {
    private const val TAG = "ha-paneld/install"
    private const val VERIFIER_REFUSAL = "INSTALL_FAILED_VERIFICATION_FAILURE"
    private const val ACTION_PREFIX = "io.panelassistant.android.CONFIRMED_INSTALL."

    /** How long the confirmation may wait for a tap before the session is abandoned. */
    internal const val CONFIRMATION_TIMEOUT_MS = 5L * 60L * 1000L

    /** Before Android 12 a device/profile owner can commit without a prompt and cannot request one.
     * Keep unattended self-updates, but never submit a reviewed third-party APK with that authority. */
    fun available(context: Context, otherPackage: Boolean = false): Boolean = runCatching {
        if (!context.packageManager.canRequestPackageInstalls()) return@runCatching false
        if (!otherPackage || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return@runCatching true
        val policy = context.getSystemService(DevicePolicyManager::class.java) ?: return@runCatching false
        !policy.isDeviceOwnerApp(context.packageName) && !policy.isProfileOwnerApp(context.packageName) &&
            context.checkSelfPermission(android.Manifest.permission.INSTALL_PACKAGES) != PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * What this session asks of the person at the panel. From Android 12 an app that declares
     * `UPDATE_PACKAGES_WITHOUT_USER_ACTION` may update itself with no prompt, whoever installed it. Android
     * still asks when one of its other conditions fails (another installer owns the app's updates, the
     * update targets an SDK Android now considers old, or the app updated itself silently moments before;
     * this route is offered only while the install-unknown-apps permission is on); the session then reports
     * `STATUS_PENDING_USER_ACTION`, and [follow] shows the confirmation as before. Every other package is
     * always confirmed. Null before Android 12, which has no such setting.
     */
    internal fun requestedUserAction(selfUpdate: Boolean, sdkInt: Int): Int? = when {
        sdkInt < Build.VERSION_CODES.S -> null
        selfUpdate -> PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
        else -> PackageInstaller.SessionParams.USER_ACTION_REQUIRED
    }

    /** One report from the package installer: [status] is a `PackageInstaller.STATUS_*` value. */
    internal data class SessionReport(val status: Int, val message: String?, val confirmation: Intent? = null)

    /** What a report means for the waiting install. */
    internal sealed interface Step {
        /** Android asks the person at the panel; show its confirmation and keep waiting. */
        data class Confirm(val confirmation: Intent?) : Step
        data class Done(val outcome: InstallOutcome) : Step
    }

    internal fun classify(report: SessionReport): Step = when (report.status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> Step.Confirm(report.confirmation)
        PackageInstaller.STATUS_SUCCESS -> Step.Done(InstallOutcome.Succeeded)
        // Android reports both a Cancel tap and a package verifier's rejection as aborted (a Meta
        // Portal's verifier refuses every app not signed by Meta). Only its code tells them apart;
        // without that code the message names both. Panel Assistant reads the wording of both
        // messages and the code, and releases before this one already know "install blocked".
        PackageInstaller.STATUS_FAILURE_ABORTED -> Step.Done(
            InstallOutcome.Retryable(
                if (VERIFIER_REFUSAL in report.message.orEmpty()) {
                    "install blocked on the panel (Android's package verifier refused it: $VERIFIER_REFUSAL)"
                } else {
                    "update not installed: cancelled on the panel or refused by its package verifier" +
                        report.message?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                },
            ),
        )
        PackageInstaller.STATUS_FAILURE_STORAGE -> Step.Done(
            InstallOutcome.Retryable("install failed: insufficient storage (${report.message.orEmpty()})", noSpace = true),
        )
        PackageInstaller.STATUS_FAILURE_BLOCKED -> Step.Done(
            InstallOutcome.Retryable("install blocked on the panel (${report.message.orEmpty()})"),
        )
        PackageInstaller.STATUS_FAILURE_CONFLICT,
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
        PackageInstaller.STATUS_FAILURE_INVALID -> Step.Done(
            InstallOutcome.Rejected("install failed (${report.message.orEmpty()})"),
        )
        else -> Step.Done(InstallOutcome.Retryable("install failed (${report.message.orEmpty()})"))
    }

    /**
     * Follow one committed session to its end. A confirmation request is always shown, so a person at the
     * panel can press Install even when the accessibility service cannot. When [canPressItself] says the
     * service was not connected as Android asked, a session nobody confirms ends with a message saying how
     * to make the next attempt go through with nobody at the panel. Otherwise each request first calls [beforeConfirmation] (the caller lets state
     * writes resume, since the answer may take minutes), is shown through [showConfirmation] and announced
     * through [onAwaitingConfirmation] once, so a person at the panel or the service can confirm it; a
     * session not confirmed within [timeoutMs] ends as retryable, its message saying only what the app
     * observed: whether Android asked at all. On success Android usually replaces this process before the
     * report arrives. A reported success counts only when [successConfirmed] sees the new version installed,
     * so a report that did not come from a finished install can never hold the caller's success-only state.
     * [onAnswered] hears the session's final report, after which Android's prompt is no longer waiting.
     */
    internal suspend fun follow(
        reports: ReceiveChannel<SessionReport>,
        beforeConfirmation: () -> Unit,
        showConfirmation: (Intent?) -> Boolean,
        onAwaitingConfirmation: () -> Unit,
        successConfirmed: () -> Boolean,
        canPressItself: () -> Boolean,
        promptReachable: () -> Boolean = { true },
        timeoutMs: Long = CONFIRMATION_TIMEOUT_MS,
        onAnswered: () -> Unit = {},
    ): InstallOutcome {
        var asked = false
        var serviceConnected = true
        return withTimeoutOrNull(timeoutMs) {
            for (report in reports) {
                when (val step = classify(report)) {
                    is Step.Done -> {
                        onAnswered()
                        return@withTimeoutOrNull if (
                            step.outcome == InstallOutcome.Succeeded && !runCatching(successConfirmed).getOrDefault(false)
                        ) {
                            InstallOutcome.Retryable("install reported success but the new version is not installed")
                        } else {
                            step.outcome
                        }
                    }
                    is Step.Confirm -> {
                        if (!asked) serviceConnected = runCatching(canPressItself).getOrDefault(false)
                        // Android would drop the start without an error: say so now rather than wait for a press.
                        // Asked on the first request only: by a later one the prompt itself covers this app.
                        if (!asked && !runCatching(promptReachable).getOrDefault(true)) {
                            return@withTimeoutOrNull InstallOutcome.Retryable(PROMPT_UNREACHABLE)
                        }
                        beforeConfirmation()
                        if (!showConfirmation(step.confirmation)) {
                            return@withTimeoutOrNull InstallOutcome.Retryable(
                                "update not confirmed: the panel could not show Android's install confirmation",
                            )
                        }
                        if (!asked) {
                            asked = true
                            onAwaitingConfirmation()
                        }
                    }
                }
            }
            InstallOutcome.Retryable("install failed: the package installer stopped reporting")
        } ?: if (asked && !serviceConnected) {
            InstallOutcome.Retryable(UNATTENDED_WITHOUT_SERVICE)
        } else if (asked) {
            InstallOutcome.Retryable(
                "update not confirmed on the panel in time: the panel asked Android to show its install prompt " +
                    "and no press of Install was reported within ${CONFIRMATION_TIMEOUT_MS / 60_000L} minutes. " +
                    "Start the update again when someone at the panel can press Install.",
            )
        } else {
            InstallOutcome.Retryable("update not started: Android never asked the panel to confirm the install")
        }
    }

    /**
     * Whether Android lets this app put the confirmation on screen from where it stands. From Android 10 a start
     * from an app in the background is dropped without an error unless the app shows a window, holds the
     * "Display over other apps" grant, or its accessibility service is bound (all measured on an Android 10
     * emulator: the abort, the overlay exemption, the bound-service exemption and the visible dashboard).
     * Anything not known to be blocked counts as reachable, so the prompt is never withheld from a person who
     * could have seen it.
     */
    internal fun promptReachable(sdkInt: Int, appVisible: Boolean, overlayGranted: Boolean, serviceConnected: Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.Q || appVisible || overlayGranted || serviceConnected

    /**
     * A screen that went to sleep on this app still counts as showing it: Android 10 then starts the prompt, and
     * it is on screen at wake. Asleep behind another app the start is dropped, as it is awake (both measured).
     */
    internal fun onScreen(foreground: Boolean, interactive: Boolean, stoppedBySleep: Boolean): Boolean =
        foreground || (!interactive && stoppedBySleep)

    /** Whether this app's last activity to leave the screen left because the screen slept, not for another app. */
    @Volatile
    private var stoppedBySleep = false

    /** Record why this app's activities leave the screen; called once, from the application. */
    fun watchActivities(app: Application) {
        val power = app.getSystemService(PowerManager::class.java)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                started++
                stoppedBySleep = false
            }
            override fun onActivityStopped(activity: Activity) {
                if (--started <= 0) stoppedBySleep = power?.isInteractive == false
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** Android would not show the prompt, so nobody could have pressed it. */
    internal const val PROMPT_UNREACHABLE =
        "update not confirmed: Android's install prompt was not opened, because Panel Assistant was not on the " +
            "panel's screen. Turn on Panel Assistant in the panel's Accessibility settings, or open Panel Assistant " +
            "on the panel, then start the update again."

    /** Whether one of this app's activities is visible (Android ranks its process as foreground only then) or was when the screen slept. */
    private fun appVisible(context: Context): Boolean = runCatching {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        onScreen(
            state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
            context.getSystemService(PowerManager::class.java).isInteractive,
            stoppedBySleep,
        )
    }.getOrDefault(true)

    /** A confirmation nobody pressed, which nothing on the panel could press while nobody stood at it. */
    internal val UNATTENDED_WITHOUT_SERVICE =
        "update not confirmed on the panel in time: the panel asked Android to show its install prompt and no " +
            "press of Install was reported within ${CONFIRMATION_TIMEOUT_MS / 60_000L} minutes. Panel Assistant's " +
            "accessibility service was not connected, so nothing could press Install without someone at the panel. " +
            "Turn on Panel Assistant in the panel's Accessibility settings, or have someone at the panel press " +
            "Install, then start the update again."

    /**
     * [follow] a committed session; if it ends without success, abandon it and wait until Android no
     * longer holds it. Android defers an abandon that arrives during the final install, and that install
     * can still replace the app, so the caller's state fence must outlast the session. The wait cannot be
     * cancelled, and it ends only once [sessionExists] answers false: a lookup that fails proves nothing
     * about the session, so it counts as still present and is asked again.
     *
     * Android leaves an abandoned session's prompt on screen, where Install can no longer install anything.
     * When the session ends with its shown prompt still unanswered (timeout, failure or cancellation), the
     * screen goes back through [returnScreen] once the session has gone. It brings the configured surface
     * forward and closes nothing, so a prompt another app shows stays where it is.
     */
    internal suspend fun followCommitted(
        reports: ReceiveChannel<SessionReport>,
        beforeConfirmation: () -> Unit,
        showConfirmation: (Intent?) -> Boolean,
        onAwaitingConfirmation: () -> Unit,
        successConfirmed: () -> Boolean,
        canPressItself: () -> Boolean,
        abandon: () -> Unit,
        sessionExists: () -> Boolean,
        promptReachable: () -> Boolean = { true },
        returnScreen: () -> Unit,
        timeoutMs: Long = CONFIRMATION_TIMEOUT_MS,
    ): InstallOutcome {
        var outcome: InstallOutcome? = null
        var promptWaiting = false
        try {
            outcome = follow(
                reports = reports,
                beforeConfirmation = beforeConfirmation,
                showConfirmation = { confirmation -> showConfirmation(confirmation).also { if (it) promptWaiting = true } },
                onAwaitingConfirmation = onAwaitingConfirmation,
                successConfirmed = successConfirmed,
                canPressItself = canPressItself,
                promptReachable = promptReachable,
                timeoutMs = timeoutMs,
                onAnswered = { promptWaiting = false },
            )
            return outcome
        } finally {
            if (outcome != InstallOutcome.Succeeded) abandonAndAwaitEnd(abandon, sessionExists)
            if (promptWaiting) runCatching(returnScreen).onFailure { Log.w(TAG, "could not return to the configured surface", it) }
        }
    }

    /** Brings the panel's configured surface (dashboard or Panel admin) back in front; set by the service. */
    @Volatile
    internal var configuredSurface: () -> Unit = {}

    internal suspend fun abandonAndAwaitEnd(
        abandon: () -> Unit,
        sessionExists: () -> Boolean,
        pollMs: Long = SESSION_END_POLL_MS,
    ) = withContext(NonCancellable) {
        runCatching(abandon)
        while (runCatching(sessionExists).getOrDefault(true)) delay(pollMs)
    }

    private const val SESSION_END_POLL_MS = 500L

    /**
     * Status reports are delivered on their own thread. While the state fence is held a dashboard write
     * on the main thread waits for it, and the report that releases the fence must not wait behind it.
     */
    private val reportThread: HandlerThread by lazy { HandlerThread("ha-paneld-install-status").apply { start() } }

    /**
     * Only the app's own status PendingIntent may report on a session. Android sends that broadcast with
     * this app's identity, which holds [STATUS_BROADCAST_PERMISSION]; another app (or the shell) does not,
     * so it cannot forge a success or a confirmation for a session id it can see. Android 13 and later
     * also refuse every outside sender to a non-exported receiver.
     */
    private fun registerStatusReceiver(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        val scheduler = Handler(reportThread.looper)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, STATUS_BROADCAST_PERMISSION, scheduler, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, STATUS_BROADCAST_PERMISSION, scheduler)
        }
    }

    /** The signature-level permission the manifest declares and this app holds. */
    internal const val STATUS_BROADCAST_PERMISSION = "io.panelassistant.android.permission.INSTALL_STATUS"

    /**
     * A confirmation is shown only when it opens a system app (Android's package installer), never an
     * arbitrary activity named in a report. [resolvedAppFlags] are the `ApplicationInfo.flags` of the app
     * the Intent resolves to, or null when it resolves to nothing.
     */
    internal fun mayShowConfirmation(resolvedAppFlags: Int?): Boolean =
        resolvedAppFlags != null && resolvedAppFlags and ApplicationInfo.FLAG_SYSTEM != 0

    /**
     * The installer showing this app's own update confirmation, while it waits, so the app's accessibility
     * service may press Install for it (a rootless panel with nobody standing at it, such as a Shelly Wall
     * Display whose vendor app is device owner). Set only between showing the confirmation and the session's
     * end, and only for the system installer the confirmation resolved to; cleared once pressed.
     */
    @Volatile
    private var confirmationInstaller: String? = null

    internal fun showPanelConfirmation(selfUpdate: Boolean, installerPackage: String, launch: () -> Unit) {
        confirmationInstaller = installerPackage.takeIf { selfUpdate }
        try {
            launch()
        } catch (failure: Exception) {
            confirmationInstaller = null
            throw failure
        }
    }

    /** The installer package whose confirmation of this app's own update is waiting to be pressed, or null. */
    fun awaitingConfirmationIn(): String? = confirmationInstaller

    /** What the accessibility service last saw of the awaited prompt when it pressed nothing, for the failure log. */
    @Volatile
    private var unpressedPrompt: String? = null

    fun promptNotPressed(detail: String) {
        unpressedPrompt = detail
    }

    /** The confirmation shown by [installer] was pressed: press nothing more for this session. */
    fun confirmationPressed(installer: String) {
        if (confirmationInstaller == installer) confirmationInstaller = null
        unpressedPrompt = null
    }

    /** Whether the installed copy of the running package is now at least [versionCode]. */
    internal fun installedAtLeast(installedVersionCode: Long?, versionCode: Long): Boolean =
        installedVersionCode != null && installedVersionCode >= versionCode

    /** Write the reviewed bytes into a session bound to [targetPackage], then follow its result. */
    suspend fun install(
        context: Context,
        apk: File,
        targetPackage: String,
        expectedVersionCode: Long,
        submission: AppInstaller.InstallSubmission,
        onAwaitingConfirmation: () -> Unit,
    ): InstallOutcome {
        val selfUpdate = targetPackage == context.packageName
        if (!selfUpdate && !available(context, otherPackage = true)) {
            return InstallOutcome.Retryable("install unavailable: Android cannot request confirmation on this panel")
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(targetPackage)
            val userAction = requestedUserAction(selfUpdate, Build.VERSION.SDK_INT)
            if (userAction != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(userAction)
            setSize(apk.length())
        }
        val sessionId = runCatching { installer.createSession(params) }.getOrElse {
            return InstallOutcome.Retryable("install failed: could not open an installer session (${it.message})")
        }
        val action = ACTION_PREFIX + sessionId
        val reports = Channel<SessionReport>(Channel.UNLIMITED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                reports.trySend(
                    SessionReport(
                        status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
                        message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                        confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT),
                    ),
                )
            }
        }
        var committed = false
        var requestedFrom: String? = null
        unpressedPrompt = null
        try {
            registerStatusReceiver(context, receiver, IntentFilter(action))
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                // The status intent must stay mutable: the installer fills in its status extras.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val status = PendingIntent.getBroadcast(
                    context, sessionId, Intent(action).setPackage(context.packageName), flags,
                )
                submission.submit {
                    session.commit(status.intentSender)
                    committed = true
                }?.let { refusal ->
                    runCatching { installer.abandonSession(sessionId) }
                    return refusal
                }
            }
            val outcome = followCommitted(
                reports,
                beforeConfirmation = submission::releaseBeforeConfirmation,
                showConfirmation = { confirmation ->
                    confirmation != null && runCatching {
                        val target = confirmation.resolveActivityInfo(context.packageManager, 0)?.applicationInfo
                        if (target == null || !mayShowConfirmation(target.flags)) return@runCatching false
                        requestedFrom = target.packageName
                        showPanelConfirmation(selfUpdate, target.packageName) {
                            // An abandoned session's prompt stays in the installer's task, and Android brings that
                            // task forward instead of delivering this confirmation: clear it so this session's shows.
                            context.startActivity(
                                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                            )
                        }
                        true
                    }.getOrDefault(false)
                },
                onAwaitingConfirmation = onAwaitingConfirmation,
                successConfirmed = {
                    @Suppress("DEPRECATION")
                    val installed = context.packageManager.getPackageInfo(targetPackage, 0).let {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode else it.versionCode.toLong()
                    }
                    if (selfUpdate) installedAtLeast(installed, expectedVersionCode) else installed == expectedVersionCode
                },
                canPressItself = { io.panelassistant.android.input.PanelAccessibilityService.connected() },
                abandon = { installer.abandonSession(sessionId) },
                sessionExists = { installer.getSessionInfo(sessionId) != null },
                promptReachable = {
                    promptReachable(
                        Build.VERSION.SDK_INT,
                        appVisible(context),
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context),
                        io.panelassistant.android.input.PanelAccessibilityService.connected(),
                    )
                },
                returnScreen = { configuredSurface() },
            )
            if (outcome is InstallOutcome.Failure) {
                Log.w(TAG, "confirmed install: ${outcome.message} (prompt requested from ${requestedFrom ?: "no installer"}; accessibility: ${unpressedPrompt ?: "nothing unpressed seen"})")
            }
            return outcome
        } catch (e: Exception) {
            if (committed) {
                abandonAndAwaitEnd({ installer.abandonSession(sessionId) }, { installer.getSessionInfo(sessionId) != null })
            } else {
                runCatching { installer.abandonSession(sessionId) }
            }
            return InstallOutcome.Retryable(
                "install failed: ${e.message ?: e.javaClass.simpleName}",
                mayHaveCommitted = committed,
            )
        } finally {
            confirmationInstaller = null
            runCatching { context.unregisterReceiver(receiver) }
            reports.close()
        }
    }
}
