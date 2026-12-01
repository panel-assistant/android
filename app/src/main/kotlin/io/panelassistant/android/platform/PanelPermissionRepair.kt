package io.panelassistant.android.platform

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import io.panelassistant.android.AppIdentity
import io.panelassistant.android.camera.CameraCapabilityReason
import io.panelassistant.android.control.Su
import io.panelassistant.android.util.HelperClient

/** Repair installer omissions before the service constructs its feature owners. */
internal object PanelPermissionRepair {
    enum class Grant(val wire: String) {
        NOTIFICATIONS("notifications"), WRITESETTINGS("write_settings"), OVERLAY("overlay"),
        ACCESSIBILITY("accessibility"), MICROPHONE("microphone"), CAMERA("camera"),
    }
    enum class State(val wire: String) {
        HELD("held"), MISSING("missing"), NOT_REQUIRED("not_required"), UNREADABLE("unreadable"),
    }
    enum class Outcome { HELD, CLAIMED, NO_HELPER, REFUSED, UNREADABLE }

    /** Below Android 13 notifications are granted at install. Also used during package migration. */
    fun notificationsHeld(sdkInt: Int, granted: () -> Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.TIRAMISU || granted()

    fun accessibilityHeld(packageName: String, services: String?, enabled: Boolean): Boolean {
        val component = AppIdentity.component(packageName, ".input.PanelAccessibilityService")
        val fullComponent = "$packageName/${AppIdentity.CODE_PACKAGE}.input.PanelAccessibilityService"
        return enabled && services.orEmpty().split(':').any { it == component || it == fullComponent }
    }

    /** Feature metadata can prove hardware while early camera enumeration is still unavailable. */
    fun cameraRequired(reason: CameraCapabilityReason, hardwareFeature: Boolean?): Boolean? = when {
        reason.capable -> true
        reason != CameraCapabilityReason.UNDETERMINED -> false
        hardwareFeature == true -> true
        else -> null // An unanswered enumeration is not proof that the hardware is absent.
    }

    fun repair(context: Context, hasMicrophone: Boolean, cameraReason: CameraCapabilityReason) {
        repair(Build.VERSION.SDK_INT, hasMicrophone, cameraRequired(context, cameraReason),
            { granted(context, it) }, HelperClient, context.packageName, Su,
            repairAccessibility = {
                if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
                    reenableAccessibility(context.packageName,
                        { Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) },
                        { Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, it) },
                        { Thread.sleep(1500L) },
                    )
                }
            },
        ).forEach { (grant, outcome) ->
            when (outcome) {
                Outcome.HELD -> Unit
                Outcome.CLAIMED -> Log.i(TAG, "${grant.name.lowercase()} permission repaired")
                else -> Log.w(TAG, "${grant.name.lowercase()} permission not repaired (${outcome.name.lowercase()}); dependent features remain unavailable")
            }
        }
    }

    /** Fresh readback, independent of feature settings, capture and privileged repair availability. */
    fun observe(context: Context, hasMicrophone: Boolean, cameraReason: CameraCapabilityReason): Map<Grant, State> =
        observe(Build.VERSION.SDK_INT, hasMicrophone, cameraRequired(context, cameraReason)) { granted(context, it) }

    private fun cameraRequired(context: Context, reason: CameraCapabilityReason): Boolean? =
        cameraRequired(reason, if (reason == CameraCapabilityReason.UNDETERMINED) {
            runCatching { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }.getOrNull()
        } else null)

    private fun granted(context: Context, grant: Grant): Boolean = when (grant) {
        Grant.NOTIFICATIONS -> context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        Grant.MICROPHONE -> context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        Grant.CAMERA -> context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        Grant.WRITESETTINGS -> Settings.System.canWrite(context)
        Grant.OVERLAY -> Settings.canDrawOverlays(context)
        Grant.ACCESSIBILITY -> accessibilityHeld(
            context.packageName,
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1,
        )
    }

    fun observe(
        sdkInt: Int,
        hasMicrophone: Boolean,
        hasCamera: Boolean?,
        granted: (Grant) -> Boolean,
    ): Map<Grant, State> = Grant.entries.associateWith { grant ->
        observe(grant, required(sdkInt, hasMicrophone, hasCamera, grant), granted)
    }

    private fun required(sdkInt: Int, hasMicrophone: Boolean, hasCamera: Boolean?, grant: Grant): Boolean? =
        when (grant) {
            Grant.NOTIFICATIONS -> sdkInt >= Build.VERSION_CODES.TIRAMISU
            Grant.MICROPHONE -> hasMicrophone
            Grant.CAMERA -> hasCamera
            else -> true
        }

    private fun observe(grant: Grant, required: Boolean?, granted: (Grant) -> Boolean): State =
        when (required) {
            false -> State.NOT_REQUIRED
            null -> State.UNREADABLE
            true -> observe(grant, granted)
        }

    private fun observe(grant: Grant, granted: (Grant) -> Boolean): State =
        when (runCatching { granted(grant) }.getOrNull()) {
            true -> State.HELD
            false -> State.MISSING
            null -> State.UNREADABLE
        }

    /** All six fields are present; incomplete observations never imply a held or inapplicable grant. */
    fun statusJson(states: Map<Grant, State>): String = Grant.entries.joinToString(",", "{", "}") {
        "\"${it.wire}\":\"${(states[it] ?: State.UNREADABLE).wire}\""
    }

    /**
     * Only an observed missing grant is submitted. Re-reading Android, rather than trusting an OK,
     * proves the repair; an unreadable state or a refused grant leaves the rest of startup running.
     * Camera/microphone access does not enable their features or open either device.
     *
     * Accessibility first uses the app's commissioned secure-settings grant to retry a crashed bind.
     * The direct route runs on the existing startup IO lane; no new recovery owner or thread.
     * Accessibility alone falls back to [root] when the helper cannot grant it: a helper installed
     * before the 0.9.10 package move writes only the pre-move class, and the app cannot always replace
     * that helper, while su is held on most panels. The other grants stay helper-only.
     */
    fun repair(
        sdkInt: Int,
        hasMicrophone: Boolean,
        hasCamera: Boolean?,
        granted: (Grant) -> Boolean,
        helper: Daemon,
        packageName: String,
        root: RootShell? = null,
        repairAccessibility: (() -> Unit)? = null,
    ): Map<Grant, Outcome> = Grant.entries.filter { required(sdkInt, hasMicrophone, hasCamera, it) != false }
        .associateWith { grant ->
            when (observe(grant, required(sdkInt, hasMicrophone, hasCamera, grant), granted)) {
                State.HELD, State.NOT_REQUIRED -> Outcome.HELD
                State.UNREADABLE -> Outcome.UNREADABLE
                State.MISSING -> {
                    if (grant == Grant.ACCESSIBILITY) runCatching { repairAccessibility?.invoke() }
                    val reply = if (grant != Grant.ACCESSIBILITY || observe(grant, granted) == State.MISSING) {
                        runCatching { helper.sendLong("GRANT $packageName ${grant.name}", TIMEOUT_MS) }.getOrNull()
                    } else null
                    // A lost reply may still have granted it. Android's readback remains the authority.
                    if (grant == Grant.ACCESSIBILITY && root != null && observe(grant, granted) == State.MISSING &&
                        root.available()
                    ) {
                        grantAccessibilityAsRoot(root, packageName)
                    }
                    when (observe(grant, granted)) {
                        State.HELD -> Outcome.CLAIMED
                        State.UNREADABLE -> Outcome.UNREADABLE
                        else -> if (reply == DaemonLongResult.NotSubmitted) Outcome.NO_HELPER else Outcome.REFUSED
                    }
                }
            }
        }

    /** Android clears its crashed-service exclusion when this component leaves the enabled set. */
    internal fun reenableAccessibility(
        packageName: String,
        read: () -> String?,
        write: (String) -> Boolean,
        awaitRemoval: () -> Unit,
    ) {
        val component = "$packageName/${AppIdentity.CODE_PACKAGE}.input.PanelAccessibilityService"
        fun entries() = read().orEmpty().split(':').filter { it.isNotBlank() }
        val before = entries()
        val absent = before.none { accessibilityHeld(packageName, it, true) }
        if (absent && !write((before + component).joinToString(":"))) return
        try {
            // Force-stop can remove the enabled entry while retaining Android's crashed exclusion.
            // Let Android observe an addition first, so the following removal is a real transition.
            if (absent) awaitRemoval()
            val others = entries().filterNot { accessibilityHeld(packageName, it, true) }
            if (!write(others.joinToString(":"))) return
            awaitRemoval()
        } finally {
            // Re-read after the gap: another service may have been enabled while ours was removed.
            val current = entries()
            if (current.none { accessibilityHeld(packageName, it, true) }) {
                write((current + component).joinToString(":"))
            }
        }
    }

    /**
     * Puts this app's service back after something removed it from Android's list while the app runs.
     * Append only: every other entry stays as Android lists it, and the startup remove-and-add toggle
     * is not run, so the restore's own write cannot remove anything. Android enables accessibility
     * itself once the list names a bound service. The helper and su are the fallbacks [repair] uses.
     */
    fun restoreAccessibility(context: Context, admitted: () -> Boolean): Outcome {
        val resolver = context.contentResolver
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val read = { Settings.Secure.getString(resolver, key) }
        return restoreAccessibility(
            context.packageName,
            listed = { accessibilityHeld(context.packageName, read(), true) },
            ownRead = read.takeIf {
                context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
                    PackageManager.PERMISSION_GRANTED
            },
            ownPut = { Settings.Secure.putString(resolver, key, it) },
            helper = HelperClient,
            root = Su,
            admitted = admitted,
        )
    }

    fun restoreAccessibility(
        packageName: String,
        listed: () -> Boolean,
        ownRead: (() -> String?)?,
        ownPut: (String) -> Boolean,
        helper: Daemon,
        root: RootShell?,
        admitted: () -> Boolean,
    ): Outcome {
        fun listedNow() = runCatching(listed).getOrNull()
        when (listedNow()) {
            true -> return Outcome.HELD
            null -> return Outcome.UNREADABLE
            false -> Unit
        }
        // Reads can block, and teardown or Guard DB maintenance may start meanwhile, so admission is
        // read after each read and immediately before each write is dispatched, on every route.
        fun missing() = listedNow() == false && admitted()
        if (ownRead != null) runCatching { appendAccessibility(packageName, ownRead) { admitted() && ownPut(it) } }
        val reply = if (missing()) {
            // The helper's identity handshake blocks too; admission is read again just before GRANT goes out.
            runCatching { helper.sendLong("GRANT $packageName ${Grant.ACCESSIBILITY.name}", TIMEOUT_MS, admitted) }.getOrNull()
        } else null
        if (missing() && root != null && root.available()) grantAccessibilityAsRoot(root, packageName, admitted)
        return when (listedNow()) {
            true -> Outcome.CLAIMED
            null -> Outcome.UNREADABLE
            false -> if (reply == DaemonLongResult.NotSubmitted) Outcome.NO_HELPER else Outcome.REFUSED
        }
    }

    /** Adds this app's component to the list unless it is already there; nothing else changes. */
    internal fun appendAccessibility(packageName: String, read: () -> String?, write: (String) -> Boolean): Boolean {
        val entries = read().orEmpty().split(':').filter { it.isNotBlank() && it != "null" }
        if (entries.any { accessibilityHeld(packageName, it, true) }) return false
        val component = "$packageName/${AppIdentity.CODE_PACKAGE}.input.PanelAccessibilityService"
        return write((entries + component).joinToString(":"))
    }

    /**
     * The helper's GRANT ACCESSIBILITY over su: a read-modify-write of the shared list that appends
     * this app's component, then enables accessibility. A list it cannot account for is not written
     * back, which also keeps every value free of shell metacharacters.
     */
    internal fun grantAccessibilityAsRoot(
        root: RootShell,
        packageName: String,
        admitted: () -> Boolean = { true },
    ): Boolean {
        val component = "$packageName/${AppIdentity.CODE_PACKAGE}.input.PanelAccessibilityService"
        // Every su call can block, so admission is read again right before each write.
        val current = root.runOutput("settings get secure enabled_accessibility_services")?.trim() ?: return false
        val entries = if (current.isEmpty() || current == "null") emptyList() else current.split(':')
        if (!(entries + component).all(ACCESSIBILITY_ENTRY::matches)) return false
        if (component !in entries && (!admitted() ||
            !root.run("settings put secure enabled_accessibility_services ${(entries + component).joinToString(":")}"))
        ) return false
        return admitted() && root.run("settings put secure accessibility_enabled 1")
    }

    private val ACCESSIBILITY_ENTRY = Regex("[A-Za-z0-9._/-]+")
    private const val TIMEOUT_MS = 30_000L
    private const val TAG = "ha-paneld/permissions"
}
