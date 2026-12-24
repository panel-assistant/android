package io.panelassistant.android.util

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import java.io.File

/**
 * Owns one helper-backed APK install through terminal daemon reply. A current helper receives bytes
 * over the authenticated socket, so its SELinux domain never opens app-private storage. Closing that
 * socket ends source consumption even when the install outcome is unknown.
 *
 * An older helper rejects the stream verb before payload and falls back to the path-based transaction:
 * the source is then claimed into unique persistent staging and retained after an indeterminate call.
 */
internal class HelperInstallTransaction(
    private val daemon: Daemon,
    private val timeoutMs: Long = INSTALL_TIMEOUT_MS,
    private val staging: HelperInstallStaging = HelperInstallStaging.shared,
) {
    fun install(
        apk: File,
        stagingDir: File,
        strictUpgrade: Boolean = false,
        component: String = if (strictUpgrade) "webview" else "apk",
        retainSource: Boolean = false,
        replacingSelf: Boolean = false,
        beforeSubmit: (() -> InstallOutcome.Failure?)? = null,
    ): InstallOutcome {
        require(!retainSource || strictUpgrade) { "Only upgrade-only streams can retain the source" }
        fun deleteInput() {
            if (!retainSource) apk.delete()
        }

        if (!apk.isFile || apk.length() <= 0L) {
            deleteInput()
            return InstallOutcome.Retryable("install failed: invalid APK input")
        }
        var refusal: InstallOutcome.Failure? = null
        val submissionAllowed = beforeSubmit?.let { admit ->
            {
                refusal = admit()
                refusal == null
            }
        }
        val upgradeOnly = strictUpgrade || replacingSelf
        val streamVerb = if (upgradeOnly) "INSTALLSTREAMUPGRADE" else "INSTALLSTREAM"
        val size = apk.length()
        fun sendStream(verb: String): DaemonStreamResult {
            val command = "$verb $size"
            return if (submissionAllowed == null) daemon.sendFile(command, apk, timeoutMs)
            else daemon.sendFile(command, apk, timeoutMs, submissionAllowed)
        }
        // An unsupported verb accepts no bytes. Recheck live admission before the same-policy fallback.
        val reasoned = sendStream("${streamVerb}2")
        val readReason = reasoned != DaemonStreamResult.Unsupported
        var streamed = if (readReason) reasoned else sendStream(streamVerb)
        // A helper provisioned before 1.0 lacks the upgrade-only verbs, and a panel without app root cannot
        // replace it. The caller's admission refuses a downgrade and runs again before this submission.
        // The reasoned verbs arrived with the upgrade-only ones, so such a helper knows only INSTALLSTREAM.
        if (streamed == DaemonStreamResult.Unsupported && upgradeOnly && beforeSubmit != null) {
            streamed = sendStream("INSTALLSTREAM")
        }
        when (streamed) {
            is DaemonStreamResult.Reply -> {
                deleteInput()
                return daemonInstallReply(streamed.value, component, readReason)
            }
            DaemonStreamResult.NotSubmitted -> {
                deleteInput()
                return refusal ?: helperUnreachable(component)
            }
            DaemonStreamResult.Indeterminate -> {
                deleteInput()
                val detail = if (retainSource) "caller retains source" else "streamed input released"
                return indeterminate(component, detail)
            }
            DaemonStreamResult.Unsupported -> Unit
        }

        // Without a caller admission an upgrade-only install never reaches a verb that permits downgrades,
        // and the path-based verb is never used for one.
        if (upgradeOnly) {
            deleteInput()
            return InstallOutcome.Retryable("install refused: helper does not support upgrade-only installation")
        }

        val owned = staging.claim(apk, stagingDir)
            ?: return InstallOutcome.Retryable("install failed: could not claim helper staging")
        // Unsupported accepted no payload. Claiming a legacy input is still preparation: this is a
        // fresh installer submission, so authority may have changed during negotiation or staging.
        val installCommand = "INSTALL ${owned.absolutePath}"
        val result = if (submissionAllowed == null) daemon.sendLong(installCommand, timeoutMs)
            else daemon.sendLong(installCommand, timeoutMs, submissionAllowed)
        return when (result) {
            is DaemonLongResult.Reply -> {
                staging.release(owned, delete = true)
                daemonInstallReply(result.value, component, readReason = false)
            }
            DaemonLongResult.NotSubmitted -> {
                staging.release(owned, delete = true)
                refusal ?: helperUnreachable(component)
            }
            DaemonLongResult.Indeterminate -> {
                staging.release(owned, delete = false)
                indeterminate(component, "helper staging retained for safety")
            }
        }
    }

    private fun daemonInstallReply(reply: String, component: String, readReason: Boolean): InstallOutcome {
        val response = if (readReason) reply else reply.trim()
        when (response) {
            "OK" -> return InstallOutcome.Succeeded
            "BUSY" -> return InstallOutcome.Retryable(
                "install failed: daemon busy",
                FailureReason.DAEMON_BUSY.presentation(component),
            )
            "STREAMERR" -> return InstallOutcome.Retryable(
                "install failed: daemon stream staging failed",
                FailureReason.STAGING_FAILED.presentation(component),
            )
        }
        // Both stream generations report verifier failures before PackageManager receives the APK.
        // Keep the existing public reason vocabulary for paired integrations.
        when (reply) {
            "FAIL APK_REJECTED" -> return InstallOutcome.Rejected(
                "install failed: the root helper rejected the APK identity or signature",
                FailureReason.INVALID_APK.presentation(component),
            )
            "FAIL VERIFY_UNAVAILABLE" -> return InstallOutcome.Retryable(
                "install failed: the root helper could not run APK verification",
                FailureReason.STAGING_FAILED.presentation(component),
            )
        }
        val reason = if (readReason) FailureReason.fromReply(reply) else null
        // A legacy terminal ERR can follow an indeterminate PackageManager exit. Before READY,
        // the socket protocol handles ERR separately as an unsupported verb with no uploaded bytes.
        if (reason == null) return indeterminate(component, FailureReason.UNKNOWN_REPLY.description)
        val presentation = reason.presentation(component)
        val message = "install failed: ${reason.description}"
        return if (reason.durable) InstallOutcome.Rejected(message, presentation)
        else InstallOutcome.Retryable(message, presentation)
    }

    private fun helperUnreachable(component: String): InstallOutcome.Retryable = InstallOutcome.Retryable(
        "install failed: daemon unreachable",
        InstallPresentation("install-helper-unreachable", mapOf("component" to component)),
    )

    private fun indeterminate(component: String, detail: String): InstallOutcome.Retryable = InstallOutcome.Retryable(
        "install outcome unknown: $detail",
        FailureReason.UNKNOWN_REPLY.presentation(component),
        mayHaveCommitted = true,
    )

    internal enum class FailureReason(val description: String, val durable: Boolean = false) {
        NO_SPACE("insufficient free storage on the panel"),
        STAGING_FAILED("the root helper could not stage the APK"),
        UPLOAD_FAILED("the APK upload to the root helper did not complete"),
        SIGNATURE_MISMATCH("Android rejected the APK signature", durable = true),
        VERSION_DOWNGRADE("Android refused to install an older version"),
        INVALID_APK("Android rejected the APK as invalid", durable = true),
        PM_FAILED("Android could not install the APK"),
        DAEMON_BUSY("daemon busy"),
        UNKNOWN_REPLY("the root helper did not report why");

        fun presentation(component: String) = InstallPresentation(
            if (durable) "install-durable-rejection" else "install-retryable-failure",
            mapOf("component" to component, "install_reason" to name.lowercase()),
        )

        companion object {
            fun fromReply(reply: String): FailureReason? =
                entries.firstOrNull { it != DAEMON_BUSY && it != UNKNOWN_REPLY && reply == "FAIL ${it.name}" }
        }
    }

    companion object {
        internal const val INSTALL_TIMEOUT_MS = 180_000L
        internal const val STAGING_DIR = "helper-install-staging"
        internal const val STAGING_PREFIX = "hapaneld-helper-install-"
    }
}
