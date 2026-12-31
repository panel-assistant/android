package io.panelassistant.android.platform

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import io.panelassistant.android.Config
import io.panelassistant.android.preservePreviousHome
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.confirmHomeTakeover
import io.panelassistant.android.homeHandedBack
import io.panelassistant.android.homeTakeoverPending
import io.panelassistant.android.previousHomeComponent
import io.panelassistant.android.completeHomeTakeover

/** Marks [AndroidSystemEnv.dashboardHomeIntent]: the app bringing its dashboard back, not a HOME press. */
const val EXTRA_DASHBOARD_RETURN = "io.panelassistant.android.extra.DASHBOARD_RETURN"

/** A resolved activity: its package + fully-qualified class. [component] is the `am`-style "pkg/cls". */
data class ActivityRef(val pkg: String, val cls: String) {
    val component: String get() = "$pkg/$cls"
}

/**
 * The package/activity environment [io.panelassistant.android.control.SystemController] needs, seamed
 * off `android.content.Context` so the launcher / default-home / dashboard-resolution logic is
 * unit-testable without a device. All methods are the "always-allowed" PackageManager queries plus the
 * best-effort direct activity start (the pre-BAL fallback). [AndroidSystemEnv] is the real impl over a
 * Context; tests inject a fake. Privileged launches still go through [RootShell] / [Daemon].
 */
interface SystemEnv {
    /** This app's own package name (`context.packageName`). */
    val ownPackage: String

    /** True if [pkg] is installed (any package info resolvable). */
    fun isInstalled(pkg: String): Boolean

    /** The launchable component ("pkg/cls") for [pkg], or null if it has no launcher activity. */
    fun launchComponent(pkg: String): String?

    /** The component ("pkg/cls") for stock Android Settings (`com.android.settings`), falling back to
     *  resolving `Settings.ACTION_SETTINGS` inside `com.android.settings` when the ROM omits a launcher icon. */
    fun androidSettingsComponent(): String? = launchComponent("com.android.settings")

    /** All activities registered for `CATEGORY_HOME` (real launchers + kiosk apps that declare HOME). */
    fun homeActivities(): List<ActivityRef>

    /** The current default HOME activity, or null if unresolved (may be the `android` resolver). */
    fun defaultHome(): ActivityRef?

    /** Persist the original real HOME before claiming the role. Failure prevents takeover. */
    fun preservePreviousHome(): Boolean = true

    /** First setup retains ordinary Android uninstall until it has actually completed. */
    fun homeTakeoverAllowed(): Boolean = true

    fun homeTakeoverPending(): Boolean = false

    fun homeHandedBack(): Boolean = false

    /** A successful actuator alone does not acknowledge pending ownership. */
    fun acknowledgeHomeTakeover(component: String) {}

    fun previousHomeComponent(): String? = null

    /** Finish a foreign-renderer install only after observing the launcher it retained or restored. */
    fun acknowledgeRetainedHome(component: String): Boolean = true

    /** Whether Android accepted a direct start of [component] ("pkg/cls") — the pre-BAL fallback. */
    fun directStart(component: String): Boolean

    /** Whether Android accepted [AndroidSystemEnv.dashboardHomeIntent], which brings the dashboard's HOME
     *  task forward. False keeps the explicit start. */
    fun startDashboardHome(): Boolean = false

    /** Whether Android 10 to 14 let this app start an activity from the background: the overlay grant. */
    fun backgroundStartsAllowed(): Boolean = false
}

/** Real [SystemEnv] over the Android PackageManager + Context. */
class AndroidSystemEnv(
    private val context: Context,
    private val preferStockAndroidSettings: Boolean = false,
) : SystemEnv {
    private val pm get() = context.packageManager
    private fun homeIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

    /** The HOME intent, marked as the app returning to its own dashboard so the dashboard shows itself
     *  rather than routing to Panel admin as it does for a HOME press. Extras leave it a HOME intent. */
    fun dashboardHomeIntent(): Intent =
        homeIntent().putExtra(EXTRA_DASHBOARD_RETURN, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override val ownPackage: String get() = context.packageName

    override fun isInstalled(pkg: String): Boolean =
        pkg.isNotBlank() && runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess

    override fun launchComponent(pkg: String): String? =
        pm.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()

    override fun androidSettingsComponent(): String? = resolveAndroidSettingsComponent(
        preferStockAndroidSettings = preferStockAndroidSettings,
        resolveExplicit = {
            val explicit = Intent(android.provider.Settings.ACTION_SETTINGS)
                .setClassName("com.android.settings", "com.android.settings.Settings")
            pm.resolveActivity(explicit, 0)?.activityInfo?.let {
                ComponentName(it.packageName, it.name).flattenToShortString()
            }
        },
        resolvePackaged = {
            val packaged = Intent(android.provider.Settings.ACTION_SETTINGS)
                .setPackage("com.android.settings")
            pm.resolveActivity(packaged, 0)?.activityInfo?.let {
                ComponentName(it.packageName, it.name).flattenToShortString()
            }
        },
        launchPackage = { launchComponent("com.android.settings") },
    )

    override fun homeActivities(): List<ActivityRef> =
        pm.queryIntentActivities(homeIntent(), 0).map { ActivityRef(it.activityInfo.packageName, it.activityInfo.name) }

    override fun defaultHome(): ActivityRef? =
        pm.resolveActivity(homeIntent(), 0)?.activityInfo?.let { ActivityRef(it.packageName, it.name) }

    override fun homeTakeoverPending(): Boolean = Config(context).homeTakeoverPending

    override fun homeHandedBack(): Boolean = Config(context).homeHandedBack

    override fun homeTakeoverAllowed(): Boolean = Config(context).setupEverCompleted

    override fun previousHomeComponent(): String? = Config(context).previousHomeComponent

    override fun acknowledgeRetainedHome(component: String): Boolean =
        defaultHome()?.component == component && Config(context).completeHomeTakeover()

    override fun acknowledgeHomeTakeover(component: String) {
        val expected = ComponentName.unflattenFromString(component) ?: return
        val home = defaultHome() ?: return
        Config(context).confirmHomeTakeover(ActivityRef(expected.packageName, expected.className), home)
    }

    override fun preservePreviousHome(): Boolean = runCatching {
        Config(context).preservePreviousHome(defaultHome(), homeActivities())
    }.getOrDefault(false)

    override fun directStart(component: String): Boolean {
        val cn = ComponentName.unflattenFromString(component) ?: return false
        return runCatching {
            context.startActivity(Intent(Intent.ACTION_MAIN).setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    override fun startDashboardHome(): Boolean = runCatching { context.startActivity(dashboardHomeIntent()) }.isSuccess

    override fun backgroundStartsAllowed(): Boolean = Settings.canDrawOverlays(context)
}

/**
 * Resolve the Android Settings activity component for [SystemController.launchAndroidSettings].
 *
 * Non-Portal panels keep the exact `launchComponent("com.android.settings")` behavior with no
 * extra fallback. Meta Portal profiles (`preferStockAndroidSettings = true`) target stock
 * `com.android.settings/.Settings` first so a package launcher entry cannot hijack the route.
 */
internal fun resolveAndroidSettingsComponent(
    preferStockAndroidSettings: Boolean,
    resolveExplicit: () -> String?,
    resolvePackaged: () -> String?,
    launchPackage: () -> String?,
): String? {
    if (!preferStockAndroidSettings) return launchPackage()
    return resolveExplicit() ?: resolvePackaged() ?: launchPackage()
}
