package io.panelassistant.android

import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import io.panelassistant.android.bluetooth.PanelBluetoothProxy
import io.panelassistant.android.control.MetaPortalSupport
import io.panelassistant.android.control.PortalSettingsIntents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * On-demand **admin launcher** for the panel — a slim app drawer reachable from the navbar Launcher
 * button (see [io.panelassistant.android.control.NavbarController]).
 *
 * **Why this exists:** the HA Companion is the panel's *home* app (it boots straight to the dashboard),
 * which is what you want 99% of the time. But administering a panel — opening Settings, another app,
 * or ha-paneld's own config — needs an app drawer, and the vendor's pseudo-launcher (when one is even
 * installed) fights HA/kiosk operation. Users previously sideloaded a third-party launcher (`l.l`) as a
 * "launcher of last resort" just for this. This Activity replaces that: a built-in, on-demand drawer
 * that never competes for HOME.
 *
 * It is a foreground Activity, so it can `startActivity` directly — no root / daemon needed to launch
 * an app from here (unlike [io.panelassistant.android.control.SystemController], which runs from the
 * background service and is blocked by Android 10+ background-activity-start).
 */
class AdminLauncherActivity : AppCompatActivity() {

    private val maintenanceFence = GuardDbActivityMaintenanceFence()
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null

    private fun dp(v: Int): Int = PanelTokens.dp(v, resources.displayMetrics.density)

    /**
     * The same light/dark decision every other ha-paneld screen makes — the panel's configured
     * dashboard theme first, then the system on the Android versions that reliably have one. Reading
     * only the system setting, as this screen used to, meant a panel pinned to one theme could show
     * this screen in the other.
     */
    private val dark: Boolean get() = StatusSurface.darkFor(this, Config(this))

