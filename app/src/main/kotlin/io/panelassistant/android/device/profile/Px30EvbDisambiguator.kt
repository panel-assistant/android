package io.panelassistant.android.device.profile

import android.content.Context
import android.content.pm.PackageManager
import java.io.File

/**
 * Read-only, app-UID-only disambiguator for Rockchip `px30_evb` boards.
 *
 * Sonoff NSPanel Pro (Gen 1), Smatek T6E/S6E, and Sznaner 86M/FX/F7 all report
 * `ro.product.model=px30_evb` and `ro.product.board=rk30sdk`. This classifier separates them
 * without running `su` or mutating state, while guaranteeing Sonoff NSPanel Pro units never
 * match the Smatek or Sznaner profiles.
 */
internal object Px30EvbDisambiguator {
    const val VARIANT_SMATEK_T6E = "smatek-t6e"
    const val VARIANT_SZNANER = "sznaner"

    private val SONOFF_PRODUCT_PREFIXES = listOf("nspanel", "s6_android_")
    private val SONOFF_PACKAGE_PREFIXES = listOf("com.ewelink", "com.coolkit")
    private val SZNANER_PACKAGES = setOf(
        "com.sznaner.settings",
        "com.sznaner.pulldownmenu",
        "com.sznaner.gateway",
        "com.sznaner.rotaryknob",
        "com.sznaner.trumpet",
        "com.sznaner.nrd8hz",
        "com.sznaner.powermenu",
        "com.sznaner.a485set",
        "com.sznaner.doorbell",
        "com.sznaner.bluetoothplayer",
        "com.sznaner.myapp",
        "launch_86m",
        "spc_launch_a8",
    )
    private val SZNANER_PATHS = listOf(
        "/proc/vendor/relay_first",
        "/system/app/launch_86m",
        "/system/priv-app/launch_86m",
        "/system/app/spc_launch_a8",
        "/system/priv-app/spc_launch_a8",
    )
    private val SMATEK_T6E_PATHS = listOf(
        "/oem/ember-host",
        "/system/app/ty_launcher",
        "/system/priv-app/ty_launcher",
        "/sys/devices/platform/twi.1",
        "/sys/bus/i2c/drivers/ls_stk3x3x",
    )
    private val SMATEK_T6E_PACKAGES = setOf("ty_launcher")

    fun fromContext(
        context: Context?,
        model: String,
        device: String,
        productVersion: String,
    ): String {
        if (!isPx30Evb(model, device)) return ""
        val packages = runCatching {
            val pm = context?.packageManager ?: return@runCatching emptySet()
            pm.getInstalledPackages(PackageManager.MATCH_DISABLED_COMPONENTS)
                .mapTo(mutableSetOf()) { it.packageName }
        }.getOrDefault(emptySet())
        val metrics = runCatching { context?.resources?.displayMetrics }.getOrNull()
        return classify(
            model = model,
            device = device,
            productVersion = productVersion,
            installedPackages = packages,
            pathExists = { path -> runCatching { File(path).exists() }.getOrDefault(false) },
            widthPx = metrics?.widthPixels ?: 0,
            heightPx = metrics?.heightPixels ?: 0,
            densityDpi = metrics?.densityDpi ?: 0,
        )
    }

    fun classify(
        model: String,
        device: String,
        productVersion: String,
        installedPackages: Set<String>,
        pathExists: (String) -> Boolean,
        widthPx: Int = 0,
        heightPx: Int = 0,
        densityDpi: Int = 0,
    ): String {
        if (!isPx30Evb(model, device)) return ""

        val normVersion = productVersion.lowercase()
        if (SONOFF_PRODUCT_PREFIXES.any { normVersion.startsWith(it) }) return ""

        val normPackages = installedPackages.mapTo(mutableSetOf()) { it.lowercase() }
        if (normPackages.any { pkg -> SONOFF_PACKAGE_PREFIXES.any { pkg.startsWith(it) } }) return ""

        val isSznaner = SZNANER_PATHS.any(pathExists) ||
            normPackages.any { it.startsWith("com.sznaner.") || it in SZNANER_PACKAGES }
        if (isSznaner) return VARIANT_SZNANER

        val isSmatekT6e = SMATEK_T6E_PATHS.any(pathExists) ||
            normPackages.any { it in SMATEK_T6E_PACKAGES } ||
            ("com.smatek.test" in normPackages && widthPx == 480 && heightPx == 480 && densityDpi == 160)
        if (isSmatekT6e) return VARIANT_SMATEK_T6E

        return ""
    }

    private fun isPx30Evb(model: String, device: String): Boolean =
        model.equals("px30_evb", ignoreCase = true) || device.equals("px30_evb", ignoreCase = true)
}
