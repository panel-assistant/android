package io.panelassistant.android.state

import io.panelassistant.android.appVersion
import io.panelassistant.android.util.Json
import io.panelassistant.android.util.UpdateChecker

/** One catalog release resolved under the panel's current channel. */
internal data class SoftwareTarget(
    val version: String,
    /** Exact release tag, the only value an admitted install passes to the installer. */
    val tag: String,
    val releaseUrl: String,
)

/** Everything the service knows about the panel app's own version at one instant. */
internal data class SoftwareUpdateSources(
    val paneldVersion: String,
    val paneldChannel: String,
    val paneldTarget: SoftwareTarget?,
    /** The InstallProgress component label while the shared lane is running, otherwise null. */
    val runningOperation: String?,
)

/** What the panel states about its own app: the update channel's identity and observed state. Pure. */
internal object SoftwareUpdates {
    const val CHANNEL = "update_paneld"
    /** Also the [io.panelassistant.android.util.InstallProgress] component label while the app installs. */
    private const val TITLE = "Panel Assistant"
    private const val MAX_SUMMARY_CHARS = 255

    private fun channelLabel(channel: String) = if (channel == "prerelease") "Pre-release" else "Stable"

    /** [canInstall]: this panel has a verified privileged install route. */
    private fun summary(sources: SoftwareUpdateSources, canInstall: Boolean): String {
        val parts = mutableListOf("${channelLabel(sources.paneldChannel)} channel.")
        val target = sources.paneldTarget
        if (target == null) parts += "The latest release has not been checked yet."
        else {
            if (UpdateChecker.compareVersions(target.version.trim(), sources.paneldVersion.trim())?.let { it < 0 } == true)
                parts += "This build is newer than the latest release."
            if (!canInstall) parts += "This panel has no install route; update it manually."
        }
        return parts.joinToString(" ").take(MAX_SUMMARY_CHARS)
    }

    /** The update observation JSON. Omitted keys keep Home Assistant's previous value. */
    fun stateJson(sources: SoftwareUpdateSources, canInstall: Boolean): String = buildString {
        val installed = sources.paneldVersion
        append("{\"installed_version\":").append(Json.str(if (installed.isBlank()) "unknown" else appVersion(installed)))
        sources.paneldTarget?.version?.let { target ->
            // HA compares installed/latest strings for equality. The same running release must have
            // the same presentation on both sides; other releases retain their catalogue identity.
            append(",\"latest_version\":").append(Json.str(if (target == installed) appVersion(target) else target))
        }
        append(",\"title\":").append(Json.str(TITLE))
        append(",\"release_summary\":").append(Json.str(summary(sources, canInstall)))
        sources.paneldTarget?.releaseUrl?.takeIf { it.startsWith("https://") }?.let {
            append(",\"release_url\":").append(Json.str(it))
        }
        append(",\"in_progress\":").append(sources.runningOperation == TITLE)
        append('}')
    }
}