    /**
     * Page and tile colours come from [PanelTokens.Launcher], not the status palette: this screen is
     * a tile grid, not a status surface. The status palette covers everything else.
     */
    private val paletteFor get() = statusPalette(dark)
    private val tiles get() = if (dark) PanelTokens.Launcher.DARK else PanelTokens.Launcher.LIGHT
    private val bg get() = tiles.page
    private val cardBg get() = tiles.tile
    private val body get() = paletteFor.body
    private val subtle get() = paletteFor.subtle
    private val accent get() = if (dark) paletteFor.actionBackground else paletteFor.accent

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (maintenanceFence.stop(this)) return
        KioskAdminUi.setVisible(this, true)
        supportActionBar?.hide()
        setSwipeContentView(TextView(this).apply {
            setText(R.string.panel_admin)
            gravity = Gravity.CENTER
        })
    }

    override fun onStart() {
        super.onStart()
        if (maintenanceFence.stop(this)) return
        KioskAdminUi.setVisible(this, true)
    }

    override fun onStop() {
        KioskAdminUi.setVisible(this, false)
        super.onStop()
    }

    override fun onDestroy() {
        KioskAdminUi.setVisible(this, false)
        refreshJob?.cancel()
        activityScope.cancel()
        super.onDestroy()
    }

    // Rebuild the drawer each time it's shown — the installed-app set and night mode can change while
    // ha-paneld stays resident.
    override fun onResume() {
        super.onResume()
        if (maintenanceFence.stop(this)) return
        foregroundActivity = this
        refreshJob?.cancel()
        refreshJob = activityScope.launch {
            // Config can open SQLite namespaces on a cold HOME launch.
            val (config, language) = readActivityStateOffMain {
                val config = Config(applicationContext)
                config to config.uiLanguage
            }
            if (!isActive) return@launch
            NativeLocale.apply(language)
            val isPortal = MetaPortalSupport.isPortalPanel(PaneldService.activeProfileId, Build.DEVICE)
            setSwipeContentView(buildUi(config, isPortal))
        }
    }

    override fun onPause() {
        if (foregroundActivity === this) foregroundActivity = null
        refreshJob?.cancel()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        io.panelassistant.android.control.OwnScreenForeground.setActivityInFront(
            this,
            isTopResumedActivity && !maintenanceFence.stop(this),
        )
    }

    private fun buildUi(config: Config, isPortal: Boolean): View {
        val dashboardTarget = dashboardTarget()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // Named, not just titled. This screen is also where the dashboard lands when the panel has no
        // usable System WebView — a terminal failure whose replacement screen must still say whose it is.
        root.addView(
            statusBrandMark(this, dark),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                // The lock-up's own proportions: 32 dp of mark beside the name.
                dp(ADMIN_BRAND_HEIGHT_DP),
            ).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            },
        )
        root.addView(heading(getString(R.string.panel_admin), 20f, body, padBottom = 2))
        root.addView(text(
            getString(R.string.panel_admin_summary),
            12.5f, subtle, padBottom = 14,
        ))

        // Admin shortcuts — the things you open a drawer to reach but that aren't ordinary app icons.
        root.addView(grid(adminTiles(dashboardTarget, config, isPortal)))

        root.addView(heading(getString(R.string.apps), 14f, subtle, padTop = 18, padBottom = 8))
        val apps = installedApps(dashboardTarget)
        if (apps.isEmpty()) {
            root.addView(text(getString(R.string.no_launchable_apps), 13f, subtle))
        } else {
            root.addView(grid(apps.map { ri ->
                Tile(
                    label = ri.loadLabel(packageManager).toString(),
                    icon = runCatching { ri.loadIcon(packageManager) }.getOrNull(),
                ) { launch(ri) }
            }))
        }

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(bg))
            isFillViewport = true
            addView(root, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    // --- tiles ---

    private data class Tile(
        val label: String,
        val icon: android.graphics.drawable.Drawable?,
        val badge: String? = null,
        val onClick: () -> Unit,
    )

    private fun adminTiles(dashboardTarget: RendererTarget?, config: Config, isPortal: Boolean): List<Tile> = buildList {
        when (dashboardTarget) {
            RendererTarget.Builtin -> add(Tile(getString(R.string.dashboard), appIcon(packageName), "HA") {
                startSafely(builtinDashboardIntent())
            })
            is RendererTarget.Foreign -> add(Tile(getString(R.string.dashboard), appIcon(dashboardTarget.packageName), "HA") {
                packageManager.getLaunchIntentForPackage(dashboardTarget.packageName)?.let(::startSafely)
            })
            null -> Unit
        }
        add(Tile(getString(R.string.settings), appIcon("com.android.settings"), "⚙") {
            startSafely(PortalSettingsIntents.androidSettingsIntent(isPortal, ::canResolveIntent))
        })
        webViewSettingsAction { action ->
            runCatching { packageManager.resolveActivity(Intent(action), 0) != null }.getOrDefault(false)
        }?.let { action ->
            add(Tile(getString(R.string.webview_provider), appIcon("com.android.webview") ?: appIcon("com.android.settings"), "WV") {
                startSafely(Intent(action))
            })
        }
        if (isPortal) {
            PortalSettingsIntents.developerOptionsIntent(::canResolveIntent)?.let { devIntent ->
                add(Tile(getString(R.string.developer_options), appIcon("com.android.settings"), "⚙") {
                    startSafely(devIntent)
                })
            }
        }
        // ha-paneld's own front-door screen (wordmark + config URL/QR + dashboard/config buttons).
        add(Tile("Panel Assistant", appIcon(packageName), "cfg") {
            startSafely(Intent(this@AdminLauncherActivity, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_EXPLICIT_ADMIN_ENTRY, true)
            })
        })
        if (PanelBluetoothProxy.needsPermissionSettings(this@AdminLauncherActivity, config)) {
            add(Tile(getString(R.string.bluetooth_permissions), appIcon("com.android.settings"), "⚙") {
                PanelBluetoothProxy.openPermissionSettings(this@AdminLauncherActivity, config)
            })
        }
    }

    private fun canResolveIntent(intent: Intent): Boolean =
        runCatching { packageManager.resolveActivity(intent, 0) != null }.getOrDefault(false)

    /** Lay tiles out in a column-count grid sized to the panel width (square 480 → 4 cols). */
    private fun grid(tiles: List<Tile>): GridLayout {
        val cellW = dp(84)
        val cols = (resources.displayMetrics.widthPixels / cellW).coerceIn(3, 6)
        return GridLayout(this).apply {
            columnCount = cols
            tiles.forEach { addView(tileView(it, cellW)) }
        }
    }

    private fun tileView(t: Tile, cellW: Int): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(10), dp(6), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat(); setColor(Color.parseColor(cardBg))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { t.onClick() }
            layoutParams = GridLayout.LayoutParams().apply {
                width = cellW; height = ViewGroup.LayoutParams.WRAP_CONTENT
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
        }
        val iconSize = dp(44)
        if (t.icon != null) {
            cell.addView(ImageView(this).apply {
                setImageDrawable(t.icon)
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            })
        } else {
            // Fallback glyph chip for admin tiles whose package has no icon (e.g. Settings on some ROMs).
            cell.addView(TextView(this).apply {
                gravity = Gravity.CENTER
                text = t.badge ?: t.label.take(1).uppercase()
                setTextColor(Color.WHITE)
                textSize = 16f
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor(accent)) }
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
            })
        }
        cell.addView(TextView(this).apply {
            gravity = Gravity.CENTER
            text = t.label
            setTextColor(Color.parseColor(body))
            textSize = 11.5f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        })
        return cell
    }

    // --- data + launching ---

    /**
     * Launchable apps, sorted by label, minus the packages already surfaced as curated admin tiles
     * (the selected dashboard renderer, Settings, ourselves) so the grid doesn't duplicate them. The drawer itself has no
     * LAUNCHER filter, so it's absent regardless.
     */
    private fun installedApps(dashboardTarget: RendererTarget?): List<ResolveInfo> {
        val curated = setOfNotNull(
            packageName,
            "com.android.settings",
            (dashboardTarget as? RendererTarget.Foreign)?.packageName,
        )
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            packageManager.queryIntentActivities(main, 0)
                .filterNot { it.activityInfo.packageName in curated }
                .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
        }.getOrDefault(emptyList())
    }

    private fun launch(ri: ResolveInfo) {
        val ai = ri.activityInfo
        startSafely(Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClassName(ai.packageName, ai.name)
        })
    }

    private fun startSafely(intent: Intent) {
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Log.w(TAG, "launch failed: ${intent.component ?: intent.action}", it) }
    }

    private fun appIcon(pkg: String): android.graphics.drawable.Drawable? =
        runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()

    private fun dashboardTarget(): RendererTarget? {
        val config = Config(this)
        return RendererResolver.resolveLaunchable(
            configuredPackage = config.dashboardPackage,
            builtinReady = config.haUrl.isNotBlank(),
            isLaunchable = { packageManager.getLaunchIntentForPackage(it) != null },
        )
    }

    private fun heading(s: String, size: Float, color: String, padTop: Int = 0, padBottom: Int = 0): TextView =
        text(s, size, color, bold = true, padTop = padTop, padBottom = padBottom)
            .also { ViewCompat.setAccessibilityHeading(it, true) }

    private fun text(
        s: String, size: Float, color: String,
        bold: Boolean = false, padTop: Int = 0, padBottom: Int = 0,
    ): TextView = TextView(this).apply {
        textSize = size
        setTextColor(Color.parseColor(color))
        typeface = Typeface.create(PanelFont.regular(this@AdminLauncherActivity), if (bold) Typeface.BOLD else Typeface.NORMAL)
        setPadding(0, dp(padTop), 0, dp(padBottom))
        text = s
    }

    companion object {
        private const val TAG = "ha-paneld/admin-launcher"
        @Volatile private var foregroundActivity: AdminLauncherActivity? = null
        internal fun isForeground(): Boolean = foregroundActivity != null
    }
}

/** The admin launcher's lock-up height. */
private const val ADMIN_BRAND_HEIGHT_DP = 32

/** Android settings screen that switches between installed System WebView providers (e.g. Shelly 2.8.5+). */
internal const val ACTION_WEBVIEW_SETTINGS = "android.settings.WEBVIEW_SETTINGS"

/**
 * Returns [ACTION_WEBVIEW_SETTINGS] when the platform resolves an activity for it, or null on
 * firmware that exposes no WebView provider picker so the drawer never shows a dead tile.
 */
internal fun webViewSettingsAction(canResolve: (String) -> Boolean): String? =
    ACTION_WEBVIEW_SETTINGS.takeIf(canResolve)
