package io.panelassistant.android.control

import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import io.panelassistant.android.util.SystemProps
import java.util.Locale

/**
 * Shared Meta Portal family facts and routing helpers, covering the four cross-checked screen models:
 * Portal 10" (2nd gen) (`omni`), Portal Go (`terry`), Portal+ (2nd gen) (`cipher`), and Portal / Portal+
 * (1st gen) (`aloha`). Portal TV (`ripley`) has no screen and is deliberately excluded.
 */
internal object MetaPortalSupport {
    const val PROFILE_FAMILY = "meta-portal"
    const val PROFILE_10_GEN2 = "meta-portal-10-gen2"
    const val PROFILE_GO = "meta-portal-go"
    const val PROFILE_10_GEN1 = "meta-portal-10-gen1"
    const val PROFILE_PLUS_GEN1 = "meta-portal-plus-gen1"

    /** Every bundled Meta Portal screen profile: the family fallback and the exact model profiles. */
    val PORTAL_PROFILES: Set<String> =
        setOf(PROFILE_FAMILY, PROFILE_10_GEN2, PROFILE_GO, PROFILE_10_GEN1, PROFILE_PLUS_GEN1)

    /** Device codenames (`ro.product.device`) of Meta Portal models with a screen. */
    val PORTAL_FAMILY_DEVICES: Set<String> = setOf("omni", "terry", "cipher", "aloha")

    /** Battery-powered dockable Portal Go codename, which adds discharging sleep timeout settings. */
    const val DEVICE_PORTAL_GO = "terry"

    fun isMetaPortalProfile(profileId: String): Boolean = profileId in PORTAL_PROFILES

    fun isMetaPortalDevice(device: String?): Boolean =
        device?.trim()?.lowercase(Locale.ROOT) in PORTAL_FAMILY_DEVICES

    fun isBatteryPortalDevice(device: String?): Boolean =
        device?.trim().equals(DEVICE_PORTAL_GO, ignoreCase = true)

    fun isPortalPanel(profileId: String?, device: String?): Boolean =
        (profileId != null && isMetaPortalProfile(profileId)) || isMetaPortalDevice(device)
}

/**
 * Stock Android Settings and Developer Options intent builders.
 *
 * On Meta Portal builds, an untargeted `Settings.ACTION_SETTINGS` intent resolves to Meta's own
 * settings app (`com.facebook.alohaapps.settings`), whose Debug › ADB switch is hidden behind a
 * Meta account PIN and shows no on/off state. Stock `com.android.settings/.Settings` and
 * `Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS` are exported directly across `omni`, `terry`,
 * `cipher`, and `aloha`, providing the standard Android USB debugging toggle with visible state.
 */
internal object PortalSettingsIntents {
    const val ANDROID_SETTINGS_PACKAGE = "com.android.settings"
    const val ANDROID_SETTINGS_ACTIVITY = "com.android.settings.Settings"

    data class Target(
        val action: String,
        val packageName: String? = null,
        val className: String? = null,
    ) {
        fun toIntent(): Intent = Intent(action).apply {
            when {
                packageName != null && className != null -> setClassName(packageName, className)
                packageName != null -> setPackage(packageName)
            }
        }
    }

    fun resolveAndroidSettingsTarget(
        isPortal: Boolean,
        canResolve: (Target) -> Boolean,
    ): Target {
        if (isPortal) {
            val explicit = Target(Settings.ACTION_SETTINGS, ANDROID_SETTINGS_PACKAGE, ANDROID_SETTINGS_ACTIVITY)
            if (canResolve(explicit)) return explicit
            val packaged = Target(Settings.ACTION_SETTINGS, ANDROID_SETTINGS_PACKAGE)
            if (canResolve(packaged)) return packaged
        }
        return Target(Settings.ACTION_SETTINGS)
    }

    fun resolveDeveloperOptionsTarget(canResolve: (Target) -> Boolean): Target? {
        val packaged = Target(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, ANDROID_SETTINGS_PACKAGE)
        if (canResolve(packaged)) return packaged
        val implicit = Target(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        if (canResolve(implicit)) return implicit
        return null
    }

    fun androidSettingsIntent(
        isPortal: Boolean,
        canResolve: (Intent) -> Boolean,
    ): Intent = resolveAndroidSettingsTarget(isPortal) { canResolve(it.toIntent()) }.toIntent()

    fun developerOptionsIntent(canResolve: (Intent) -> Boolean): Intent? =
        resolveDeveloperOptionsTarget { canResolve(it.toIntent()) }?.toIntent()
}

/**
 * Audio volume stream alias rules for Meta Portal builds.
 *
 * Meta's quick-controls volume slider targets `STREAM_SYSTEM_ENFORCED` (stream 7, 0–7 steps),
 * whereas Panel Assistant playback and spoken replies use `STREAM_MUSIC` (stream 3, 0–15 steps).
 * On Android 10 Portal models (`omni`, `terry`, `cipher`), `ro.audio.volume_alias=portal_sd` aliases
 * stream 7 to stream 3; on Android 9 (`aloha`), the property is absent and stream 7 maps to
 * `STREAM_RING` (stream 2) instead.
 */
internal object PortalVolumeAlias {
    const val VOLUME_ALIAS_PROPERTY = "ro.audio.volume_alias"
    const val PORTAL_SD_ALIAS = "portal_sd"

    /** Hidden Android `AudioManager.STREAM_SYSTEM_ENFORCED` stream index targeted by Meta's slider. */
    const val STREAM_SYSTEM_ENFORCED = 7

    /** Hidden Android `AudioManager.EXTRA_VOLUME_STREAM_TYPE` broadcast extra name. */
    const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

    fun readVolumeAliasProperty(): String = SystemProps.get(VOLUME_ALIAS_PROPERTY).trim()

    fun isPortalSdVolumeAlias(propertyValue: String?): Boolean =
        propertyValue?.trim() == PORTAL_SD_ALIAS

    /**
     * Whether a `VOLUME_CHANGED_ACTION` broadcast for [streamType] can change `STREAM_MUSIC`.
     * A missing/negative stream extra stays admissible so callers still refresh conservatively.
     */
    fun affectsMediaVolume(streamType: Int?, portalSdAlias: Boolean): Boolean = when (streamType) {
        null -> true
        in Int.MIN_VALUE..-1 -> true
        AudioManager.STREAM_MUSIC -> true
        STREAM_SYSTEM_ENFORCED -> portalSdAlias
        else -> false
    }
}
